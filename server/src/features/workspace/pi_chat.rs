use std::sync::Arc;

use super::{
    PaneTarget, Tmux,
    pi_chat_socket::{self, ChatSnapshot, CommandList, DraftStream, ModelSettings},
};

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) struct PiInstanceId<'a>(&'a str);

impl<'a> PiInstanceId<'a> {
    pub(crate) fn new(id: &'a str) -> Option<Self> {
        is_hex_token(id).then_some(Self(id))
    }

    pub(super) fn as_str(self) -> &'a str {
        self.0
    }
}

pub(super) fn is_hex_token(value: &str) -> bool {
    value.len() == 32
        && value
            .bytes()
            .all(|byte| matches!(byte, b'0'..=b'9' | b'a'..=b'f'))
}

pub(crate) struct StopRevision<'a>(&'a str);

impl<'a> StopRevision<'a> {
    pub(crate) fn new(value: &'a str) -> Option<Self> {
        is_hex_token(value).then_some(Self(value))
    }

    pub(super) fn as_str(&self) -> &'a str {
        self.0
    }
}

pub(crate) struct UnreadToken<'a>(&'a str);

impl<'a> UnreadToken<'a> {
    pub(crate) fn new(value: &'a str) -> Option<Self> {
        let (source, event) = value.split_at_checked(32)?;
        PiInstanceId::new(source)?;
        PiInstanceId::new(event)?;
        Some(Self(value))
    }

    pub(super) fn as_str(&self) -> &'a str {
        self.0
    }

    fn source(&self) -> &'a str {
        &self.0[..32]
    }
}

pub(crate) struct DraftText<'a>(&'a str);

impl<'a> DraftText<'a> {
    pub(crate) fn new(text: &'a str) -> Option<Self> {
        (text.len() <= 16384
            && !text.chars().any(|ch| {
                (ch.is_control() && !matches!(ch, '\n' | '\t'))
                    || matches!(ch, '\u{2028}' | '\u{2029}')
            }))
        .then_some(Self(text))
    }

    pub(super) fn as_str(&self) -> &str {
        self.0
    }

    pub(crate) fn is_blank(&self) -> bool {
        self.0
            .trim_matches(|ch: char| ch.is_whitespace() || ch == '\u{feff}')
            .is_empty()
    }
}

pub(crate) struct PiCommandInvocation<'a> {
    pub(super) revision: &'a str,
    pub(super) name: &'a str,
    pub(super) arguments: DraftText<'a>,
}

impl<'a> PiCommandInvocation<'a> {
    pub(crate) fn new(revision: &'a str, name: &'a str, arguments: &'a str) -> Option<Self> {
        if !is_hex_token(revision) || !valid_command_name(name) {
            return None;
        }
        Some(Self {
            revision,
            name,
            arguments: DraftText::new(arguments)?,
        })
    }
}

pub(super) fn valid_command_name(name: &str) -> bool {
    name.len() <= 128
        && name
            .as_bytes()
            .first()
            .is_some_and(u8::is_ascii_alphanumeric)
        && name
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'.' | b':' | b'-'))
}

pub(crate) struct PiHistoryNavigation<'a> {
    pub(super) revision: &'a str,
    pub(super) node_id: &'a str,
    pub(super) summarize: bool,
    pub(super) operation_id: &'a str,
}

impl<'a> PiHistoryNavigation<'a> {
    pub(crate) fn new(
        revision: &'a str,
        node_id: &'a str,
        summarize: bool,
        operation_id: &'a str,
    ) -> Option<Self> {
        (is_hex_token(revision) && valid_history_id(node_id) && is_hex_token(operation_id))
            .then_some(Self {
                revision,
                node_id,
                summarize,
                operation_id,
            })
    }
}

pub(super) fn valid_history_id(id: &str) -> bool {
    (1..=64).contains(&id.len())
        && id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'-'))
}

pub(crate) enum PiModelChange<'a> {
    Model { provider: &'a str, id: &'a str },
    Effort { effort: &'a str },
}

pub(crate) struct PiModelUpdate<'a> {
    pub(super) revision: &'a str,
    pub(super) change: PiModelChange<'a>,
}

impl<'a> PiModelUpdate<'a> {
    pub(crate) fn new(revision: &'a str, change: PiModelChange<'a>) -> Option<Self> {
        let valid_change = match change {
            PiModelChange::Model { provider, id } => {
                valid_model_identifier(provider) && valid_model_identifier(id)
            }
            PiModelChange::Effort { effort } => valid_model_identifier(effort),
        };
        (is_hex_token(revision) && valid_change).then_some(Self { revision, change })
    }
}

pub(super) fn valid_model_identifier(value: &str) -> bool {
    (1..=256).contains(&value.len())
}

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum PiChatError {
    Unsupported,
    Exited,
    Conflict,
    Uncertain,
}

