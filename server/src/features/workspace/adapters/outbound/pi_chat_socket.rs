use std::{
    collections::HashSet,
    fs::{self, Metadata},
    io,
    os::unix::fs::{FileTypeExt, MetadataExt},
    path::{Path, PathBuf},
    time::Duration,
};

use serde::{Deserialize, Serialize, de::DeserializeOwned};
use tokio::{
    io::{AsyncBufRead, AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::UnixStream,
    time::timeout,
};
use unicode_properties::{GeneralCategory, UnicodeGeneralCategory};

use super::{
    PaneTarget,
    pi_chat::{
        DraftText, PiChatError, PiCommandInvocation, PiHistory, PiHistoryNavigation, PiHistoryNode,
        PiHistoryProgress, PiHistoryState, PiInstanceId, PiModelChange, PiModelUpdate,
        StopRevision, is_hex_token, valid_command_name, valid_history_id, valid_model_identifier,
    },
};

pub(crate) const REQUEST_LIMIT: usize = 128 * 1024;
const REPLY_LIMIT: usize = 256 * 1024;
const DEADLINE: Duration = Duration::from_secs(2);

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Request<'a> {
    #[serde(flatten)]
    operation: Operation<'a>,
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    instance_id: &'a str,
}

#[derive(Serialize)]
#[serde(tag = "op", rename_all = "lowercase", rename_all_fields = "camelCase")]
enum Operation<'a> {
    Read {
        include_send: bool,
        #[serde(skip_serializing_if = "std::ops::Not::not")]
        include_details: bool,
        #[serde(skip_serializing_if = "std::ops::Not::not")]
        include_signal_source: bool,
        #[serde(skip_serializing_if = "std::ops::Not::not")]
        include_stop: bool,
        #[serde(skip_serializing_if = "std::ops::Not::not")]
        include_activity: bool,
        #[serde(skip_serializing_if = "std::ops::Not::not")]
        include_subagent_signals: bool,
    },
    Subscribe,
    Edit {
        #[serde(skip_serializing_if = "std::ops::Not::not")]
        include_revision: bool,
        draft_revision: &'a str,
        text: &'a str,
    },
    Send {
        draft_revision: &'a str,
        text: &'a str,
    },
    #[serde(rename = "listCommands")]
    ListCommands,
    #[serde(rename = "runCommand")]
    RunCommand {
        command_revision: &'a str,
        name: &'a str,
        arguments: &'a str,
    },
    #[serde(rename = "listHistory")]
    ListHistory,
    #[serde(rename = "navigateHistory")]
    NavigateHistory {
        revision: &'a str,
        node_id: &'a str,
        summarize: bool,
        operation_id: &'a str,
    },
    #[serde(rename = "readModelSettings")]
    ReadModelSettings,
    #[serde(rename = "setModelSettings")]
    SetModelSettings {
        revision: &'a str,
        change: ModelSettingsChange<'a>,
    },
    #[serde(rename = "newSession")]
    NewSession,
    #[serde(rename = "savedSessionIdentity")]
    SavedSessionIdentity,
    #[serde(rename = "resumeSavedSession")]
    ResumeSavedSession {
        saved_session_id: &'a str,
        session_file: &'a str,
    },
    #[serde(rename = "stopRun")]
    StopRun {
        stop_revision: &'a str,
    },
}

#[derive(Serialize)]
#[serde(tag = "kind", rename_all = "lowercase")]
enum ModelSettingsChange<'a> {
    Model { provider: &'a str, id: &'a str },
    Effort { effort: &'a str },
}

impl<'a> From<PiModelUpdate<'a>> for Operation<'a> {
    fn from(update: PiModelUpdate<'a>) -> Self {
        let change = match update.change {
            PiModelChange::Model { provider, id } => ModelSettingsChange::Model { provider, id },
            PiModelChange::Effort { effort } => ModelSettingsChange::Effort { effort },
        };
        Self::SetModelSettings {
            revision: update.revision,
            change,
        }
    }
}

impl Operation<'_> {
    fn read(
        include_details: bool,
        include_signal_source: bool,
        include_stop: bool,
        include_activity: bool,
    ) -> Self {
        Self::Read {
            include_send: true,
            include_details,
            include_signal_source,
            include_stop,
            include_activity,
            include_subagent_signals: include_activity,
        }
    }
}

#[derive(Deserialize)]
#[serde(tag = "status", rename_all = "lowercase")]
enum ReadReply {
    Ok(ChatSnapshot),
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct ChatSnapshot {
    instance_id: String,
    draft_revision: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    send_epoch: Option<String>,
    #[serde(
        default,
        deserialize_with = "read_stop_revision",
        skip_serializing_if = "Option::is_none"
    )]
    stop_revision: Option<String>,
    #[serde(deserialize_with = "Deserialize::deserialize")]
    draft: Option<String>,
    messages: Vec<ChatMessage>,
    #[serde(deserialize_with = "Deserialize::deserialize")]
    subagents: Option<Vec<String>>,
    activity: Activity,
    queued: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    model: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    tool_runs: Option<Vec<ToolRun>>,
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    work: Option<Work>,
    #[serde(skip_serializing)]
    pub(super) signal_source: Option<String>,
}

