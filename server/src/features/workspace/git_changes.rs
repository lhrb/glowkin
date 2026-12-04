use std::path::PathBuf;

use serde::Serialize;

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

pub(crate) struct GitTarget<'a> {
    pub tmux: &'a Tmux,
    pub pane: PaneTarget,
    pub instance: PiInstanceId<'a>,
    pub bridge_revision: &'a str,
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

    pub(crate) async fn read(&self) -> Result<GitReview, GitError> {
        let path = self.path().await?;
        let review = git::read(&path, &self.scope()).await?;
        if self.path().await? != path {
            return Err(GitError::Stale);
        }
        Ok(review)
    }

    pub(crate) async fn commit(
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
