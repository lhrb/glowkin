use std::{
    collections::BTreeSet,
    ffi::OsStr,
    fs, io,
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
    process::{Output, Stdio},
    time::Duration,
};

use sha2::{Digest, Sha256};
use tempfile::TempDir;
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWriteExt},
    process::Command,
    time::{Instant, timeout_at},
};

use super::git_changes::{GitError, GitFile, GitReview};
use GitError::{Stale, TooLarge, Uncertain, Unusable};

type Result<T> = std::result::Result<T, GitError>;

const MAX_FILES: usize = 96;
const MAX_DIFF: usize = 256 * 1024;
const MAX_CONTENT: usize = 2 * 1024 * 1024;
const MAX_INDEX: u64 = 8 * 1024 * 1024;
const MAX_OUTPUT: usize = 4 * 1024 * 1024;
const DEADLINE: Duration = Duration::from_secs(7);

pub(super) async fn read(cwd: &Path, scope: &str) -> Result<GitReview> {
    let deadline = Instant::now() + DEADLINE;
    let repo = Repo::open(cwd, deadline).await?;
    let snapshot = repo.snapshot(scope).await?;
    repo.revalidate(cwd).await?;
    Ok(snapshot.review)
}

pub(super) async fn commit(
    cwd: &Path,
    scope: &str,
    revision: &str,
    paths: &[String],
    message: &str,
    revalidate_target: impl Future<Output = Result<()>>,
) -> Result<()> {
    if paths.is_empty() || message.trim().is_empty() || message.contains('\0') {
        return Err(Unusable);
    }
    if paths.len() > MAX_FILES {
        return Err(TooLarge);
    }
    let selected: BTreeSet<&str> = paths.iter().map(String::as_str).collect();
    if selected.len() != paths.len() {
        return Err(Unusable);
    }

    let repo = Repo::open(cwd, Instant::now() + DEADLINE).await?;
    let lock = IndexLock::acquire(&repo.index)?;
    repo.check_commit_policy().await?;
    let snapshot = repo.snapshot(scope).await?;
    if snapshot.review.revision != revision
        || !selected
            .iter()
            .all(|path| snapshot.changes.iter().any(|change| change.path == *path))
    {
        return Err(Stale);
    }

    // Use the frozen blobs for both indexes. Never reread worktree data to commit.
    let mut entries = String::new();
    for change in snapshot
        .changes
        .iter()
        .filter(|change| selected.contains(change.path.as_str()))
    {
        use std::fmt::Write;
        if let Some(content) = &change.content {
            let oid = repo
                .run(
                    ["hash-object", "-w", "--stdin", "--no-filters"],
                    Some(content),
                )
                .await?;
            if line(&oid)? != change.oid {
                return Err(Uncertain);
            }
        }
        write!(entries, "{} {}\t{}\0", change.mode, change.oid, change.path).unwrap();
    }
    let prepared = snapshot.scratch.dir.path().join("prepared-index");
    copy_index(&repo.index, &prepared)?;
    let prepared = repo.git.with_index(&prepared);
    prepared
        .run(
            ["update-index", "-z", "--index-info"],
            Some(entries.as_bytes()),
        )
        .await?;
    // Reject file/directory conflicts instead of silently displacing staged entries.
    let after = prepared
        .run(["ls-files", "--stage", "-v", "-z"], None)
        .await?;
    if unrelated(&snapshot.original_index, &selected)? != unrelated(&after, &selected)? {
        return Err(Unusable);
    }

    let commit_index = snapshot.scratch.dir.path().join("commit-index");
    let commit_git = repo.git.with_index(&commit_index);
    commit_git.run(["read-tree", &repo.head], None).await?;
    commit_git
        .run(
            ["update-index", "-z", "--index-info"],
            Some(entries.as_bytes()),
        )
        .await?;
    let tree = commit_git.run(["write-tree"], None).await?;
    let commit = repo
        .run(
            [
                "commit-tree",
                line(&tree)?,
                "-p",
                &repo.head,
                "--no-gpg-sign",
            ],
            Some(message.as_bytes()),
        )
        .await?;
    let oid = line(&commit)?;

    // Finish writing the replacement index before publishing the ref. A failed
    // rename after publication is uncertain, not a rejected or successful commit.
    lock.prepare(prepared.index.as_deref().unwrap())?;
    repo.check_commit_policy().await?;
    revalidate_target.await?;
    repo.revalidate(cwd).await?;
    // Name the reviewed branch explicitly. Normal branch switches are blocked
    // by the index lock; the old OID also guards concurrent ref updates.
    match repo
        .run(
            [
                "update-ref",
                "--no-deref",
                "-m",
                "commit via Glowkin",
                &repo.branch,
                oid,
                &repo.head,
            ],
            None,
        )
        .await
    {
        Ok(_) => lock.install(&repo.index),
        Err(Unusable) => {
            repo.revalidate(cwd).await?;
            Err(Unusable)
        }
        // The ref operation may already have taken effect.
        Err(_) => Err(Uncertain),
    }
}