fn read_stop_revision<'de, D: serde::Deserializer<'de>>(
    decoder: D,
) -> Result<Option<String>, D::Error> {
    let value = String::deserialize(decoder)?;
    StopRevision::new(&value).ok_or_else(|| serde::de::Error::custom("invalid stop revision"))?;
    Ok(Some(value))
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct ChatMessage {
    id: String,
    role: Role,
    text: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    tool: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    text_complete: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    tool_state: Option<ToolState>,
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    outcome: Option<Outcome>,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
enum Outcome {
    Limit,
    Error,
    Aborted,
    Truncated,
}

fn omittable<'de, D: serde::Deserializer<'de>, T: Deserialize<'de>>(
    decoder: D,
) -> Result<Option<T>, D::Error> {
    T::deserialize(decoder).map(Some)
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Work {
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    tool: Option<WorkTool>,
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    prompt_title: Option<String>,
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    subagents: Option<Vec<WorkSubagent>>,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct WorkTool {
    name: String,
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    target: Option<String>,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct WorkSubagent {
    id: String,
    #[serde(rename = "type")]
    kind: String,
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    task: Option<String>,
    state: SubagentState,
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    tool_uses: Option<u32>,
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    stop_reason: Option<SubagentStopReason>,
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    turns_used: Option<u32>,
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    turn_limit: Option<u32>,
    #[serde(
        default,
        deserialize_with = "omittable",
        skip_serializing_if = "Option::is_none"
    )]
    waiting_for_answer: Option<bool>,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
enum SubagentStopReason {
    TurnLimit,
    Cancelled,
    Failed,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
enum SubagentState {
    Queued,
    Running,
    Completed,
    Stopped,
    Failed,
}

impl Work {
    fn is_valid(&self) -> bool {
        self.tool.as_ref().is_none_or(WorkTool::is_valid)
            && self
                .prompt_title
                .as_deref()
                .is_none_or(|title| valid_label(title, 128))
            && self.subagents.as_deref().is_none_or(|rows| {
                let mut ids = HashSet::new();
                let mut seen_terminal = false;
                rows.len() <= 12
                    && rows.iter().all(|row| {
                        let active =
                            matches!(row.state, SubagentState::Queued | SubagentState::Running);
                        if active && seen_terminal {
                            return false;
                        }
                        seen_terminal |= !active;
                        ids.insert(row.id.as_str())
                            && valid_label(&row.id, 128)
                            && valid_label(&row.kind, 128)
                            && row
                                .task
                                .as_deref()
                                .is_none_or(|task| valid_label(task, 160))
                            && row.tool_uses.is_none_or(|uses| uses <= 1_000_000)
                            && row.signals_are_valid()
                    })
            })
    }
}

impl WorkSubagent {
    fn signals_are_valid(&self) -> bool {
        matches!(
            (&self.state, &self.stop_reason),
            (_, None)
                | (
                    SubagentState::Stopped,
                    Some(SubagentStopReason::TurnLimit | SubagentStopReason::Cancelled)
                )
                | (SubagentState::Failed, Some(SubagentStopReason::Failed))
        ) && self
            .turns_used
            .is_none_or(|turns| !matches!(self.state, SubagentState::Queued) && turns <= 1_000_000)
            && self.turn_limit.is_none_or(|limit| {
                (1..=1_000_000).contains(&limit)
                    && self.turns_used.is_some_and(|turns| turns <= limit)
            })
            && (!self.waiting_for_answer.unwrap_or(false)
                || matches!(self.state, SubagentState::Completed))
    }
}

impl WorkTool {
    fn is_valid(&self) -> bool {
        valid_label(&self.name, 128)
            && self.target.as_deref().is_none_or(|target| {
                matches!(self.name.as_str(), "read" | "write" | "edit")
                    && !matches!(target, "" | "." | "..")
                    && target.len() <= 128
                    && target.trim() == target
                    && target.bytes().all(|byte| {
                        byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b' ' | b'-')
                    })
            })
    }
}

fn valid_label(value: &str, max_len: usize) -> bool {
    value.encode_utf16().count() <= max_len
        && !value.chars().any(|ch| {
            matches!(
                ch.general_category(),
                GeneralCategory::Control
                    | GeneralCategory::Format
                    | GeneralCategory::Surrogate
                    | GeneralCategory::LineSeparator
                    | GeneralCategory::ParagraphSeparator
            )
        })
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct ToolRun {
    id: String,
    tool: String,
    state: ToolState,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
enum ToolState {
    Running,
    Finished,
    Failed,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
enum Role {
    User,
    Assistant,
    Tool,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
enum Activity {
    Idle,
    Working,
    Compacting,
    RespondOnPc,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct DraftFrame {
    instance_id: String,
    draft_revision: String,
    pub(crate) editable: bool,
    pub(crate) sendable: bool,
    #[serde(
        default,
        deserialize_with = "draft_delta",
        skip_serializing_if = "Option::is_none"
    )]
    draft: Option<Option<String>>,
}

fn draft_delta<'de, D: serde::Deserializer<'de>>(
    decoder: D,
) -> Result<Option<Option<String>>, D::Error> {
    Option::<String>::deserialize(decoder).map(Some)
}

#[derive(Deserialize)]
#[serde(untagged)]
enum SubscriptionReply {
    Frame(DraftFrame),
    Rejected(SubscriptionRejection),
}

#[derive(Deserialize)]
#[serde(tag = "status", rename_all = "lowercase", deny_unknown_fields)]
enum SubscriptionRejection {
    Unavailable {}, // Older extensions reject the unknown operation.
    Conflict {},
}

pub(crate) struct DraftStream {
    stream: BufReader<UnixStream>,
    instance: String,
    has_draft: bool,
}

impl DraftStream {
    pub(crate) async fn next(&mut self, initial: bool) -> Result<DraftFrame, PiChatError> {
        let reply = timeout(DEADLINE, read_frame(&mut self.stream))
            .await
            .map_err(|_| PiChatError::Uncertain)??;
        let frame = match reply {
            SubscriptionReply::Frame(frame) => frame,
            SubscriptionReply::Rejected(SubscriptionRejection::Unavailable {}) if initial => {
                return Err(PiChatError::Unsupported);
            }
            SubscriptionReply::Rejected(SubscriptionRejection::Conflict {}) if initial => {
                return Err(PiChatError::Conflict);
            }
            _ => return Err(PiChatError::Uncertain),
        };
        if frame.instance_id != self.instance
            || PiInstanceId::new(&frame.draft_revision).is_none()
            || (initial && frame.draft.is_none())
            || frame
                .draft
                .as_ref()
                .and_then(Option::as_deref)
                .is_some_and(|text| DraftText::new(text).is_none())
        {
            return Err(PiChatError::Uncertain);
        }
        if let Some(draft) = &frame.draft {
            self.has_draft = draft.is_some();
        }
        if (frame.editable && !self.has_draft) || (frame.sendable && !frame.editable) {
            return Err(PiChatError::Uncertain);
        }
        Ok(frame)
    }
}

pub(super) async fn subscribe(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
) -> Result<DraftStream, PiChatError> {
    let request = request(target, instance, Operation::Subscribe);
    let (directory, uid) = socket_directory();
    let stream = timeout(DEADLINE, connect_and_request(&directory, uid, &request))
        .await
        .map_err(|_| PiChatError::Uncertain)??;
    Ok(DraftStream {
        stream,
        instance: instance.as_str().into(),
        has_draft: false,
    })
}

#[derive(Deserialize)]
#[serde(tag = "status", rename_all = "lowercase", deny_unknown_fields)]
enum HandoffReply {
    Ok {},
    Conflict {},
    Blocked {},
    Unavailable {},
}

impl HandoffReply {
    fn into_result(self) -> Result<(), PiChatError> {
        match self {
            Self::Ok {} => Ok(()),
            Self::Conflict {} | Self::Blocked {} => Err(PiChatError::Conflict),
            // Older extensions reject unknown operations before dispatch. A lost
            // or invalid reply is uncertain, not evidence that dispatch failed.
            Self::Unavailable {} => Err(PiChatError::Unsupported),
        }
    }
}

#[derive(Deserialize)]
#[serde(tag = "status", rename_all = "lowercase", deny_unknown_fields)]
enum CommandListReply {
    Ok(CommandList),
    Conflict {},
    Blocked {},
    Unavailable {},
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct CommandList {
    command_revision: String,
    commands: Vec<CommandMetadata>,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct CommandMetadata {
    name: String,
    kind: CommandKind,
    description: String,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
enum CommandKind {
    Prompt,
    Skill,
}

impl CommandMetadata {
    fn is_valid(&self) -> bool {
        valid_command_name(&self.name)
            && self.description.len() <= 512
            && !self
                .description
                .chars()
                .any(|ch| ch.is_control() || matches!(ch, '\u{2028}' | '\u{2029}'))
    }
}

impl CommandListReply {
    fn into_result(self) -> Result<CommandList, PiChatError> {
        match self {
            Self::Ok(list)
                if is_hex_token(&list.command_revision)
                    && list.commands.len() <= 128
                    && list.commands.iter().all(CommandMetadata::is_valid) =>
            {
                Ok(list)
            }
            Self::Ok(_) => Err(PiChatError::Uncertain),
            Self::Conflict {} | Self::Blocked {} => Err(PiChatError::Conflict),
            Self::Unavailable {} => Err(PiChatError::Unsupported),
        }
    }
}

#[derive(Deserialize)]
#[serde(tag = "status", rename_all = "lowercase", deny_unknown_fields)]
enum HistoryReply {
    Ok(HistorySnapshot),
    Conflict {},
    Blocked {},
    Unavailable {},
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct HistorySnapshot {
    revision: String,
    #[serde(deserialize_with = "Deserialize::deserialize")]
    current_id: Option<String>,
    nodes: Vec<HistoryNode>,
    #[serde(default, deserialize_with = "omittable")]
    navigation: Option<HistoryNavigation>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct HistoryNode {
    id: String,
    #[serde(deserialize_with = "Deserialize::deserialize")]
    parent_id: Option<String>,
    label: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct HistoryNavigation {
    id: String,
    state: NavigationState,
}

#[derive(Deserialize)]
#[serde(rename_all = "lowercase")]
enum NavigationState {
    Pending,
    Succeeded,
    Cancelled,
    Uncertain,
}

impl HistorySnapshot {
    fn into_history(self) -> PiHistory {
        PiHistory {
            revision: self.revision,
            current_id: self.current_id,
            nodes: self
                .nodes
                .into_iter()
                .map(|node| PiHistoryNode {
                    id: node.id,
                    parent_id: node.parent_id,
                    label: node.label,
                })
                .collect(),
            navigation: self.navigation.map(|navigation| PiHistoryProgress {
                id: navigation.id,
                state: match navigation.state {
                    NavigationState::Pending => PiHistoryState::Pending,
                    NavigationState::Succeeded => PiHistoryState::Succeeded,
                    NavigationState::Cancelled => PiHistoryState::Cancelled,
                    NavigationState::Uncertain => PiHistoryState::Uncertain,
                },
            }),
        }
    }

    fn is_valid(&self) -> bool {
        if !is_hex_token(&self.revision)
            || self.nodes.len() > 512
            || self
                .navigation
                .as_ref()
                .is_some_and(|nav| !is_hex_token(&nav.id))
        {
            return false;
        }
        let mut seen = HashSet::with_capacity(self.nodes.len());
        for node in &self.nodes {
            if !valid_history_id(&node.id)
                || node
                    .parent_id
                    .as_deref()
                    .is_some_and(|id| !seen.contains(id))
                || !seen.insert(node.id.as_str())
                || !(1..=256).contains(&node.label.len())
                || node.label.chars().any(|ch| {
                    matches!(
                        ch.general_category(),
                        GeneralCategory::Control
                            | GeneralCategory::Format
                            | GeneralCategory::LineSeparator
                            | GeneralCategory::ParagraphSeparator
                    )
                })
            {
                return false;
            }
        }
        self.current_id
            .as_deref()
            .is_none_or(|id| seen.contains(id))
    }
}

#[derive(Deserialize)]
#[serde(tag = "status", rename_all = "lowercase", deny_unknown_fields)]
enum ModelSettingsReply {
    Ok(ModelSettings),
    Conflict {},
    Blocked {},
    Unavailable {},
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct ModelSettings {
    revision: String,
    models: Vec<ModelMetadata>,
    #[serde(deserialize_with = "Deserialize::deserialize")]
    model: Option<ModelMetadata>,
    effort: String,
    efforts: Vec<String>,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct ModelMetadata {
    provider: String,
    id: String,
    name: String,
}

impl ModelMetadata {
    fn is_valid(&self) -> bool {
        valid_model_identifier(&self.provider)
            && valid_model_identifier(&self.id)
            && self.name.len() <= 512
    }
}

impl ModelSettingsReply {
    fn into_result(self) -> Result<ModelSettings, PiChatError> {
        match self {
            Self::Ok(settings)
                if is_hex_token(&settings.revision)
                    && settings.models.iter().all(ModelMetadata::is_valid)
                    && valid_model_identifier(&settings.effort)
                    && settings
                        .efforts
                        .iter()
                        .all(|effort| valid_model_identifier(effort))
                    && settings
                        .model
                        .as_ref()
                        .map_or_else(|| settings.efforts.is_empty(), ModelMetadata::is_valid) =>
            {
                Ok(settings)
            }
            Self::Ok(_) => Err(PiChatError::Uncertain),
            Self::Conflict {} | Self::Blocked {} => Err(PiChatError::Conflict),
            // Older extensions reject unknown operations before dispatch.
            Self::Unavailable {} => Err(PiChatError::Unsupported),
        }
    }
}

pub(super) async fn read(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
    include_details: bool,
    include_signal_source: bool,
    include_stop: bool,
    include_activity: bool,
) -> Result<ChatSnapshot, PiChatError> {
    let reply: ReadReply = exchange(
        target,
        instance,
        Operation::read(
            include_details,
            include_signal_source,
            include_stop,
            include_activity,
        ),
    )
    .await?;
    reply.into_snapshot(instance, include_details, include_stop, include_activity)
}

impl ReadReply {
    fn into_snapshot(
        self,
        instance: PiInstanceId<'_>,
        include_details: bool,
        include_stop: bool,
        include_activity: bool,
    ) -> Result<ChatSnapshot, PiChatError> {
        let Self::Ok(mut snapshot) = self;
        if !include_details {
            snapshot.model = None;
            snapshot.tool_runs = None;
            for message in &mut snapshot.messages {
                message.tool_state = None;
            }
        }
        if !include_stop {
            snapshot.stop_revision = None;
        }
        if include_activity {
            if snapshot.work.as_ref().is_some_and(|work| !work.is_valid())
                || snapshot.messages.iter().any(|message| {
                    message.outcome.is_some() && !matches!(message.role, Role::Assistant)
                })
            {
                return Err(PiChatError::Uncertain);
            }
        } else {
            snapshot.work = None;
            snapshot.messages.retain_mut(|message| {
                !(message.outcome.take().is_some()
                    && matches!(message.role, Role::Assistant)
                    && message.text.is_empty())
            });
        }
        if snapshot.instance_id != instance.as_str()
            || snapshot
                .send_epoch
                .as_deref()
                .is_some_and(|epoch| PiInstanceId::new(epoch).is_none())
            || snapshot
                .draft
                .as_deref()
                .is_some_and(|draft| DraftText::new(draft).is_none())
        {
            return Err(PiChatError::Uncertain);
        }
        Ok(snapshot)
    }
}

#[derive(Deserialize)]
#[serde(tag = "status", rename_all = "lowercase", deny_unknown_fields)]
enum EditReply {
    Ok {
        #[serde(rename = "draftRevision")]
        draft_revision: Option<String>,
    },
    Conflict {},
    Blocked {},
    Unavailable {},
}

pub(super) async fn edit(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
    draft_revision: &str,
    text: DraftText<'_>,
    include_revision: bool,
) -> Result<Option<String>, PiChatError> {
    match exchange(
        target,
        instance,
        Operation::Edit {
            include_revision,
            draft_revision,
            text: text.as_str(),
        },
    )
    .await?
    {
        EditReply::Ok { draft_revision } => {
            if include_revision
                && draft_revision
                    .as_deref()
                    .and_then(PiInstanceId::new)
                    .is_none()
            {
                return Err(PiChatError::Uncertain);
            }
            Ok(draft_revision)
        }
        EditReply::Conflict {} | EditReply::Blocked {} | EditReply::Unavailable {} => {
            Err(PiChatError::Conflict)
        }
    }
}

pub(super) async fn send(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
    draft_revision: &str,
    text: DraftText<'_>,
) -> Result<(), PiChatError> {
    exchange::<HandoffReply>(
        target,
        instance,
        Operation::Send {
            draft_revision,
            text: text.as_str(),
        },
    )
    .await?
    .into_result()
}

pub(super) async fn list_commands(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
) -> Result<CommandList, PiChatError> {
    exchange::<CommandListReply>(target, instance, Operation::ListCommands)
        .await?
        .into_result()
}

pub(super) async fn run_command(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
    invocation: PiCommandInvocation<'_>,
) -> Result<(), PiChatError> {
    exchange::<HandoffReply>(
        target,
        instance,
        Operation::RunCommand {
            command_revision: invocation.revision,
            name: invocation.name,
            arguments: invocation.arguments.as_str(),
        },
    )
    .await?
    .into_result()
}

pub(super) async fn list_history(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
) -> Result<PiHistory, PiChatError> {
    match exchange(target, instance, Operation::ListHistory).await? {
        HistoryReply::Ok(snapshot) if snapshot.is_valid() => Ok(snapshot.into_history()),
        HistoryReply::Ok(_) => Err(PiChatError::Uncertain),
        HistoryReply::Conflict {} | HistoryReply::Blocked {} => Err(PiChatError::Conflict),
        HistoryReply::Unavailable {} => Err(PiChatError::Unsupported),
    }
}

pub(super) async fn navigate_history(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
    navigation: PiHistoryNavigation<'_>,
) -> Result<(), PiChatError> {
    exchange::<HandoffReply>(
        target,
        instance,
        Operation::NavigateHistory {
            revision: navigation.revision,
            node_id: navigation.node_id,
            summarize: navigation.summarize,
            operation_id: navigation.operation_id,
        },
    )
    .await?
    .into_result()
}

pub(super) async fn model_settings(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
    update: Option<PiModelUpdate<'_>>,
) -> Result<ModelSettings, PiChatError> {
    let operation = update.map_or(Operation::ReadModelSettings, Operation::from);
    // Do not retry: Pi may have applied the change before losing the reply.
    exchange::<ModelSettingsReply>(target, instance, operation)
        .await?
        .into_result()
}

pub(super) async fn new_session(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
) -> Result<(), PiChatError> {
    exchange::<HandoffReply>(target, instance, Operation::NewSession)
        .await?
        .into_result()
}

#[derive(Deserialize)]
#[serde(
    tag = "status",
    rename_all = "lowercase",
    rename_all_fields = "camelCase",
    deny_unknown_fields
)]
enum SavedIdentityReply {
    Ok {
        saved_session_id: String,
        session_file: Option<PathBuf>,
        cwd: PathBuf,
    },
    Conflict {},
    Blocked {},
    Unavailable {},
}

pub(super) struct SavedIdentity {
    pub id: String,
    pub file: Option<PathBuf>,
    pub cwd: PathBuf,
}

pub(super) async fn saved_session_identity(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
) -> Result<SavedIdentity, PiChatError> {
    match exchange(target, instance, Operation::SavedSessionIdentity).await? {
        SavedIdentityReply::Ok {
            saved_session_id,
            session_file,
            cwd,
        } => Ok(SavedIdentity {
            id: saved_session_id,
            file: session_file,
            cwd,
        }),
        SavedIdentityReply::Conflict {} | SavedIdentityReply::Blocked {} => {
            Err(PiChatError::Conflict)
        }
        SavedIdentityReply::Unavailable {} => Err(PiChatError::Unsupported),
    }
}

pub(super) async fn resume_saved_session(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
    saved_session_id: &str,
    session_file: &str,
) -> Result<(), PiChatError> {
    exchange::<HandoffReply>(
        target,
        instance,
        Operation::ResumeSavedSession {
            saved_session_id,
            session_file,
        },
    )
    .await?
    .into_result()
}

pub(super) async fn stop_run(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
    stop_revision: StopRevision<'_>,
) -> Result<(), PiChatError> {
    exchange::<HandoffReply>(
        target,
        instance,
        Operation::StopRun {
            stop_revision: stop_revision.as_str(),
        },
    )
    .await?
    .into_result()
}

async fn exchange<T: DeserializeOwned>(
    target: &PaneTarget,
    instance: PiInstanceId<'_>,
    operation: Operation<'_>,
) -> Result<T, PiChatError> {
    let request = request(target, instance, operation);
    let (directory, uid) = socket_directory();
    timeout(DEADLINE, exchange_at(&directory, uid, &request))
        .await
        .map_err(|_| PiChatError::Uncertain)?
}

fn request<'a>(
    target: &PaneTarget,
    instance: PiInstanceId<'a>,
    operation: Operation<'a>,
) -> Request<'a> {
    Request {
        operation,
        session_id: format!("${}", target.session.session_id),
        generation: format!(
            "{}-{}",
            target.session.server_pid, target.session.server_start
        ),
        window_id: format!("@{}", target.window_id),
        pane_id: format!("%{}", target.pane_id),
        instance_id: instance.as_str(),
    }
}

fn socket_directory() -> (PathBuf, u32) {
    // SAFETY: geteuid has no arguments or memory preconditions.
    let uid = unsafe { libc::geteuid() };
    (PathBuf::from(format!("/tmp/glowkin-chat-{uid}")), uid)
}

async fn exchange_at<T: DeserializeOwned>(
    directory: &Path,
    uid: u32,
    request: &Request<'_>,
) -> Result<T, PiChatError> {
    read_frame(&mut connect_and_request(directory, uid, request).await?).await
}

async fn connect_and_request(
    directory: &Path,
    uid: u32,
    request: &Request<'_>,
) -> Result<BufReader<UnixStream>, PiChatError> {
    let mut bytes = serde_json::to_vec(request).map_err(|_| PiChatError::Uncertain)?;
    bytes.push(b'\n');
    if bytes.len() > REQUEST_LIMIT {
        return Err(PiChatError::Uncertain);
    }
    let mut stream = connect(directory, uid, request.instance_id)
        .await
        .map_err(|_| PiChatError::Uncertain)?;
    stream
        .write_all(&bytes)
        .await
        .map_err(|_| PiChatError::Uncertain)?;
    Ok(BufReader::new(stream))
}

async fn read_frame<T: DeserializeOwned>(
    stream: &mut (impl AsyncBufRead + Unpin),
) -> Result<T, PiChatError> {
    let mut bytes = Vec::new();
    stream
        .take((REPLY_LIMIT + 1) as u64)
        .read_until(b'\n', &mut bytes)
        .await
        .map_err(|_| PiChatError::Uncertain)?;
    if bytes.len() > REPLY_LIMIT
        || bytes.pop() != Some(b'\n')
        || bytes.iter().find(|b| !b.is_ascii_whitespace()) != Some(&b'{')
    {
        return Err(PiChatError::Uncertain);
    }
    serde_json::from_slice(&bytes).map_err(|_| PiChatError::Uncertain)
}

async fn connect(directory: &Path, uid: u32, id: &str) -> io::Result<UnixStream> {
    let socket = directory.join(format!("{id}.sock"));
    let check_paths = || -> io::Result<_> {
        let dir = fs::symlink_metadata(directory)?;
        if !dir.is_dir() || dir.uid() != uid || dir.mode() & 0o7777 != 0o700 {
            return Err(io::ErrorKind::PermissionDenied.into());
        }
        let sock = fs::symlink_metadata(&socket)?;
        if !sock.file_type().is_socket() || sock.uid() != uid || sock.mode() & 0o7777 != 0o600 {
            return Err(io::ErrorKind::PermissionDenied.into());
        }
        Ok((file_id(&dir), file_id(&sock)))
    };
    let before = check_paths()?;
    let stream = UnixStream::connect(&socket).await?;
    if stream.peer_cred()?.uid() != uid || check_paths()? != before {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    Ok(stream)
}

fn file_id(metadata: &Metadata) -> (u64, u64) {
    (metadata.dev(), metadata.ino())
}

#[cfg(test)]
mod tests {
    use std::os::unix::fs::{DirBuilderExt, PermissionsExt, symlink};

    use serde_json::{Value, json};
    use tokio::net::UnixListener;
    use uuid::Uuid;

    use super::*;

    const ID: &str = "0123456789abcdef0123456789abcdef";

    struct Fixture {
        root: PathBuf,
        uid: u32,
    }

    impl Fixture {
        fn new() -> Self {
            // /tmp and a short unique directory keep paths below sockaddr_un's limit.
            let root = PathBuf::from(format!("/tmp/glowkin-test-{}", Uuid::new_v4().simple()));
            fs::DirBuilder::new().mode(0o700).create(&root).unwrap();
            let uid = fs::symlink_metadata(&root).unwrap().uid();
            Self { root, uid }
        }

        fn socket(&self) -> PathBuf {
            self.root.join(format!("{ID}.sock"))
        }

        fn bind(&self) -> UnixListener {
            let socket = self.socket();
            let listener = UnixListener::bind(&socket).unwrap();
            set_mode(&socket, 0o600);
            listener
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            fs::remove_dir_all(&self.root).unwrap();
        }
    }

    fn set_mode(path: &Path, mode: u32) {
        fs::set_permissions(path, fs::Permissions::from_mode(mode)).unwrap();
    }

    fn request(operation: Operation<'_>) -> Request<'_> {
        Request {
            operation,
            session_id: "$1".into(),
            generation: "2-3".into(),
            window_id: "@4".into(),
            pane_id: "%5".into(),
            instance_id: ID,
        }
    }

    async fn fake_pi(listener: UnixListener, reply: &[u8]) -> Value {
        let (stream, _) = listener.accept().await.unwrap();
        let mut stream = BufReader::new(stream);
        let mut request = Vec::new();
        stream.read_until(b'\n', &mut request).await.unwrap();
        let _ = stream.get_mut().write_all(reply).await;
        serde_json::from_slice(&request).unwrap()
    }

    #[test]
    fn encodes_command_operations_without_draft_fields() {
        let identity = json!({
            "sessionId": "$1", "generation": "2-3", "windowId": "@4", "paneId": "%5",
            "instanceId": ID,
        });
        let mut list = identity.clone();
        list["op"] = json!("listCommands");
        assert_eq!(
            serde_json::to_value(request(Operation::ListCommands)).unwrap(),
            list
        );

        let mut run = identity;
        run["op"] = json!("runCommand");
        run["commandRevision"] = json!(ID);
        run["name"] = json!("skill:Review");
        run["arguments"] = json!(" π\n\t ");
        let operation = Operation::RunCommand {
            command_revision: ID,
            name: "skill:Review",
            arguments: " π\n\t ",
        };
        assert_eq!(serde_json::to_value(request(operation)).unwrap(), run);
    }

    async fn command_list_reply(value: Value) -> Result<CommandList, PiChatError> {
        let wire = format!("{value}\n");
        read_frame::<CommandListReply>(&mut wire.as_bytes())
            .await?
            .into_result()
    }

    #[tokio::test]
    async fn forwards_only_catalog_metadata_and_accepts_empty_lists() {
        for commands in [
            json!([]),
            json!([
                {"name":"Review","kind":"prompt","description":""},
                {"name":"skill:test-v1","kind":"skill","description":"π".repeat(256)},
            ]),
        ] {
            let expected = json!({"commandRevision": ID, "commands": commands});
            let mut reply = expected.clone();
            reply["status"] = json!("ok");
            let actual = command_list_reply(reply).await.unwrap();
            assert_eq!(serde_json::to_value(actual).unwrap(), expected);
        }
    }

    #[tokio::test]
    async fn rejects_invalid_catalogs_as_unavailable() {
        let metadata = json!({"name":"review","kind":"prompt","description":""});
        let list = |commands| json!({"status":"ok","commandRevision":ID,"commands":commands});
        for reply in [
            json!({"status":"ok","commands":[]}),
            json!({"status":"ok","commandRevision":ID.to_uppercase(),"commands":[]}),
            list(json!(vec![metadata.clone(); 129])),
            list(json!([{"name":"/review","kind":"prompt","description":""}])),
            list(json!([{"name":"review","kind":"extension","description":""}])),
            list(json!([{"name":"review","kind":"prompt"}])),
            list(json!([{"name":"review","kind":"prompt","description":"","path":"/tmp/foo"}])),
            list(json!([{"name":"review","kind":"prompt","description":"π".repeat(257)}])),
            list(json!([{"name":"review","kind":"prompt","description":"first\nsecond"}])),
            list(json!([{"name":"review","kind":"prompt","description":"first\u{2028}second"}])),
        ] {
            assert_eq!(
                command_list_reply(reply).await.err(),
                Some(PiChatError::Uncertain)
            );
        }
    }

    #[tokio::test]
    async fn maps_command_rejections_and_treats_lost_handoff_ack_as_uncertain() {
        for (status, error) in [
            ("conflict", PiChatError::Conflict),
            ("blocked", PiChatError::Conflict),
            ("unavailable", PiChatError::Unsupported),
        ] {
            let reply = json!({"status": status});
            let run = serde_json::from_value::<HandoffReply>(reply.clone()).unwrap();
            assert_eq!(run.into_result().err().as_ref(), Some(&error));
            assert_eq!(command_list_reply(reply).await.err(), Some(error));
        }
        let run = read_frame::<HandoffReply>(&mut b"{\"status\":\"ok\"}\n".as_slice()).await;
        assert_eq!(run.unwrap().into_result(), Ok(()));
        for mut wire in [
            b"".as_slice(),
            b"{\"status\":\"ok\"}",
            b"{\"status\":\"unknown\"}\n",
        ] {
            assert_eq!(
                read_frame::<HandoffReply>(&mut wire).await.err(),
                Some(PiChatError::Uncertain)
            );
        }
    }

    #[tokio::test]
    async fn exchanges_model_settings_with_exact_identity_and_returns_confirmed_values() {
        let identity = json!({
            "sessionId":"$1", "generation":"2-3", "windowId":"@4", "paneId":"%5", "instanceId":ID,
        });
        let updates = [
            (None, Value::Null),
            (
                Some(PiModelChange::Model {
                    provider: "p",
                    id: "m",
                }),
                json!({"kind":"model", "provider":"p", "id":"m"}),
            ),
            (
                Some(PiModelChange::Effort { effort: "high" }),
                json!({"kind":"effort", "effort":"high"}),
            ),
        ];
        let settings = json!({
            "revision":"abcdef0123456789abcdef0123456789",
            "models":[
                {"provider":"p", "id":"z", "name":"Z"},
                {"provider":"p", "id":"a", "name":"A"},
            ],
            "model":{"provider":"p", "id":"m", "name":"Current"},
            "effort":"high", "efforts":["off", "high"],
        });
        let mut reply = settings.clone();
        reply["status"] = json!("ok");
        let wire = format!("{reply}\n");
        for (change, expected) in updates {
            let operation = change.map_or(Operation::ReadModelSettings, |change| {
                Operation::from(PiModelUpdate::new(ID, change).unwrap())
            });
            let request = request(operation);
            let fixture = Fixture::new();
            let (response, seen) = timeout(DEADLINE, async {
                tokio::join!(
                    exchange_at::<ModelSettingsReply>(&fixture.root, fixture.uid, &request),
                    fake_pi(fixture.bind(), wire.as_bytes())
                )
            })
            .await
            .unwrap();
            let mut expected_request = identity.clone();
            if expected.is_null() {
                expected_request["op"] = json!("readModelSettings");
            } else {
                expected_request["op"] = json!("setModelSettings");
                expected_request["revision"] = json!(ID);
                expected_request["change"] = expected;
            }
            assert_eq!(seen, expected_request);
            let actual = response.unwrap().into_result().unwrap();
            assert_eq!(serde_json::to_value(actual).unwrap(), settings);
        }
    }

    #[tokio::test]
    async fn model_settings_distinguish_rejection_from_uncertainty() {
        let mut reply = json!({
            "status":"ok", "revision":ID, "models":[], "model":null,
            "effort":"off", "efforts":[],
        });
        let decode = |value: Value| async move {
            read_frame::<ModelSettingsReply>(&mut format!("{value}\n").as_bytes())
                .await?
                .into_result()
        };
        assert!(decode(reply.clone()).await.is_ok());
        for (key, value) in [
            ("revision", json!(ID.to_uppercase())),
            ("effort", json!("π".repeat(129))),
            ("effort", json!("")),
            ("efforts", json!(["off"])),
            (
                "model",
                json!({"provider":"p", "id":"m", "name":"π".repeat(257)}),
            ),
            ("models", json!([{"provider":"p", "id":"", "name":"M"}])),
            (
                "models",
                json!([{"provider":"p", "id":"m", "name":"M", "secret":"x"}]),
            ),
        ] {
            let mut invalid = reply.clone();
            invalid[key] = value;
            assert_eq!(decode(invalid).await.err(), Some(PiChatError::Uncertain));
        }
        reply["model"] = json!({"provider":"p", "id":"m", "name":"M"});
        reply["efforts"] = json!(["π".repeat(129)]);
        assert_eq!(
            decode(reply.clone()).await.err(),
            Some(PiChatError::Uncertain)
        );
        reply["efforts"] = json!(["π".repeat(128)]);
        assert!(decode(reply.clone()).await.is_ok());
        reply.as_object_mut().unwrap().remove("model");
        assert_eq!(decode(reply).await.err(), Some(PiChatError::Uncertain));
        for (status, error) in [
            ("unavailable", PiChatError::Unsupported),
            ("conflict", PiChatError::Conflict),
            ("blocked", PiChatError::Conflict),
            ("unknown", PiChatError::Uncertain),
        ] {
            assert_eq!(decode(json!({"status":status})).await.err(), Some(error));
        }
        let oversized = format!(
            "{{\"status\":\"unavailable\"}}{}\n",
            " ".repeat(REPLY_LIMIT)
        );
        for mut wire in [b"".as_slice(), oversized.as_bytes()] {
            assert_eq!(
                read_frame::<ModelSettingsReply>(&mut wire).await.err(),
                Some(PiChatError::Uncertain)
            );
        }
    }

    #[tokio::test]
    async fn exchanges_new_session_with_exact_identity_and_maps_handoff_replies() {
        let target = PaneTarget {
            session: crate::features::workspace::Target {
                session_id: 1,
                server_pid: 2,
                server_start: 3,
            },
            window_id: 4,
            pane_id: 5,
        };
        let request = super::request(
            &target,
            PiInstanceId::new(ID).unwrap(),
            Operation::NewSession,
        );
        let expected = json!({
            "op":"newSession", "sessionId":"$1", "generation":"2-3",
            "windowId":"@4", "paneId":"%5", "instanceId":ID,
        });
        for (reply, result) in [
            (b"{\"status\":\"ok\"}\n".as_slice(), Ok(())),
            (b"{\"status\":\"conflict\"}\n", Err(PiChatError::Conflict)),
            (b"{\"status\":\"blocked\"}\n", Err(PiChatError::Conflict)),
            (
                b"{\"status\":\"unavailable\"}\n",
                Err(PiChatError::Unsupported),
            ),
            (b"", Err(PiChatError::Uncertain)),
            (b"{\"status\":\"ok\"}", Err(PiChatError::Uncertain)),
            (
                b"{\"status\":\"ok\",\"extra\":true}\n",
                Err(PiChatError::Uncertain),
            ),
        ] {
            let fixture = Fixture::new();
            let (response, seen) = timeout(DEADLINE, async {
                tokio::join!(
                    exchange_at::<HandoffReply>(&fixture.root, fixture.uid, &request),
                    fake_pi(fixture.bind(), reply)
                )
            })
            .await
            .unwrap();
            assert_eq!(seen, expected);
            assert_eq!(response.and_then(HandoffReply::into_result), result);
        }

        let fixture = Fixture::new();
        assert_eq!(
            exchange_at::<HandoffReply>(&fixture.root, fixture.uid, &request)
                .await
                .err(),
            Some(PiChatError::Uncertain)
        );
    }

    #[tokio::test]
    async fn stop_run_socket_contract_uses_only_target_and_token() {
        let stop_revision = "fedcba9876543210fedcba9876543210";
        let request = request(Operation::StopRun { stop_revision });
        let expected = json!({
            "op":"stopRun", "sessionId":"$1", "generation":"2-3", "windowId":"@4", "paneId":"%5",
            "instanceId":ID, "stopRevision":stop_revision,
        });
        for (wire, outcome) in [
            ("{\"status\":\"ok\"}\n", Ok(())),
            (
                "{\"status\":\"unavailable\"}\n",
                Err(PiChatError::Unsupported),
            ),
            ("{\"status\":\"conflict\"}\n", Err(PiChatError::Conflict)),
            ("{\"status\":\"blocked\"}\n", Err(PiChatError::Conflict)),
            (
                "{\"status\":\"ok\",\"extra\":true}\n",
                Err(PiChatError::Uncertain),
            ),
            ("", Err(PiChatError::Uncertain)),
        ] {
            let fixture = Fixture::new();
            let (response, seen) = timeout(DEADLINE, async {
                tokio::join!(
                    exchange_at::<HandoffReply>(&fixture.root, fixture.uid, &request),
                    fake_pi(fixture.bind(), wire.as_bytes())
                )
            })
            .await
            .unwrap();
            assert_eq!(seen, expected);
            assert_eq!(response.and_then(HandoffReply::into_result), outcome);
        }
    }

    #[tokio::test]
    async fn exchanges_one_edit_with_exact_identity_and_literal_draft() {
        let fixture = Fixture::new();
        let request = request(Operation::Edit {
            include_revision: false,
            draft_revision: "13",
            text: "π\n\t",
        });
        let (result, seen) = timeout(DEADLINE, async {
            tokio::join!(
                exchange_at::<HandoffReply>(&fixture.root, fixture.uid, &request),
                fake_pi(fixture.bind(), b"{\"status\":\"ok\"}\n")
            )
        })
        .await
        .unwrap();
        assert!(matches!(result, Ok(HandoffReply::Ok {})));
        assert_eq!(
            seen,
            json!({
                "op":"edit", "sessionId":"$1", "generation":"2-3", "windowId":"@4", "paneId":"%5",
                "instanceId":ID,"draftRevision":"13","text":"π\n\t",
            })
        );
    }

    #[tokio::test]
    async fn accepts_one_bounded_chat_snapshot_line() {
        let fixture = Fixture::new();
        let response = json!({
            "status":"ok","instanceId":ID,"draftRevision":"13","draft":null,
            "messages":[{"id":"1","role":"tool","text":"output","tool":"read"}],
            "subagents":null,"activity":"respond_on_pc","queued":false,
        });
        let wire = format!("{response}\n");
        let request = request(Operation::read(false, false, false, false));
        let (result, seen) = timeout(DEADLINE, async {
            tokio::join!(
                exchange_at::<ReadReply>(&fixture.root, fixture.uid, &request),
                fake_pi(fixture.bind(), wire.as_bytes())
            )
        })
        .await
        .unwrap();
        assert_eq!(
            seen,
            json!({"op":"read","includeSend":true,"sessionId":"$1","generation":"2-3","windowId":"@4","paneId":"%5","instanceId":ID})
        );
        let ReadReply::Ok(snapshot) = result.unwrap();
        let actual = serde_json::to_value(snapshot).unwrap();
        let mut expected = response;
        expected.as_object_mut().unwrap().remove("status");
        assert_eq!(actual, expected);
        expected.as_object_mut().unwrap().remove("draft");
        expected["status"] = "ok".into();
        assert!(serde_json::from_value::<ReadReply>(expected).is_err());
    }

    #[tokio::test]
    async fn reads_optional_stop_revision_without_leaking_it_to_legacy_clients() {
        let base = json!({
            "status":"ok","instanceId":ID,"draftRevision":"13","draft":null,
            "messages":[],"subagents":null,"activity":"working","queued":false,
        });
        let instance = PiInstanceId::new(ID).unwrap();
        let token = "fedcba9876543210fedcba9876543210";
        for (include_stop, revision, valid) in [
            (true, Some(json!(token)), true),
            (true, None, true), // Older extension ignores the read flag.
            (false, Some(json!(token)), true),
            (true, Some(json!(token.to_uppercase())), false),
            (true, Some(Value::Null), false),
        ] {
            let fixture = Fixture::new();
            let mut reply = base.clone();
            if let Some(revision) = revision {
                reply["stopRevision"] = revision;
            }
            let wire = format!("{reply}\n");
            let request = request(Operation::read(false, false, include_stop, false));
            let (result, seen) = timeout(DEADLINE, async {
                tokio::join!(
                    exchange_at::<ReadReply>(&fixture.root, fixture.uid, &request),
                    fake_pi(fixture.bind(), wire.as_bytes())
                )
            })
            .await
            .unwrap();
            assert_eq!(
                seen.get("includeStop"),
                include_stop.then_some(&Value::Bool(true))
            );
            let result =
                result.and_then(|reply| reply.into_snapshot(instance, false, include_stop, false));
            if valid {
                let mut expected = reply;
                let fields = expected.as_object_mut().unwrap();
                fields.remove("status");
                if !include_stop {
                    fields.remove("stopRevision");
                }
                assert_eq!(serde_json::to_value(result.unwrap()).unwrap(), expected);
            } else {
                assert_eq!(result.err(), Some(PiChatError::Uncertain));
            }
        }
    }

    #[tokio::test]
    async fn negotiates_activity_without_changing_legacy_chat_reads() {
        let legacy = json!({
            "instanceId": ID, "draftRevision": "13", "sendEpoch": ID, "draft": null,
            "messages": [
                {"id":"1","role":"user","text":"prompt","textComplete":false},
                {"id":"2","role":"assistant","text":"partial answer"},
                {"id":"3","role":"tool","text":"","tool":"read","toolState":"finished"},
            ],
            "subagents": ["legacy"], "activity": "working", "queued": false, "model":"model",
        });
        let mut current = legacy.clone();
        current["work"] = json!({
            "tool":{"name":"read","target":"data.txt"}, "promptTitle":"Choose an option",
            "subagents":[
                {"id":"q","type":"reviewer","state":"queued"},
                {"id":"r","type":"worker","state":"running","task":"😀".repeat(80),"toolUses":1_000_000},
                {"id":"d","type":"reviewer","state":"completed","toolUses":0},
                {"id":"s","type":"reviewer","state":"stopped"},
                {"id":"f","type":"reviewer","state":"failed"},
            ],
        });
        current["messages"][1]["outcome"] = json!("truncated");
        for (index, outcome) in ["limit", "error", "aborted"].into_iter().enumerate() {
            current["messages"].as_array_mut().unwrap().insert(index + 2, json!({
                "id": format!("outcome-{index}"), "role":"assistant", "text":"", "outcome":outcome,
            }));
        }
        let mut signals = current.clone();
        let rows = signals["work"]["subagents"].as_array_mut().unwrap();
        rows[1]["turnsUsed"] = json!(1_000_000);
        rows[1]["turnLimit"] = json!(1_000_000);
        rows[1]["waitingForAnswer"] = json!(false);
        rows[2]["turnsUsed"] = json!(0);
        rows[2]["turnLimit"] = json!(1);
        rows[2]["waitingForAnswer"] = json!(true);
        rows[3]["stopReason"] = json!("turnLimit");
        rows[4]["stopReason"] = json!("failed");
        rows[4]["turnsUsed"] = json!(1);
        rows.push(json!({"id":"c","type":"worker","state":"stopped","stopReason":"cancelled"}));
        let mut empty_agents = legacy.clone();
        empty_agents["work"] = json!({"subagents":[]});
        let mut unavailable_agents = legacy.clone();
        unavailable_agents["work"] = json!({"tool":{"name":"bash"}});
        let instance = PiInstanceId::new(ID).unwrap();
        for (include_activity, snapshot, expected) in [
            (true, &signals, &signals),
            (true, &current, &current), // An older extension only supports includeActivity.
            (true, &empty_agents, &empty_agents),
            (true, &unavailable_agents, &unavailable_agents),
            (true, &legacy, &legacy), // An old extension ignores both flags.
            (false, &signals, &legacy), // A nonconforming extension provides activity anyway.
            (false, &legacy, &legacy),
        ] {
            let fixture = Fixture::new();
            let mut reply = snapshot.clone();
            reply["status"] = json!("ok");
            let wire = format!("{reply}\n");
            let request = request(Operation::read(true, false, false, include_activity));
            let (response, seen) = timeout(DEADLINE, async {
                tokio::join!(
                    exchange_at::<ReadReply>(&fixture.root, fixture.uid, &request),
                    fake_pi(fixture.bind(), wire.as_bytes())
                )
            })
            .await
            .unwrap();
            let mut expected_read = json!({
                "op":"read", "includeSend":true, "includeDetails":true,
                "sessionId":"$1", "generation":"2-3", "windowId":"@4", "paneId":"%5", "instanceId":ID,
            });
            if include_activity {
                expected_read["includeActivity"] = json!(true);
                expected_read["includeSubagentSignals"] = json!(true);
            }
            assert_eq!(seen, expected_read);
            let snapshot = response
                .unwrap()
                .into_snapshot(instance, true, false, include_activity)
                .unwrap();
            assert_eq!(&serde_json::to_value(snapshot).unwrap(), expected);
        }
    }

    #[tokio::test]
    async fn rejects_invalid_activity_on_opted_in_reads() {
        let base = json!({
            "status":"ok", "instanceId":ID, "draftRevision":"13", "draft":null,
            "messages":[], "subagents":null, "activity":"working", "queued":false,
        });
        let instance = PiInstanceId::new(ID).unwrap();
        let row = json!({"id":"1","type":"reviewer","state":"running"});
        let agents = |subagents: Value| json!({"subagents":subagents});
        let agent_field = |field: &str, value: Value| {
            let mut agent = row.clone();
            agent[field] = value;
            agents(json!([agent]))
        };
        let mut invalid = Vec::new();
        for work in [
            Value::Null,
            json!({"promptTitle":null}),
            json!({"promptTitle":"a\u{85}b"}),
            json!({"promptTitle":"a\u{202e}b"}),
            json!({"promptTitle":"a\u{2028}b"}),
            json!({"promptTitle":"a\u{2029}b"}),
            json!({"promptTitle":"😀".repeat(65)}),
            json!({"tool":null}),
            json!({"tool":{"name":"read","target":null}}),
            json!({"tool":{"name":"read","target":"/tmp/file"}}),
            json!({"tool":{"name":"read","target":"folder\\file"}}),
            json!({"tool":{"name":"read","target":"C:file"}}),
            json!({"tool":{"name":"read","target":".."}}),
            json!({"tool":{"name":"bash","target":"file"}}),
            json!({"tool":{"name":"read","args":[]}}),
            json!({"subagents":null}),
            agents(json!([row, row])),
            agents(json!(
                (0..13)
                    .map(|id| json!({"id":id.to_string(),"type":"reviewer","state":"queued"}))
                    .collect::<Vec<_>>()
            )),
            agents(json!([{"id":"done","type":"reviewer","state":"completed"}, row])),
            agent_field("id", json!("a".repeat(129))),
            agent_field("task", json!("😀".repeat(81))),
            agent_field("task", Value::Null),
            agent_field("toolUses", Value::Null),
            agent_field("toolUses", json!(1_000_001)),
            agent_field("toolUses", json!(1.5)),
            agent_field("toolUses", json!(-1)),
            agent_field("state", json!("unknown")),
            agent_field("transcript", json!([])),
            agent_field("stopReason", Value::Null),
            agent_field("turnsUsed", Value::Null),
            agent_field("turnsUsed", json!(-1)),
            agent_field("turnsUsed", json!(1.5)),
            agent_field("turnsUsed", json!(1_000_001)),
            agent_field("turnLimit", Value::Null),
            agent_field("turnLimit", json!(1)),
            agent_field("waitingForAnswer", Value::Null),
            agent_field("waitingForAnswer", json!("true")),
        ] {
            let mut reply = base.clone();
            reply["work"] = work;
            invalid.push(reply);
        }
        for (state, fields) in [
            ("stopped", json!({"stopReason":"unknown"})),
            ("stopped", json!({"stopReason":"failed"})),
            ("failed", json!({"stopReason":"cancelled"})),
            ("running", json!({"stopReason":"turnLimit"})),
            ("queued", json!({"turnsUsed":0})),
            ("queued", json!({"turnsUsed":0,"turnLimit":1})),
            ("running", json!({"turnsUsed":0,"turnLimit":0})),
            ("running", json!({"turnsUsed":0,"turnLimit":1.5})),
            ("running", json!({"turnsUsed":0,"turnLimit":1_000_001})),
            ("running", json!({"turnsUsed":2,"turnLimit":1})),
            ("running", json!({"waitingForAnswer":true})),
        ] {
            let mut agent = row.clone();
            agent["state"] = json!(state);
            agent
                .as_object_mut()
                .unwrap()
                .extend(fields.as_object().unwrap().clone());
            let mut reply = base.clone();
            reply["work"] = agents(json!([agent]));
            invalid.push(reply);
        }
        for (role, outcome) in [
            ("user", json!("aborted")),
            ("tool", json!("error")),
            ("assistant", json!("provider error")),
            ("assistant", Value::Null),
        ] {
            let mut reply = base.clone();
            reply["messages"] = json!([{"id":"1","role":role,"text":"message","outcome":outcome}]);
            invalid.push(reply);
        }
        for reply in invalid {
            let wire = format!("{reply}\n");
            let result = read_frame::<ReadReply>(&mut wire.as_bytes())
                .await
                .and_then(|reply| reply.into_snapshot(instance, false, false, true));
            assert_eq!(result.err(), Some(PiChatError::Uncertain), "{reply}");
        }
    }

    #[tokio::test]
    async fn rejects_unsafe_socket_paths_and_permissions() {
        let fixture = Fixture::new();
        let _listener = fixture.bind();
        assert!(connect(&fixture.root, fixture.uid, ID).await.is_ok());
        assert!(
            connect(&fixture.root, fixture.uid.wrapping_add(1), ID)
                .await
                .is_err()
        );
        set_mode(&fixture.root, 0o755);
        assert!(connect(&fixture.root, fixture.uid, ID).await.is_err());
        set_mode(&fixture.root, 0o700);
        set_mode(&fixture.socket(), 0o660);
        assert!(connect(&fixture.root, fixture.uid, ID).await.is_err());
        set_mode(&fixture.socket(), 0o600);
        symlink(&fixture.root, fixture.root.join("alias")).unwrap();
        assert!(
            connect(&fixture.root.join("alias"), fixture.uid, ID)
                .await
                .is_err()
        );
        fs::rename(fixture.socket(), fixture.root.join("real.sock")).unwrap();
        symlink(fixture.root.join("real.sock"), fixture.socket()).unwrap();
        assert!(connect(&fixture.root, fixture.uid, ID).await.is_err());
    }

    #[tokio::test]
    async fn rejects_malformed_unterminated_and_oversized_replies() {
        let mut oversized = vec![b' '; REPLY_LIMIT];
        oversized.extend(b"{\"status\":\"ok\"}\n");
        for reply in [
            b"{\"status\":\"ok\"}".as_slice(),
            b"{\"status\":\"unknown\"}\n",
            b"[\"ok\"]\n",
            &oversized,
        ] {
            let fixture = Fixture::new();
            let request = request(Operation::Edit {
                include_revision: false,
                draft_revision: "1",
                text: "",
            });
            let (result, _) = timeout(DEADLINE, async {
                tokio::join!(
                    exchange_at::<HandoffReply>(&fixture.root, fixture.uid, &request),
                    fake_pi(fixture.bind(), reply)
                )
            })
            .await
            .unwrap();
            assert!(matches!(result, Err(PiChatError::Uncertain)));
        }
    }
}
