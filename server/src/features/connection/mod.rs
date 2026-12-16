use std::{io, path::PathBuf};

use tokio::net::TcpListener;
use uuid::Uuid;

use super::workspace::Tmux;

mod domain;
#[path = "adapters/inbound/http.rs"]
mod http;

#[derive(Default)]
pub(crate) struct Capabilities {
    pub(crate) pane_input: bool,
    pub(crate) terminal_input: bool,
    pub(crate) pi_commands: bool,
    pub(crate) pi_history: bool,
    pub(crate) pi_new_session: bool,
    pub(crate) resume_saved_chat: bool,
    pub(crate) start_agent: bool,
    pub(crate) open_project: bool,
    pub(crate) git_changes: bool,
    pub(crate) close_pane: bool,
}

pub(crate) async fn serve(
    listener: TcpListener,
    capabilities: Capabilities,
    tmux_socket: Option<PathBuf>,
    saved_chat_root: Option<PathBuf>,
) -> io::Result<()> {
    let snapshot = domain::Snapshot {
        revision: Uuid::new_v4().simple().to_string(),
    };
    let state = http::BridgeState::new(
        snapshot,
        Tmux::new(tmux_socket),
        capabilities,
        saved_chat_root,
    );
    http::serve(listener, state).await
}