struct Repo {
    git: Git,
    git_dir: PathBuf,
    index: PathBuf,
    objects: PathBuf,
    identity: [(u64, u64); 2],
    head: String,
    branch: String,
}

impl Repo {
    async fn open(cwd: &Path, deadline: Instant) -> Result<Self> {
        let discover = Git {
            cwd: cwd.to_owned(),
            deadline,
            index: None,
            objects: None,
        };
        let root = path_line(&discover.run(["rev-parse", "--show-toplevel"], None).await?)?;
        let git = Git {
            cwd: root,
            ..discover
        };
        let git_dir = path_line(&git.run(["rev-parse", "--absolute-git-dir"], None).await?)?;
        let objects = path_line(
            &git.run(
                [
                    "rev-parse",
                    "--path-format=absolute",
                    "--git-path",
                    "objects",
                ],
                None,
            )
            .await?,
        )?;
        let index = git_dir.join("index");
        let identity = [directory_identity(&git.cwd)?, directory_identity(&git_dir)?];
        let branch = git.run(["symbolic-ref", "--quiet", "HEAD"], None).await?;
        let branch = line(&branch)?.to_owned();
        if !branch.starts_with("refs/heads/")
            || branch
                .chars()
                .any(|ch| ch.is_control() || ch.is_whitespace())
        {
            return Err(Unusable);
        }
        let head = git
            .run(["rev-parse", "--verify", "HEAD^{commit}"], None)
            .await?;
        let head = line(&head)?.to_owned();
        let repo = Self {
            git,
            git_dir,
            index,
            objects,
            identity,
            head,
            branch,
        };
        repo.check_state().await?;
        Ok(repo)
    }

    async fn check_state(&self) -> Result<()> {
        for state in [
            "MERGE_HEAD",
            "REBASE_HEAD",
            "CHERRY_PICK_HEAD",
            "REVERT_HEAD",
            "rebase-apply",
            "rebase-merge",
            "sequencer",
            "BISECT_START",
        ] {
            match fs::symlink_metadata(self.git_dir.join(state)) {
                Ok(_) => return Err(Unusable),
                Err(error) if error.kind() == io::ErrorKind::NotFound => (),
                Err(_) => return Err(Uncertain),
            }
        }
        if !self
            .run(["rev-parse", "--shared-index-path"], None)
            .await?
            .is_empty()
        {
            return Err(Unusable);
        }
        // Avoid executing repository-configured clean filters when inspecting or
        // staging worktree files. Hooks, fsmonitor and external diff stay off.
        let filters = self
            .git
            .output(
                ["config", "--name-only", "--get-regexp", r"^filter\."],
                None,
            )
            .await?;
        if filters.status.code() != Some(1)
            || !filters.stdout.is_empty()
            || !filters.stderr.is_empty()
        {
            return Err(Unusable);
        }
        Ok(())
    }

    // Plumbing must not silently bypass a repository's commit policy.
    async fn check_commit_policy(&self) -> Result<()> {
        let signing = self
            .git
            .output(["config", "--bool", "--get", "commit.gpgSign"], None)
            .await?;
        if !matches!(
            (signing.status.code(), signing.stdout.as_slice()),
            (Some(1), b"") | (Some(0), b"false\n")
        ) {
            return Err(Unusable);
        }
        let configured = self
            .git
            .output(["config", "--name-only", "--get-regexp", r"^hook\."], None)
            .await?;
        if configured.status.code() != Some(1)
            || !configured.stdout.is_empty()
            || !configured.stderr.is_empty()
        {
            return Err(Unusable);
        }
        // Unlike the managed Git commands, this lookup leaves core.hooksPath untouched.
        let hooks = self.git.configured_hooks().await?;
        for name in [
            "pre-commit",
            "prepare-commit-msg",
            "commit-msg",
            "post-commit",
            "post-index-change",
            "reference-transaction",
        ] {
            match fs::metadata(hooks.join(name)) {
                Ok(meta) if meta.mode() & 0o111 != 0 => return Err(Unusable),
                Ok(_) => (),
                Err(error)
                    if matches!(
                        error.kind(),
                        io::ErrorKind::NotFound | io::ErrorKind::NotADirectory
                    ) => {}
                Err(_) => return Err(Unusable),
            }
        }
        Ok(())
    }

