#[path = "adapters/outbound/git.rs"]
mod git;
mod git_changes;

pub(crate) use git_changes::{GitError, GitTarget};
mod pi_chat;
#[path = "adapters/outbound/pi_chat_socket.rs"]
mod pi_chat_socket;
#[path = "adapters/outbound/tmux.rs"]
mod tmux;

pub(crate) use pi_chat::{
    DraftText, PiChatError, PiCommandInvocation, PiHistoryNavigation, PiInstanceId, PiModelChange,
    PiModelUpdate, StopRevision, UnreadToken, edit_pi_draft, list_pi_commands, list_pi_history,
    navigate_pi_history, new_pi_session, pi_model_settings, read_pi_chat, run_pi_command,
    send_pi_draft, stop_pi_run, stream_pi_draft,
};
pub(crate) use pi_chat_socket::{ChatSnapshot, REQUEST_LIMIT as CHAT_REQUEST_LIMIT};
pub(crate) use tmux::Tmux;

pub(crate) enum Workspace {
    Ready(Session),
    NoSession,
    MultipleSessions,
    Unavailable,
}

pub(crate) struct Session {
    pub target: Target,
    pub name: String,
    pub panes: Vec<Pane>,
}

pub(crate) struct Pane {
    pub window_id: String,
    pub pane_id: String,
    pub name: Option<String>,
    pub eligible: bool,
    pub folder: Option<Folder>,
    pub working_directory: Option<String>,
    pub activity: Option<PaneActivity>,
    pub unread: bool,
    pub mode: Option<PaneMode>,
    pub topic: Option<String>,
}

#[derive(Clone, Copy)]
pub(crate) enum PaneMode {
    Terminal,
    Pi,
}

#[derive(Clone, Copy)]
pub(crate) enum PaneActivity {
    Busy,
    Idle,
    Done,
    NeedsInput,
    Permission,
}

pub(crate) struct Folder {
    pub key: String,
    pub name: String,
}

#[derive(Clone, Copy)]
pub(crate) struct Target {
    pub session_id: u32,
    pub server_pid: u32,
    pub server_start: u64,
}

pub(crate) struct PaneTarget {
    pub session: Target,
    pub window_id: u32,
    pub pane_id: u32,
}

pub(crate) struct PaneInputCommand {
    pub target: PaneTarget,
    pub input: PaneInput,
}

pub(crate) enum PaneInput {
    Text(LiteralText),
    Command(LiteralText),
    Key(PaneKey),
}

pub(crate) struct LiteralText(String);

impl LiteralText {
    pub(crate) fn new(text: String) -> Option<Self> {
        (!text.is_empty()
            && text.len() <= 256
            && !text
                .chars()
                .any(|ch| ch.is_control() || matches!(ch, '\u{2028}' | '\u{2029}')))
        .then_some(Self(text))
    }

    pub(crate) fn as_str(&self) -> &str {
        &self.0
    }
}

pub(crate) enum PaneKey {
    Enter,
    Escape,
    Up,
    Down,
    Left,
    Right,
    Backspace,
    CtrlC,
    CtrlO,
}

pub(crate) enum InputError {
    Rejected,
    Uncertain,
}

pub(crate) enum ReadError {
    TargetUnavailable,
    PiActive,
    CaptureFailed,
}

pub(crate) enum CloseError {
    Conflict,
    Uncertain,
}

pub(crate) enum OpenError {
    Unavailable,
    Uncertain,
}
