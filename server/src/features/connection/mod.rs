use std::{io, path::PathBuf};

use tokio::net::TcpListener;
use uuid::Uuid;

use super::workspace::Tmux;

mod domain;
#[path = "adapters/inbound/http.rs"]
mod http;

pub(crate) async fn serve(
    listener: TcpListener,
    enable_pane_input: bool,
    enable_pi_commands: bool,
    enable_pi_new_session: bool,
    enable_start_agent: bool,
    enable_git_changes: bool,
    tmux_socket: Option<PathBuf>,
) -> io::Result<()> {
    let snapshot = domain::Snapshot {
        revision: Uuid::new_v4().simple().to_string(),
    };
    let state = http::BridgeState::new(
        snapshot,
        Tmux::new(tmux_socket),
        enable_pane_input,
        enable_pi_commands,
        enable_pi_new_session,
        enable_start_agent,
        enable_git_changes,
    );
    http::serve(listener, state).await
}
