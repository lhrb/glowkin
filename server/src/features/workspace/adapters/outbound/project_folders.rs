use std::{
    ffi::{CString, OsStr},
    fs, io,
    os::{
        fd::{AsRawFd, FromRawFd, OwnedFd, RawFd},
        unix::ffi::OsStrExt,
    },
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};

use tokio::{sync::Semaphore, task::spawn_blocking, time::timeout};

use super::{OpenError, ProjectFolder, ProjectFolderId};

const DEADLINE: Duration = Duration::from_secs(2);
const MAX_FOLDERS: usize = 512;
const MAX_ENTRIES: usize = 4096;

pub(crate) struct ProjectFolders(Arc<Semaphore>);

impl ProjectFolders {
    pub(crate) fn new() -> Self {
        Self(Arc::new(Semaphore::new(4)))
    }

    pub(crate) async fn list(&self, id: ProjectFolderId) -> Result<Vec<ProjectFolder>, OpenError> {
        self.with_directory(id, |id, directory| directory.list(&id))
            .await
    }

    pub(crate) async fn path(&self, id: ProjectFolderId) -> Result<PathBuf, OpenError> {
        self.with_directory(id, |_, directory| Ok(directory.path))
            .await
    }

    async fn with_directory<T: Send + 'static>(
        &self,
        id: ProjectFolderId,
        action: impl FnOnce(ProjectFolderId, Directory) -> Result<T, OpenError> + Send + 'static,
    ) -> Result<T, OpenError> {
        // Keep the slot even if the request times out while the filesystem is blocked.
        let slot = Arc::clone(&self.0)
            .try_acquire_owned()
            .map_err(|_| OpenError::Uncertain)?;
        let task = spawn_blocking(move || {
            let _slot = slot;
            let directory = Directory::open(&id)?;
            action(id, directory)
        });
        timeout(DEADLINE, task)
            .await
            .map_err(|_| OpenError::Uncertain)?
            .map_err(|_| OpenError::Uncertain)?
    }
}

struct Directory {
    path: PathBuf,
    fd: OwnedFd,
}

impl Directory {
    fn open(id: &ProjectFolderId) -> Result<Self, OpenError> {
        let home = std::env::home_dir()
            .filter(|home| home.is_absolute())
            .ok_or(OpenError::Unavailable)?;
        // Allow a symlinked home, but do not follow a symlink for workspace or
        // any component below it. Reopen the physical home path without symlinks.
        let home = fs::canonicalize(home).map_err(folder_error)?;
        let mut path = home.join("workspace");
        if !id.as_str().is_empty() {
            path.push(id.as_str());
        }
        let mut fd = open_at(libc::AT_FDCWD, OsStr::new("/")).map_err(folder_error)?;
        for component in path.iter().skip(1) {
            fd = open_at(fd.as_raw_fd(), component).map_err(folder_error)?;
        }
        let directory = Self { path, fd };
        directory.verify_path()?;
        Ok(directory)
    }

    fn list(&self, id: &ProjectFolderId) -> Result<Vec<ProjectFolder>, OpenError> {
        let mut folders = Vec::new();
        // Read the opened directory, not its mutable name in the tree. file_type
        // never follows symlinks, including when a filesystem lacks d_type.
        for (index, entry) in fs::read_dir(self.fd_path())
            .map_err(folder_error)?
            .enumerate()
        {
            if index >= MAX_ENTRIES {
                return Err(OpenError::Unavailable);
            }
            let entry = entry.map_err(folder_error)?;
            let Ok(name) = entry.file_name().into_string() else {
                continue;
            };
            let Some(child) = id.child(&name) else {
                continue;
            };
            if entry.file_type().map_err(folder_error)?.is_dir() {
                if folders.len() == MAX_FOLDERS {
                    return Err(OpenError::Unavailable);
                }
                folders.push(ProjectFolder { id: child, name });
            }
        }
        self.verify_path()?;
        folders.sort_unstable_by(|a, b| a.name.cmp(&b.name));
        Ok(folders)
    }

    fn fd_path(&self) -> PathBuf {
        Path::new("/proc/self/fd").join(self.fd.as_raw_fd().to_string())
    }

    fn verify_path(&self) -> Result<(), OpenError> {
        let actual = fs::read_link(self.fd_path()).map_err(|_| OpenError::Uncertain)?;
        if actual.as_os_str() != self.path.as_os_str() {
            return Err(OpenError::Unavailable);
        }
        Ok(())
    }
}

fn open_at(parent: RawFd, name: &OsStr) -> io::Result<OwnedFd> {
    let name = CString::new(name.as_bytes())?;
    // SAFETY: parent is borrowed from a live FD (or AT_FDCWD), and name is NUL-terminated.
    let fd = unsafe {
        libc::openat(
            parent,
            name.as_ptr(),
            libc::O_PATH | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: successful openat returns a newly owned descriptor.
    Ok(unsafe { OwnedFd::from_raw_fd(fd) })
}

fn folder_error(error: io::Error) -> OpenError {
    match error.raw_os_error() {
        Some(libc::ENOENT | libc::ENOTDIR | libc::ELOOP | libc::EACCES | libc::ENAMETOOLONG) => {
            OpenError::Unavailable
        }
        _ => OpenError::Uncertain,
    }
}
