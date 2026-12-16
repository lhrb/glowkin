use std::{io, num::NonZeroU16, path::PathBuf};

use clap::Parser;
use tokio::net::TcpListener;

use features::connection::Capabilities;

mod features {
    pub mod connection;
    pub mod workspace;
}

#[derive(Parser)]
#[command(about = "Run independently of Android and Pi; Ctrl-C stops only this bridge.")]
struct Args {
    /// Trusted interface address (default: loopback).
    #[arg(long, default_value = "127.0.0.1")]
    bind: String,
    #[arg(long, default_value = "8787")]
    port: NonZeroU16,
    /// Connect to this tmux socket instead of the default socket.
    #[arg(long, value_name = "PATH")]
    tmux_socket: Option<PathBuf>,
    /// Allow reachable peers to control eligible Pi chats.
    #[arg(long)]
    enable_pane_input: bool,
    /// Allow reachable peers to send raw input into eligible tmux panes.
    #[arg(long)]
    enable_terminal_input: bool,
    /// Allow reachable peers to list and run Pi prompts and skills (requires pane input).
    #[arg(long)]
    enable_pi_commands: bool,
    /// Allow reachable peers to read Pi history, including inactive branches, and navigate with pane input.
    #[arg(long)]
    enable_pi_history: bool,
    /// Allow reachable peers to start a fresh session in eligible Pi chats (requires pane input).
    #[arg(long)]
    enable_pi_new_session: bool,
    /// Allow reachable peers to discover and resume saved Pi chats.
    #[arg(long)]
    enable_saved_chat: bool,
    /// Limit saved chats to the canonical directory and its descendants.
    #[arg(long, value_name = "PATH", requires = "enable_saved_chat")]
    saved_chat_root: Option<PathBuf>,
    /// Allow reachable peers to start Pi in eligible project folders.
    #[arg(long)]
    enable_start_agent: bool,
    /// Allow reachable peers to browse ~/workspace and start Pi in its folders.
    #[arg(long)]
    enable_open_project: bool,
    /// Allow reachable peers to review diffs and commit in eligible Pi worktrees.
    #[arg(long)]
    enable_git_changes: bool,
    /// Allow reachable peers to close eligible tmux panes.
    #[arg(long)]
    enable_close_pane: bool,
}

#[tokio::main(flavor = "current_thread")]
async fn main() -> io::Result<()> {
    let args = Args::parse();
    eprintln!(
        "WARNING: unauthenticated HTTP PC control for trusted networks only. \
        Any reachable peer can read eligible pane contents. \
        Never expose publicly; restrict peers with firewall/Tailscale policy."
    );
    if args.enable_pane_input {
        eprintln!(
            "WARNING: pane input is enabled. Any reachable peer can control eligible Pi chats \
            and potentially execute commands as the pane's user."
        );
    }
    if args.enable_terminal_input {
        eprintln!(
            "WARNING: terminal input is enabled. Any reachable peer can type into eligible tmux panes \
            and potentially execute commands as the pane's user."
        );
    }
    if args.enable_pane_input && args.enable_pi_commands {
        eprintln!(
            "WARNING: Pi commands are enabled. Any reachable peer can list and invoke prompts \
            and skills in eligible Pi chats."
        );
    }
    if args.enable_pi_history {
        eprintln!(
            "WARNING: Pi history is enabled. Any reachable peer can read inactive branches \
            in eligible Pi chats and navigate if pane input is enabled."
        );
    }
    if args.enable_pane_input && args.enable_pi_new_session {
        eprintln!(
            "WARNING: Pi new session is enabled. Any reachable peer can start a fresh session \
            in eligible Pi chats."
        );
    }
    let saved_chat_root = args
        .saved_chat_root
        .as_deref()
        .map(features::workspace::SavedChats::resolve_root)
        .transpose()
        .map_err(|error| io::Error::other(format!("invalid --saved-chat-root: {error}")))?;
    if args.enable_saved_chat {
        eprintln!(
            "WARNING: saved chats are enabled. Any reachable peer can discover eligible saved Pi \
            chats and resume them as the tmux user."
        );
    }
    if args.enable_start_agent {
        eprintln!(
            "WARNING: agent launch is enabled. Any reachable peer can start Pi as the tmux user \
            in eligible project folders."
        );
    }
    if args.enable_open_project {
        eprintln!(
            "WARNING: Open project is enabled. Any reachable peer can browse ~/workspace \
            and start Pi as the tmux user in its eligible folders."
        );
    }
    if args.enable_git_changes {
        eprintln!(
            "WARNING: Git changes enabled. Any reachable peer can read diffs and create local commits in eligible Pi worktrees."
        );
    }
    if args.enable_close_pane {
        eprintln!(
            "WARNING: Close pane is enabled. Any reachable peer can terminate eligible tmux panes and their running work."
        );
    }
    let listener = TcpListener::bind((args.bind.as_str(), args.port.get())).await?;
    println!("Bridge listening on {}", listener.local_addr()?);
    tokio::select! {
        result = tokio::signal::ctrl_c() => result,
        result = features::connection::serve(
            listener,
            Capabilities {
                pane_input: args.enable_pane_input,
                terminal_input: args.enable_terminal_input,
                pi_commands: args.enable_pi_commands,
                pi_history: args.enable_pi_history,
                pi_new_session: args.enable_pi_new_session,
                resume_saved_chat: args.enable_saved_chat,
                start_agent: args.enable_start_agent,
                open_project: args.enable_open_project,
                git_changes: args.enable_git_changes,
                close_pane: args.enable_close_pane,
            },
            args.tmux_socket,
            saved_chat_root,
        ) => result,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn terminal_input_is_an_independent_opt_in() {
        let pane_only = Args::try_parse_from(["bridge", "--enable-pane-input"]).unwrap();
        assert!(!pane_only.enable_terminal_input);

        let terminal_only = Args::try_parse_from(["bridge", "--enable-terminal-input"]).unwrap();
        assert!(terminal_only.enable_terminal_input);
        assert!(!terminal_only.enable_pane_input);
    }

    #[test]
    fn close_pane_replaces_close_window_as_an_opt_in() {
        assert!(!Args::try_parse_from(["bridge"]).unwrap().enable_close_pane);
        assert!(
            Args::try_parse_from(["bridge", "--enable-close-pane"])
                .unwrap()
                .enable_close_pane
        );
        assert!(Args::try_parse_from(["bridge", "--enable-close-window"]).is_err());
    }

    #[test]
    fn pi_commands_are_an_independent_opt_in() {
        let input_only = Args::try_parse_from(["bridge", "--enable-pane-input"]).unwrap();
        assert!(input_only.enable_pane_input);
        assert!(!input_only.enable_pi_commands);

        let commands_only = Args::try_parse_from(["bridge", "--enable-pi-commands"]).unwrap();
        assert!(commands_only.enable_pi_commands);
        assert!(!commands_only.enable_pane_input);
    }

    #[test]
    fn pi_new_session_is_an_independent_opt_in() {
        let other_flags =
            Args::try_parse_from(["bridge", "--enable-pane-input", "--enable-pi-commands"])
                .unwrap();
        assert!(!other_flags.enable_pi_new_session);

        let new_session_only = Args::try_parse_from(["bridge", "--enable-pi-new-session"]).unwrap();
        assert!(new_session_only.enable_pi_new_session);
        assert!(!new_session_only.enable_pane_input);
        assert!(!new_session_only.enable_pi_commands);
    }
}
