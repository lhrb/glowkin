use std::{
    ffi::CString,
    fs, io,
    os::unix::ffi::OsStrExt,
    path::{Path, PathBuf},
    process::Stdio,
    sync::Arc,
    time::Duration,
};

use serde::Deserialize;
use tokio::{
    io::AsyncReadExt,
    process::Command,
    sync::{OwnedSemaphorePermit, Semaphore},
    task::spawn_blocking,
    time::timeout,
};

use super::saved_chat::{SavedChatError, SavedSession, SavedSessionIdentity};

const ADAPTER: &str = include_str!("../../../../../../pi-chat/saved-sessions.mjs");
const OUTPUT_LIMIT: usize = 8 * 1024 * 1024;
const DISCOVERY_TIMEOUT: Duration = Duration::from_millis(8500);

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Row {
    id: String,
    file: PathBuf,
    cwd: PathBuf,
    name: String,
    preview: String,
    last_activity: String,
}

pub(super) struct SavedSessionStore(Arc<Semaphore>);

impl SavedSessionStore {
    pub(super) fn new() -> Self {
        Self(Arc::new(Semaphore::new(4)))
    }

    fn permit(&self) -> Result<OwnedSemaphorePermit, SavedChatError> {
        Arc::clone(&self.0)
            .try_acquire_owned()
            .map_err(|_| SavedChatError::Unavailable)
    }

    pub(super) async fn check<T: Send + 'static>(
        &self,
        action: impl FnOnce() -> T + Send + 'static,
    ) -> Result<T, SavedChatError> {
        let permit = self.permit()?;
        let worker = spawn_blocking(move || {
            let _permit = permit;
            action()
        });
        timeout(Duration::from_secs(2), worker)
            .await
            .map_err(|_| SavedChatError::Unavailable)?
            .map_err(|_| SavedChatError::Unavailable)
    }

    pub(super) async fn discover(&self) -> Result<Vec<SavedSession>, SavedChatError> {
        let node = self.check(node).await?.ok_or(SavedChatError::Unavailable)?;
        let permit = self.permit()?;
        timeout(DISCOVERY_TIMEOUT, async {
            let mut child = Command::new(node)
                .args(["--input-type=module", "-e", ADAPTER])
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::null())
                .kill_on_drop(true)
                .spawn()?;
            let mut output = Vec::new();
            let mut stdout = child.stdout.take().unwrap().take((OUTPUT_LIMIT + 1) as u64);
            stdout.read_to_end(&mut output).await?;
            if output.len() > OUTPUT_LIMIT || !child.wait().await?.success() {
                return Err(io::Error::other("saved session discovery failed"));
            }
            spawn_blocking(move || {
                let _permit = permit;
                parse(&output)
            })
            .await
            .map_err(io::Error::other)?
        })
        .await
        .map_err(|_| SavedChatError::Unavailable)?
        .map_err(|_| SavedChatError::Unavailable)
    }
}

fn node() -> Option<PathBuf> {
    let managed = std::env::var_os("XDG_DATA_HOME")
        .filter(|value| !value.is_empty())
        .map(PathBuf::from)
        .or_else(|| std::env::home_dir().map(|home| home.join(".local/share")))
        .map(|data| data.join("pi-node/current/bin"));
    let path = std::env::var_os("PATH").unwrap_or_default();
    managed
        .into_iter()
        .chain(std::env::split_paths(&path))
        .filter(|dir| dir.is_absolute())
        .map(|dir| dir.join("node"))
        .find(|path| checked_path(path, false, libc::X_OK).is_ok())
}

fn parse(output: &[u8]) -> io::Result<Vec<SavedSession>> {
    let rows: Vec<Row> = serde_json::from_slice(output)?;
    Ok(rows
        .into_iter()
        .filter_map(|row| {
            let identity = SavedSessionIdentity {
                id: row.id,
                file: canonical_file(&row.file).ok()?,
            };
            Some(SavedSession {
                identity,
                // Preserve absence for a previously listed selection, but never list it.
                cwd: directory(&row.cwd).ok(),
                name: row.name,
                preview: row.preview,
                last_activity: row.last_activity,
            })
        })
        .collect())
}

pub(super) fn directory(path: &Path) -> io::Result<PathBuf> {
    checked_path(path, true, libc::R_OK | libc::X_OK)
}

pub(super) fn canonical_file(path: &Path) -> io::Result<PathBuf> {
    checked_path(path, false, libc::R_OK)
}

fn checked_path(path: &Path, is_dir: bool, access: libc::c_int) -> io::Result<PathBuf> {
    if !path.is_absolute() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let path = fs::canonicalize(path)?;
    let metadata = fs::metadata(&path)?;
    if (is_dir && !metadata.is_dir()) || (!is_dir && !metadata.is_file()) {
        return Err(io::ErrorKind::NotFound.into());
    }
    if path.to_str().is_none() {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let name = CString::new(path.as_os_str().as_bytes())?;
    // SAFETY: name is a live NUL-terminated pathname for this call.
    if unsafe { libc::access(name.as_ptr(), access) } != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(path)
}