    async fn revalidate(&self, cwd: &Path) -> Result<()> {
        let current = Self::open(cwd, self.git.deadline)
            .await
            .map_err(|error| match error {
                Unusable => Stale,
                other => other,
            })?;
        if current.git.cwd != self.git.cwd
            || current.git_dir != self.git_dir
            || current.objects != self.objects
            || current.identity != self.identity
            || current.branch != self.branch
            || current.head != self.head
        {
            return Err(Stale);
        }
        Ok(())
    }

    async fn run<S: AsRef<OsStr>>(
        &self,
        args: impl IntoIterator<Item = S>,
        input: Option<&[u8]>,
    ) -> Result<Vec<u8>> {
        self.git.run(args, input).await
    }

    async fn snapshot(&self, scope: &str) -> Result<Frozen> {
        let scratch = Scratch::new(self)?;
        let git = &scratch.git;
        let original_index = git.run(["ls-files", "--stage", "-v", "-z"], None).await?;
        for entry in fields(&original_index) {
            if !entry.starts_with(b"H ")
                || entry.starts_with(b"H 160000 ")
                || !entry
                    .split(|&byte| byte == b'\t')
                    .next()
                    .is_some_and(|meta| meta.ends_with(b" 0"))
            {
                return Err(Unusable);
            }
        }
        // A staged submodule deletion is still a change to an unsupported entry.
        let tree = git.run(["ls-tree", "-r", "-z", &self.head], None).await?;
        if fields(&tree).any(|entry| entry.starts_with(b"160000 ")) {
            return Err(Unusable);
        }
        let status = git
            .run(
                [
                    "status",
                    "--porcelain=v1",
                    "-z",
                    "--untracked-files=all",
                    "--no-renames",
                    "--ignore-submodules=all",
                ],
                None,
            )
            .await?;
        let mut candidates = BTreeSet::new();
        let mut bytes = 0;
        for entry in fields(&status) {
            if entry.get(2) != Some(&b' ') {
                return Err(Unusable);
            }
            let path = std::str::from_utf8(&entry[3..]).map_err(|_| Unusable)?;
            if !valid_path(path) {
                return Err(Unusable);
            }
            if candidates.insert(path) {
                bytes += regular_file_size(&git.cwd, path)?;
            }
            if candidates.len() > MAX_FILES || bytes > MAX_CONTENT as u64 {
                return Err(TooLarge);
            }
        }
        if !candidates.is_empty() {
            git.run(
                ["add", "-A", "--"]
                    .into_iter()
                    .chain(candidates.iter().copied()),
                None,
            )
            .await?;
        }
        let raw = git
            .run(
                [
                    "diff",
                    "--cached",
                    "--raw",
                    "-z",
                    "--no-abbrev",
                    "--no-renames",
                    "--no-ext-diff",
                    &self.head,
                    "--",
                ],
                None,
            )
            .await?;
        let mut records = fields(&raw);
        let mut files = Vec::new();
        let mut changes = Vec::new();
        let mut diff_bytes = 0;
        let mut content_bytes = 0;
        while let Some(record) = records.next() {
            let record = std::str::from_utf8(record).map_err(|_| Unusable)?;
            let cols: Vec<_> = record.split(' ').collect();
            let [old_mode, mode, old_oid, oid, status] = cols.as_slice() else {
                return Err(Unusable);
            };
            if !matches!(*status, "A" | "M" | "D") {
                return Err(Unusable);
            }
            let path =
                std::str::from_utf8(records.next().ok_or(Unusable)?).map_err(|_| Unusable)?;
            // Reject recursive adds (for example a file replaced by a directory during staging).
            if !candidates.contains(path) {
                return Err(Stale);
            }
            let mut blob = async |mode, oid| match mode {
                "000000" => Ok(None),
                "100644" | "100755" => {
                    let blob = git.run(["cat-file", "blob", oid], None).await?;
                    content_bytes += blob.len();
                    if content_bytes > MAX_CONTENT {
                        return Err(TooLarge);
                    }
                    text(&blob)?;
                    Ok(Some(blob))
                }
                _ => Err(Unusable),
            };
            blob(old_mode.strip_prefix(':').ok_or(Unusable)?, old_oid).await?;
            let content = blob(mode, oid).await?;
            let patch = git
                .run(
                    [
                        "diff",
                        "--cached",
                        "--patch",
                        "--text",
                        "--no-ext-diff",
                        "--no-textconv",
                        "--no-color",
                        "--no-renames",
                        "--no-relative",
                        "--diff-algorithm=myers",
                        "--no-indent-heuristic",
                        "--unified=3",
                        "--inter-hunk-context=0",
                        &self.head,
                        "--",
                        path,
                    ],
                    None,
                )
                .await?;
            diff_bytes += patch.len();
            if diff_bytes > MAX_DIFF {
                return Err(TooLarge);
            }
            let diff_lines = text(&patch)?
                .split_terminator('\n')
                .map(str::to_owned)
                .collect();
            files.push(GitFile {
                path: path.into(),
                diff_lines,
            });
            changes.push(Change {
                path: path.into(),
                mode: (*mode).into(),
                oid: (*oid).into(),
                content,
            });
        }
        let mut hash = Sha256::new();
        for part in [
            scope.as_bytes(),
            self.git.cwd.as_os_str().as_encoded_bytes(),
            self.git_dir.as_os_str().as_encoded_bytes(),
            self.branch.as_bytes(),
            self.head.as_bytes(),
            &original_index,
            &raw,
        ] {
            hash.update(part.len().to_le_bytes());
            hash.update(part);
        }
        for (dev, ino) in self.identity {
            hash.update(dev.to_le_bytes());
            hash.update(ino.to_le_bytes());
        }
        // Include displayed patches as well as exact staged blob IDs and modes.
        for file in &files {
            for line in &file.diff_lines {
                hash.update(line.len().to_le_bytes());
                hash.update(line.as_bytes());
            }
        }
        let worktree = self
            .git
            .cwd
            .file_name()
            .and_then(OsStr::to_str)
            .ok_or(Unusable)?
            .to_owned();
        let review = GitReview {
            worktree,
            branch: self.branch.strip_prefix("refs/heads/").unwrap().into(),
            revision: format!("{:x}", hash.finalize()),
            files,
        };
        Ok(Frozen {
            review,
            changes,
            original_index,
            scratch,
        })
    }
}

