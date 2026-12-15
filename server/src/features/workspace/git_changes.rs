use std::{path::PathBuf, sync::Arc};

use serde::Serialize;
use tokio::sync::Semaphore;

use super::{PaneTarget, PiChatError, PiInstanceId, Tmux, git};

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum GitError {
    Stale,
    Unusable,
    TooLarge,
    Uncertain,
}

#[derive(Serialize)]
pub(crate) struct GitReview {
    pub worktree: String,
    pub branch: String,
    pub revision: String,
    pub files: Vec<GitFile>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct GitFile {
    pub path: String,
    pub diff_lines: Vec<String>,
}

pub(crate) struct GitCommit {
    pub pane: PaneTarget,
    pub instance_id: String,
    pub bridge_revision: String,
    pub revision: String,
    pub paths: Vec<String>,
    pub message: String,
}

pub(crate) async fn commit_git_changes(
    tmux: Arc<Tmux>,
    slot: Arc<Semaphore>,
    command: GitCommit,
) -> Result<(), GitError> {
    let permit = slot.try_acquire_owned().map_err(|_| GitError::Uncertain)?;
    // Finish the index/ref operation even if the caller drops the response future.
    tokio::spawn(async move {
        let _permit = permit;
        let instance = PiInstanceId::new(&command.instance_id).ok_or(GitError::Unusable)?;
        GitTarget {
            tmux: &tmux,
            pane: command.pane,
            instance,
            bridge_revision: &command.bridge_revision,
        }
        .commit(&command.revision, &command.paths, &command.message)
        .await
    })
    .await
    .map_err(|_| GitError::Uncertain)?
}

pub(crate) async fn read_git_changes(
    tmux: &Tmux,
    slot: &Semaphore,
    pane: PaneTarget,
    instance: PiInstanceId<'_>,
    bridge_revision: &str,
) -> Result<GitReview, GitError> {
    let _permit = slot.try_acquire().map_err(|_| GitError::Uncertain)?;
    GitTarget {
        tmux,
        pane,
        instance,
        bridge_revision,
    }
    .read()
    .await
}

struct GitTarget<'a> {
    tmux: &'a Tmux,
    pane: PaneTarget,
    instance: PiInstanceId<'a>,
    bridge_revision: &'a str,
}

impl GitTarget<'_> {
    async fn path(&self) -> Result<PathBuf, GitError> {
        self.tmux
            .git_pane_path(&self.pane, self.instance)
            .await
            .map_err(|error| match error {
                PiChatError::Unsupported => GitError::Unusable,
                PiChatError::Exited | PiChatError::Conflict => GitError::Stale,
                PiChatError::Uncertain => GitError::Uncertain,
            })
    }

    fn scope(&self) -> String {
        let pane = &self.pane;
        format!(
            "{}:{}:{}:{}:{}:{}:{}",
            self.bridge_revision,
            pane.session.session_id,
            pane.session.server_pid,
            pane.session.server_start,
            pane.window_id,
            pane.pane_id,
            self.instance.as_str()
        )
    }

    async fn read(&self) -> Result<GitReview, GitError> {
        let path = self.path().await?;
        let review = git::read(&path, &self.scope()).await?;
        if self.path().await? != path {
            return Err(GitError::Stale);
        }
        Ok(review)
    }

    async fn commit(
        &self,
        revision: &str,
        paths: &[String],
        message: &str,
    ) -> Result<(), GitError> {
        let path = self.path().await?;
        git::commit(&path, &self.scope(), revision, paths, message, async {
            if self.path().await? != path {
                return Err(GitError::Stale);
            }
            Ok(())
        })
        .await
    }
}