pub(crate) async fn read_pi_chat(
    tmux: &Tmux,
    target: PaneTarget,
    expected: Option<PiInstanceId<'_>>,
    include_details: bool,
    opening: bool,
    include_stop: bool,
    include_activity: bool,
) -> Result<(ChatSnapshot, Option<String>), PiChatError> {
    // Capture before the snapshot. An event published during or after the read
    // is not evidence that the new attention was seen.
    let (marker, unread) = if opening && expected.is_none() {
        tokio::join!(biased; tmux.pi_chat_marker(&target), tmux.unread_token(&target))
    } else {
        (tmux.pi_chat_marker(&target).await, None)
    };
    let marker = marker?;
    let instance = active_instance(marker.as_deref(), expected)?;
    let snapshot = pi_chat_socket::read(
        &target,
        instance,
        include_details,
        unread.is_some(),
        include_stop,
        include_activity,
    )
    .await?;
    let unread = unread.filter(|token| {
        UnreadToken::new(token)
            .is_some_and(|token| snapshot.signal_source.as_deref() == Some(token.source()))
    });
    Ok((snapshot, unread))
}

pub(crate) async fn stream_pi_draft(
    tmux: &Tmux,
    target: PaneTarget,
    expected: PiInstanceId<'_>,
) -> Result<DraftStream, PiChatError> {
    let marker = tmux.pi_chat_marker(&target).await?;
    let instance = active_instance(marker.as_deref(), Some(expected))?;
    pi_chat_socket::subscribe(&target, instance).await
}

pub(crate) async fn edit_pi_draft(
    tmux: &Tmux,
    target: PaneTarget,
    expected: PiInstanceId<'_>,
    draft_revision: &str,
    text: DraftText<'_>,
    include_revision: bool,
) -> Result<Option<String>, PiChatError> {
    let marker = tmux.pi_chat_marker(&target).await?;
    let instance = active_instance(marker.as_deref(), Some(expected))?;
    pi_chat_socket::edit(&target, instance, draft_revision, text, include_revision).await
}

pub(crate) async fn send_pi_draft(
    tmux: &Tmux,
    target: PaneTarget,
    expected: PiInstanceId<'_>,
    draft_revision: &str,
    text: DraftText<'_>,
) -> Result<(), PiChatError> {
    let marker = tmux.pi_chat_marker(&target).await?;
    let instance = active_instance(marker.as_deref(), Some(expected)).map_err(|error| {
        if error == PiChatError::Exited {
            PiChatError::Conflict
        } else {
            error
        }
    })?;
    pi_chat_socket::send(&target, instance, draft_revision, text).await
}

pub(crate) async fn stop_pi_run(
    tmux: &Tmux,
    target: PaneTarget,
    expected: PiInstanceId<'_>,
    stop_revision: StopRevision<'_>,
) -> Result<(), PiChatError> {
    let marker = tmux.pi_chat_marker(&target).await?;
    let instance = active_instance(marker.as_deref(), Some(expected))?;
    pi_chat_socket::stop_run(&target, instance, stop_revision).await
}

pub(crate) async fn list_pi_commands(
    tmux: &Tmux,
    target: PaneTarget,
    expected: PiInstanceId<'_>,
) -> Result<CommandList, PiChatError> {
    let marker = tmux.pi_chat_marker(&target).await?;
    let instance = active_instance(marker.as_deref(), Some(expected))?;
    pi_chat_socket::list_commands(&target, instance).await
}

pub(crate) async fn run_pi_command(
    tmux: &Tmux,
    target: PaneTarget,
    expected: PiInstanceId<'_>,
    invocation: PiCommandInvocation<'_>,
) -> Result<(), PiChatError> {
    let marker = tmux.pi_chat_marker(&target).await?;
    let instance = active_instance(marker.as_deref(), Some(expected))?;
    pi_chat_socket::run_command(&target, instance, invocation).await
}

pub(crate) struct PiHistoryReader {
    tmux: Arc<Tmux>,
}

impl PiHistoryReader {
    pub(crate) fn new(tmux: Arc<Tmux>) -> Self {
        Self { tmux }
    }

    pub(crate) async fn list(
        &self,
        target: PaneTarget,
        expected: PiInstanceId<'_>,
    ) -> Result<PiHistory, PiChatError> {
        let marker = self.tmux.pi_chat_marker(&target).await?;
        let instance = active_instance(marker.as_deref(), Some(expected))?;
        pi_chat_socket::list_history(&target, instance).await
    }
}

pub(crate) struct PiHistory {
    pub(crate) revision: String,
    pub(crate) current_id: Option<String>,
    pub(crate) nodes: Vec<PiHistoryNode>,
    pub(crate) navigation: Option<PiHistoryProgress>,
}