struct Change {
    path: String,
    mode: String,
    oid: String,
    content: Option<Vec<u8>>,
}

struct Frozen {
    review: GitReview,
    changes: Vec<Change>,
    original_index: Vec<u8>,
    scratch: Scratch,
}

struct Scratch {
    dir: TempDir,
    git: Git,
}

impl Scratch {
    fn new(repo: &Repo) -> Result<Self> {
        let dir = tempfile::tempdir().map_err(|_| Uncertain)?;
        let index = dir.path().join("index");
        copy_index(&repo.index, &index)?;
        let objects = dir.path().join("objects");
        fs::create_dir_all(objects.join("info")).map_err(|_| Uncertain)?;
        let mut alternate = repo.objects.as_os_str().as_encoded_bytes().to_vec();
        alternate.push(b'\n');
        fs::write(objects.join("info/alternates"), alternate).map_err(|_| Uncertain)?;
        let git = Git {
            objects: Some(objects),
            ..repo.git.with_index(&index)
        };
        Ok(Self { dir, git })
    }
}

struct IndexLock(PathBuf);

impl IndexLock {
    fn acquire(index: &Path) -> Result<Self> {
        let path = index.with_extension("lock");
        fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&path)
            .map_err(|error| {
                if error.kind() == io::ErrorKind::AlreadyExists {
                    Stale
                } else {
                    Uncertain
                }
            })?;
        Ok(Self(path))
    }

    fn prepare(&self, prepared: &Path) -> Result<()> {
        fs::copy(prepared, &self.0).map_err(|_| Uncertain)?;
        fs::File::open(&self.0)
            .and_then(|file| file.sync_all())
            .map_err(|_| Uncertain)
    }

    fn install(mut self, index: &Path) -> Result<()> {
        fs::rename(&self.0, index).map_err(|_| Uncertain)?;
        self.0.clear();
        Ok(())
    }
}

impl Drop for IndexLock {
    fn drop(&mut self) {
        if !self.0.as_os_str().is_empty() {
            let _ = fs::remove_file(&self.0);
        }
    }
}

fn copy_index(from: &Path, to: &Path) -> Result<()> {
    let metadata = fs::symlink_metadata(from).map_err(|error| {
        if error.kind() == io::ErrorKind::NotFound {
            Unusable
        } else {
            Uncertain
        }
    })?;
    if !metadata.is_file() {
        return Err(Unusable);
    }
    if metadata.len() > MAX_INDEX {
        return Err(TooLarge);
    }
    fs::copy(from, to).map_err(|_| Uncertain)?;
    Ok(())
}

fn directory_identity(path: &Path) -> Result<(u64, u64)> {
    let meta = fs::metadata(path).map_err(|_| Unusable)?;
    if !meta.is_dir() {
        return Err(Unusable);
    }
    Ok((meta.dev(), meta.ino()))
}

fn line(bytes: &[u8]) -> Result<&str> {
    let line =
        std::str::from_utf8(bytes.strip_suffix(b"\n").ok_or(Unusable)?).map_err(|_| Unusable)?;
    if line.is_empty() || line.chars().any(char::is_control) {
        return Err(Unusable);
    }
    Ok(line)
}

fn path_line(bytes: &[u8]) -> Result<PathBuf> {
    let path = PathBuf::from(line(bytes)?);
    if !path.is_absolute() {
        return Err(Unusable);
    }
    Ok(path)
}

fn valid_path(path: &str) -> bool {
    !path.chars().any(char::is_control)
        && path
            .split('/')
            .all(|part| !matches!(part, "" | "." | ".." | ".git"))
}

fn regular_file_size(root: &Path, path: &str) -> Result<u64> {
    let mut cursor = root.to_path_buf();
    let mut parts = path.split('/').peekable();
    while let Some(part) = parts.next() {
        cursor.push(part);
        match fs::symlink_metadata(&cursor) {
            Ok(meta) if parts.peek().is_none() && meta.is_file() => return Ok(meta.len()),
            Ok(meta) if parts.peek().is_some() && meta.is_dir() => (),
            Ok(_) => return Err(Unusable),
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(0),
            Err(_) => return Err(Unusable),
        }
    }
    Err(Unusable)
}

fn fields(bytes: &[u8]) -> impl Iterator<Item = &[u8]> {
    bytes
        .split(|&byte| byte == 0)
        .filter(|entry| !entry.is_empty())
}

fn unrelated<'a>(index: &'a [u8], selected: &BTreeSet<&str>) -> Result<BTreeSet<&'a [u8]>> {
    let mut entries = BTreeSet::new();
    for entry in fields(index) {
        let tab = entry
            .iter()
            .position(|&byte| byte == b'\t')
            .ok_or(Unusable)?;
        let path = &entry[tab + 1..];
        if !std::str::from_utf8(path).is_ok_and(|path| selected.contains(path)) {
            entries.insert(entry);
        }
    }
    Ok(entries)
}

fn text(bytes: &[u8]) -> Result<&str> {
    let text = std::str::from_utf8(bytes).map_err(|_| Unusable)?;
    if text
        .chars()
        .any(|ch| ch.is_control() && !matches!(ch, '\n' | '\r' | '\t'))
    {
        return Err(Unusable);
    }
    Ok(text)
}

#[derive(Clone)]
struct Git {
    cwd: PathBuf,
    deadline: Instant,
    index: Option<PathBuf>,
    objects: Option<PathBuf>,
}

impl Git {
    fn with_index(&self, index: &Path) -> Self {
        Self {
            index: Some(index.to_owned()),
            ..self.clone()
        }
    }

    async fn run<S: AsRef<OsStr>>(
        &self,
        args: impl IntoIterator<Item = S>,
        input: Option<&[u8]>,
    ) -> Result<Vec<u8>> {
        let out = self.output(args, input).await?;
        if !out.status.success() {
            return Err(Unusable);
        }
        Ok(out.stdout)
    }

    async fn configured_hooks(&self) -> Result<PathBuf> {
        let out = self
            .invoke(
                ["rev-parse", "--path-format=absolute", "--git-path", "hooks"],
                None,
                true,
            )
            .await?;
        if !out.status.success() {
            return Err(Unusable);
        }
        path_line(&out.stdout)
    }