pub(crate) struct PiHistoryNode {
    pub(crate) id: String,
    pub(crate) parent_id: Option<String>,
    pub(crate) label: String,
}

pub(crate) struct PiHistoryProgress {
    pub(crate) id: String,
    pub(crate) state: PiHistoryState,
}

pub(crate) enum PiHistoryState {
    Pending,
    Succeeded,
    Cancelled,
    Uncertain,
}

pub(crate) async fn navigate_pi_history(
    tmux: &Tmux,
    target: PaneTarget,
    expected: PiInstanceId<'_>,
    navigation: PiHistoryNavigation<'_>,
) -> Result<(), PiChatError> {
    let marker = tmux.pi_chat_marker(&target).await?;
    let instance = active_instance(marker.as_deref(), Some(expected))?;
    pi_chat_socket::navigate_history(&target, instance, navigation).await
}

pub(crate) async fn pi_model_settings(
    tmux: &Tmux,
    target: PaneTarget,
    expected: PiInstanceId<'_>,
    update: Option<PiModelUpdate<'_>>,
) -> Result<ModelSettings, PiChatError> {
    let marker = tmux.pi_chat_marker(&target).await?;
    let instance = active_instance(marker.as_deref(), Some(expected))?;
    pi_chat_socket::model_settings(&target, instance, update).await
}

pub(crate) async fn new_pi_session(
    tmux: &Tmux,
    target: PaneTarget,
    expected: PiInstanceId<'_>,
) -> Result<(), PiChatError> {
    let marker = tmux.pi_chat_marker(&target).await?;
    let instance = active_instance(marker.as_deref(), Some(expected))?;
    pi_chat_socket::new_session(&target, instance).await
}

pub(super) fn active_instance<'a>(
    marker: Option<&'a str>,
    expected: Option<PiInstanceId<'_>>,
) -> Result<PiInstanceId<'a>, PiChatError> {
    let Some(marker) = marker else {
        return Err(if expected.is_some() {
            PiChatError::Conflict
        } else {
            PiChatError::Unsupported
        });
    };
    let (state, id) = marker.split_once(':').ok_or(PiChatError::Uncertain)?;
    let id = PiInstanceId::new(id).ok_or(PiChatError::Uncertain)?;
    if !matches!(state, "active" | "exited") {
        return Err(PiChatError::Uncertain);
    }
    if expected.is_some_and(|expected| expected != id) {
        return Err(PiChatError::Conflict);
    }
    match state {
        "exited" if expected.is_some() => Err(PiChatError::Exited),
        "exited" => Err(PiChatError::Unsupported),
        _ => Ok(id),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn distinguishes_absence_exit_replacement_and_uncertainty() {
        use PiChatError::*;
        let id = "0123456789abcdef0123456789abcdef";
        let active = format!("active:{id}");
        let exited = format!("exited:{id}");
        let instance = PiInstanceId::new(id).unwrap();
        let other = PiInstanceId::new("fedcba9876543210fedcba9876543210");
        assert_eq!(active_instance(None, None).err(), Some(Unsupported));
        assert_eq!(active_instance(None, Some(instance)).err(), Some(Conflict));
        assert_eq!(
            active_instance(Some(&exited), None).err(),
            Some(Unsupported)
        );
        assert_eq!(
            active_instance(Some(&exited), Some(instance)).err(),
            Some(Exited)
        );
        assert_eq!(active_instance(Some(&exited), other).err(), Some(Conflict));
        assert_eq!(active_instance(Some(&active), other).err(), Some(Conflict));
        assert_eq!(
            active_instance(Some(&active), None)
                .ok()
                .map(PiInstanceId::as_str),
            Some(id)
        );
        assert!(active_instance(Some(&active), Some(instance)).is_ok());
        for marker in [
            "",
            "active:0123",
            "active:0123456789ABCDEF0123456789abcdef",
            "unknown:0123456789abcdef0123456789abcdef",
        ] {
            assert_eq!(
                active_instance(Some(marker), Some(instance)).err(),
                Some(Uncertain)
            );
        }
    }

    #[test]
    fn draft_validation_counts_utf8_and_allows_empty_multiline_text() {
        assert!(DraftText::new("").is_some());
        assert!(DraftText::new(" π\n\t ").is_some());
        assert!(DraftText::new(&"😀".repeat(4096)).is_some());
        assert!(DraftText::new(&"😀".repeat(4097)).is_none());
        for forbidden in [
            '\0', '\r', '\u{1b}', '\u{7f}', '\u{85}', '\u{2028}', '\u{2029}',
        ] {
            assert!(DraftText::new(&forbidden.to_string()).is_none());
        }
    }
}