    async fn output<S: AsRef<OsStr>>(
        &self,
        args: impl IntoIterator<Item = S>,
        input: Option<&[u8]>,
    ) -> Result<Output> {
        self.invoke(args, input, false).await
    }

    async fn invoke<S: AsRef<OsStr>>(
        &self,
        args: impl IntoIterator<Item = S>,
        input: Option<&[u8]>,
        read_hooks_path: bool,
    ) -> Result<Output> {
        if Instant::now() >= self.deadline {
            return Err(Uncertain);
        }
        let mut command = Command::new("git");
        // Ignore inherited Git repository/index/argv configuration. Keep normal
        // user configuration and identity for the local commit.
        for (key, _) in
            std::env::vars_os().filter(|(key, _)| key.as_encoded_bytes().starts_with(b"GIT_"))
        {
            command.env_remove(key);
        }
        // Match the test fixtures: host config (e.g. Git LFS) must not affect them.
        #[cfg(test)]
        command
            .env("GIT_CONFIG_NOSYSTEM", "1")
            .env("GIT_CONFIG_GLOBAL", "/dev/null");
        if !read_hooks_path {
            command.args(["-c", "core.hooksPath=/dev/null"]);
        }
        command
            .current_dir(&self.cwd)
            .env("LC_ALL", "C")
            .env("GIT_OPTIONAL_LOCKS", "0")
            .env("GIT_NO_LAZY_FETCH", "1")
            .env("GIT_NO_REPLACE_OBJECTS", "1")
            .env("GIT_TERMINAL_PROMPT", "0")
            .args([
                "--no-pager",
                "--literal-pathspecs",
                "-c",
                "core.fsmonitor=false",
                "-c",
                "core.untrackedCache=false",
                "-c",
                "core.splitIndex=false",
                "-c",
                "core.quotePath=false",
                "-c",
                "core.trustctime=true",
                "-c",
                "core.checkStat=default",
                "-c",
                "core.ignoreStat=false",
                "-c",
                "gc.auto=0",
                "-c",
                "maintenance.auto=false",
            ])
            .args(args)
            .stdin(if input.is_some() {
                Stdio::piped()
            } else {
                Stdio::null()
            })
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true);
        if let Some(index) = &self.index {
            command.env("GIT_INDEX_FILE", index);
        }
        if let Some(objects) = &self.objects {
            command.env("GIT_OBJECT_DIRECTORY", objects);
        }
        let mut child = command.spawn().map_err(|error| {
            if error.kind() == io::ErrorKind::NotFound && !self.cwd.is_dir() {
                Unusable
            } else {
                Uncertain
            }
        })?;
        let stdout = child.stdout.take().unwrap();
        let stderr = child.stderr.take().unwrap();
        let stdin = child.stdin.take();
        let result = timeout_at(self.deadline, async {
            let (status, stdout, stderr, written) = tokio::try_join!(
                async { child.wait().await.map_err(|_| Uncertain) },
                bounded(stdout, MAX_OUTPUT, TooLarge),
                bounded(stderr, 32 * 1024, Uncertain),
                async {
                    Ok(match (stdin, input) {
                        (Some(mut stdin), Some(input)) => stdin.write_all(input).await,
                        _ => Ok(()),
                    })
                },
            )?;
            if status.success() {
                written.map_err(|_| Uncertain)?;
            }
            Ok(Output {
                status,
                stdout,
                stderr,
            })
        })
        .await;
        match result {
            Ok(Ok(out)) => Ok(out),
            failure => {
                // Reap Git before releasing index/temporary directory guards.
                let _ = child.kill().await;
                match failure {
                    Ok(Err(error)) => Err(error),
                    _ => Err(Uncertain),
                }
            }
        }
    }
}

async fn bounded(
    stream: impl AsyncRead + Unpin,
    limit: usize,
    overflow: GitError,
) -> Result<Vec<u8>> {
    let mut bytes = Vec::new();
    stream
        .take(limit as u64 + 1)
        .read_to_end(&mut bytes)
        .await
        .map_err(|_| Uncertain)?;
    if bytes.len() > limit {
        return Err(overflow);
    }
    Ok(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn git(root: &Path, args: &[&str]) -> String {
        let output = std::process::Command::new("git")
            .current_dir(root)
            .env("GIT_CONFIG_NOSYSTEM", "1")
            .env("GIT_CONFIG_GLOBAL", "/dev/null")
            .args(args)
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "git {args:?}: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        String::from_utf8(output.stdout).unwrap()
    }

    fn repository() -> TempDir {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        git(root, &["init", "-q", "-b", "main"]);
        git(root, &["config", "user.name", "Glowkin Test"]);
        git(root, &["config", "user.email", "test@example.invalid"]);
        git(root, &["config", "commit.gpgSign", "false"]);
        git(root, &["config", "core.hooksPath", "/dev/null"]);
        for path in ["modify", "delete", "unrelated"] {
            fs::write(root.join(path), "initial\n").unwrap();
        }
        git(root, &["add", "."]);
        git(root, &["commit", "-qm", "Initial"]);
        dir
    }

    #[tokio::test]
    async fn commits_only_frozen_selection_and_preserves_unrelated_staging() {
        let dir = repository();
        let root = dir.path();
        fs::write(root.join("modify"), "reviewed\n").unwrap();
        fs::remove_file(root.join("delete")).unwrap();
        fs::write(root.join("-new[*]"), "untracked\n").unwrap();
        fs::write(root.join("unrelated"), "staged\n").unwrap();
        git(root, &["add", "unrelated"]);
        fs::write(root.join("unrelated"), "unstaged\n").unwrap();
        let index = fs::read(root.join(".git/index")).unwrap();
        let review = read(root, "pane").await.unwrap();
        assert_eq!(review.branch, "main");
        assert_eq!(review.files.len(), 4);
        assert_eq!(index, fs::read(root.join(".git/index")).unwrap());
        assert!(
            review.files.iter().any(|file| file.path == "modify"
                && file.diff_lines.iter().any(|line| line == "+reviewed"))
        );
        commit(
            root,
            "pane",
            &review.revision,
            &["modify".into(), "delete".into(), "-new[*]".into()],
            "Reviewed",
            async {
                // Changes after freezing must stay in the worktree, not enter the commit.
                fs::write(root.join("modify"), "later\n").unwrap();
                Ok(())
            },
        )
        .await
        .unwrap();
        assert_eq!(git(root, &["show", "HEAD:modify"]), "reviewed\n");
        assert_eq!(git(root, &["show", "HEAD:-new[*]"]), "untracked\n");
        assert_eq!(
            git(root, &["ls-tree", "--name-only", "HEAD"]),
            "-new[*]\nmodify\nunrelated\n"
        );
        assert_eq!(git(root, &["show", ":unrelated"]), "staged\n");
        assert_eq!(
            git(root, &["diff", "--cached", "--name-only"]),
            "unrelated\n"
        );
        assert_eq!(fs::read_to_string(root.join("modify")).unwrap(), "later\n");
    }

    #[tokio::test]
    async fn rejects_a_repository_with_a_configured_filter() {
        let dir = repository();
        let root = dir.path();
        git(root, &["config", "filter.test.clean", "false"]);
        assert!(matches!(read(root, "pane").await, Err(Unusable)));
    }

    #[tokio::test]
    async fn rejects_a_commit_that_requires_signing() {
        let dir = repository();
        let root = dir.path();
        fs::write(root.join("modify"), "reviewed\n").unwrap();
        let review = read(root, "pane").await.unwrap();
        let head = git(root, &["rev-parse", "HEAD"]);
        git(root, &["config", "commit.gpgSign", "true"]);
        let result = commit(
            root,
            "pane",
            &review.revision,
            &["modify".into()],
            "Reviewed",
            async { Ok(()) },
        )
        .await;
        assert_eq!(result, Err(Unusable));
        assert_eq!(git(root, &["rev-parse", "HEAD"]), head);
    }

    #[tokio::test]
    async fn stale_review_does_not_change_head_or_index() {
        let dir = repository();
        let root = dir.path();
        fs::write(root.join("modify"), "reviewed\n").unwrap();
        let review = read(root, "pane").await.unwrap();
        let head = git(root, &["rev-parse", "HEAD"]);
        let index = fs::read(root.join(".git/index")).unwrap();
        fs::write(root.join("modify"), "not reviewed\n").unwrap();
        assert_eq!(
            commit(
                root,
                "pane",
                &review.revision,
                &["modify".into()],
                "Reviewed",
                async { Ok(()) }
            )
            .await,
            Err(Stale)
        );
        assert_eq!(git(root, &["rev-parse", "HEAD"]), head);
        assert_eq!(fs::read(root.join(".git/index")).unwrap(), index);
        assert!(!root.join(".git/index.lock").exists());
    }
}
