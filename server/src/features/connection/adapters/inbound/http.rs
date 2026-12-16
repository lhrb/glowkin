use std::{convert::Infallible, io, path::PathBuf, sync::Arc, time::Duration};

use axum::{
    Extension, Json, Router,
    body::{Body, Bytes, to_bytes},
    extract::{Request, State},
    http::{Method, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use futures_util::stream;
use hyper::{body::Incoming, server::conn::http1, service::service_fn};
use hyper_util::rt::{TokioIo, TokioTimer};
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::{
    net::TcpListener,
    sync::{Notify, Semaphore},
    time::timeout,
};
use tower::{Service, ServiceBuilder};

use super::{Capabilities, domain::Snapshot};
use crate::features::workspace::{
    CHAT_REQUEST_LIMIT, ChatSnapshot, CloseError, CloseMode, DraftText, GitCommit, GitError,
    InputError, LiteralText, OpenError, PaneActivity, PaneInput, PaneInputCommand, PaneKey,
    PaneMode, PaneTarget, PiChatError, PiCommandInvocation, PiHistory, PiHistoryNavigation,
    PiHistoryReader, PiHistoryState, PiInstanceId, PiModelChange, PiModelUpdate, ProjectFolderId,
    ProjectFolders, ReadError, SavedChats, StopRevision, Target, Tmux, UnreadToken, Workspace,
    commit_git_changes as commit_workspace_git_changes, edit_pi_draft, list_pi_commands,
    navigate_pi_history, new_pi_session, pi_model_settings,
    read_git_changes as read_workspace_git_changes, read_pi_chat, run_pi_command, send_pi_draft,
    stop_pi_run, stream_pi_draft,
};

#[path = "saved_chat.rs"]
mod saved_chat;
use saved_chat::{LIST_SAVED_CHAT_PATH, RESUME_SAVED_CHAT_PATH, SAVED_CHAT_OUTCOME_PATH};

const SNAPSHOT_PATH: &str = "/v1/connection/snapshot";
const START_AGENT_PATH: &str = "/v1/workspace/start-agent";
const LIST_PROJECT_FOLDERS_PATH: &str = "/v1/workspace/list-project-folders";
const OPEN_PROJECT_PATH: &str = "/v1/workspace/open-project";
const OPEN_PATH: &str = "/v1/workspace/open-shell";
const CLOSE_PANE_PATH: &str = "/v1/workspace/close-pane";
const READ_PATH: &str = "/v1/workspace/read-pane";
const SEND_INPUT_PATH: &str = "/v1/workspace/send-input";
const READ_PI_CHAT_PATH: &str = "/v1/workspace/read-pi-chat";
const ACK_PI_UNREAD_PATH: &str = "/v1/workspace/ack-pi-unread";
const EDIT_PI_DRAFT_PATH: &str = "/v1/workspace/edit-pi-draft";
const SEND_PI_DRAFT_PATH: &str = "/v1/workspace/send-pi-draft";
const STOP_PI_RUN_PATH: &str = "/v1/workspace/stop-pi-run";
const STREAM_PI_DRAFT_PATH: &str = "/v1/workspace/stream-pi-draft";
const LIST_PI_COMMANDS_PATH: &str = "/v1/workspace/list-pi-commands";
const RUN_PI_COMMAND_PATH: &str = "/v1/workspace/run-pi-command";
const LIST_PI_HISTORY_PATH: &str = "/v1/workspace/list-pi-history";
const NAVIGATE_PI_HISTORY_PATH: &str = "/v1/workspace/navigate-pi-history";
const READ_PI_MODEL_SETTINGS_PATH: &str = "/v1/workspace/read-pi-model-settings";
const SET_PI_MODEL_SETTINGS_PATH: &str = "/v1/workspace/set-pi-model-settings";
const NEW_PI_SESSION_PATH: &str = "/v1/workspace/new-pi-session";
const READ_GIT_CHANGES_PATH: &str = "/v1/workspace/read-git-changes";
const COMMIT_GIT_CHANGES_PATH: &str = "/v1/workspace/commit-git-changes";
const TERMINAL_READ: &str = "x-glowkin-terminal";
const DRAFT_ACK: &str = "x-glowkin-draft-revision";
const CHAT_DETAILS: &str = "x-glowkin-chat-details";
const CHAT_ACTIVITY: &str = "x-glowkin-chat-activity";
const CHAT_UNREAD: &str = "x-glowkin-pi-unread";
const CHAT_STOP: &str = "x-glowkin-pi-stop";
const NDJSON: &str = "application/x-ndjson";

const SNAPSHOT_BODY_LIMIT: usize = 65536;
const PROJECT_BODY_LIMIT: usize = 32768;
const TARGET_BODY_LIMIT: usize = 256;
const INPUT_BODY_LIMIT: usize = 2048;
const STOP_BODY_LIMIT: usize = 512;

pub(super) struct BridgeState {
    snapshot: Snapshot,
    tmux: Arc<Tmux>,
    pi_history: PiHistoryReader,
    capabilities: Capabilities,
    draft_slots: Arc<Semaphore>,
    projects: ProjectFolders,
    git_slot: Option<Arc<Semaphore>>,
    saved_chats: Option<Arc<SavedChats>>,
}

impl BridgeState {
    pub(super) fn new(
        snapshot: Snapshot,
        tmux: Tmux,
        capabilities: Capabilities,
        saved_chat_root: Option<PathBuf>,
    ) -> Self {
        let git_slot = capabilities
            .git_changes
            .then(|| Arc::new(Semaphore::new(1)));
        let tmux = Arc::new(tmux);
        Self {
            snapshot,
            pi_history: PiHistoryReader::new(Arc::clone(&tmux)),
            saved_chats: capabilities
                .resume_saved_chat
                .then(|| Arc::new(SavedChats::new(Arc::clone(&tmux), saved_chat_root))),
            tmux,
            capabilities,
            draft_slots: Arc::new(Semaphore::new(8)),
            projects: ProjectFolders::new(),
            git_slot,
        }
    }
}

fn router(state: BridgeState) -> Router {
    Router::new()
        .route(
            SNAPSHOT_PATH,
            get(snapshot_response)
                .fallback(|| async { (StatusCode::METHOD_NOT_ALLOWED, [(header::ALLOW, "GET")]) }),
        )
        .route(START_AGENT_PATH, post(start_agent))
        .route(LIST_PROJECT_FOLDERS_PATH, post(list_project_folders))
        .route(OPEN_PROJECT_PATH, post(open_project))
        .route(OPEN_PATH, post(open_shell))
        .route(CLOSE_PANE_PATH, post(close_pane))
        .route(READ_PATH, post(read_pane_response))
        .route(SEND_INPUT_PATH, post(send_input))
        .route(READ_PI_CHAT_PATH, post(read_chat_response))
        .route(ACK_PI_UNREAD_PATH, post(ack_unread))
        .route(EDIT_PI_DRAFT_PATH, post(edit_draft))
        .route(SEND_PI_DRAFT_PATH, post(send_draft))
        .route(STOP_PI_RUN_PATH, post(stop_run))
        .route(STREAM_PI_DRAFT_PATH, post(draft_stream))
        .route(LIST_PI_COMMANDS_PATH, post(list_commands))
        .route(RUN_PI_COMMAND_PATH, post(run_command))
        .route(LIST_PI_HISTORY_PATH, post(list_history))
        .route(NAVIGATE_PI_HISTORY_PATH, post(navigate_history))
        .route(READ_PI_MODEL_SETTINGS_PATH, post(read_model_settings))
        .route(SET_PI_MODEL_SETTINGS_PATH, post(set_model_settings))
        .route(NEW_PI_SESSION_PATH, post(new_session))
        .route(LIST_SAVED_CHAT_PATH, post(saved_chat::list))
        .route(RESUME_SAVED_CHAT_PATH, post(saved_chat::resume))
        .route(SAVED_CHAT_OUTCOME_PATH, post(saved_chat::outcome))
        .route(READ_GIT_CHANGES_PATH, post(read_git_changes))
        .route(COMMIT_GIT_CHANGES_PATH, post(commit_git_changes))
        .with_state(Arc::new(state))
}

pub(super) async fn serve(listener: TcpListener, state: BridgeState) -> io::Result<()> {
    let app = ServiceBuilder::new()
        .layer(middleware::from_fn(wire_contract))
        .service(router(state));
    // Keep connection-level deadlines and disable keep-alive as before.
    // A successful draft stream alone can outlive the connection deadline.
    let mut http = http1::Builder::new();
    http.keep_alive(false)
        .timer(TokioTimer::new())
        .header_read_timeout(Duration::from_secs(5));

    loop {
        let (stream, _) = listener.accept().await?;
        let app = app.clone();
        let streaming = Arc::new(Notify::new());
        let started = Arc::clone(&streaming);
        let service = service_fn(move |mut request: Request<Incoming>| {
            request.extensions_mut().insert(Arc::clone(&started));
            app.clone().call(request.map(Body::new))
        });
        let connection = http.serve_connection(TokioIo::new(stream), service);
        tokio::spawn(async move {
            // A disconnected or stalled client must not stop the listener.
            tokio::pin!(connection);
            tokio::select! {
                _ = &mut connection => (),
                _ = tokio::time::sleep(Duration::from_secs(10)) => (),
                _ = streaming.notified() => { let _ = connection.await; }
            }
        });
    }
}

async fn wire_contract(request: Request, next: Next) -> Response {
    let no_store = matches!(
        request.uri().path(),
        LIST_PROJECT_FOLDERS_PATH
            | OPEN_PROJECT_PATH
            | CLOSE_PANE_PATH
            | READ_PI_CHAT_PATH
            | ACK_PI_UNREAD_PATH
            | EDIT_PI_DRAFT_PATH
            | SEND_PI_DRAFT_PATH
            | STOP_PI_RUN_PATH
            | STREAM_PI_DRAFT_PATH
            | LIST_PI_COMMANDS_PATH
            | RUN_PI_COMMAND_PATH
            | LIST_PI_HISTORY_PATH
            | NAVIGATE_PI_HISTORY_PATH
            | READ_PI_MODEL_SETTINGS_PATH
            | SET_PI_MODEL_SETTINGS_PATH
            | NEW_PI_SESSION_PATH
            | LIST_SAVED_CHAT_PATH
            | RESUME_SAVED_CHAT_PATH
            | SAVED_CHAT_OUTCOME_PATH
            | READ_GIT_CHANGES_PATH
            | COMMIT_GIT_CHANGES_PATH
    );
    // Axum normally ignores queries for routing and accepts HEAD on GET routes.
    let mut response = if !matches!(
        *request.method(),
        Method::GET | Method::POST | Method::PUT | Method::PATCH | Method::DELETE
    ) {
        StatusCode::NOT_IMPLEMENTED.into_response()
    } else if request.uri().query().is_some() {
        StatusCode::NOT_FOUND.into_response()
    } else {
        next.run(request).await
    };
    if response.status() == StatusCode::NO_CONTENT {
        response.headers_mut().remove(header::CONTENT_LENGTH);
    }
    if no_store {
        response.headers_mut().insert(
            header::CACHE_CONTROL,
            header::HeaderValue::from_static("no-store"),
        );
    }
    response
}

async fn snapshot_response(State(state): State<Arc<BridgeState>>) -> Response {
    let workspace = state.tmux.inventory().await;
    let encoded = encode_snapshot(&state.snapshot, &state.capabilities, &workspace);
    let mut response = Response::new(Body::from(encoded));
    response.headers_mut().insert(
        header::CONTENT_TYPE,
        header::HeaderValue::from_static("application/json"),
    );
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store"),
    );
    response
}

fn encode_snapshot(
    snapshot: &Snapshot,
    capabilities: &Capabilities,
    workspace: &Workspace,
) -> String {
    let mut body = json!({
        "protocolVersion": 1,
        "revision": snapshot.revision,
        "startAgentEnabled": capabilities.start_agent,
        "workspace": workspace_json(workspace),
    });
    let mut encoded = body.to_string();
    if encoded.len() > SNAPSHOT_BODY_LIMIT {
        body["workspace"] = workspace_json(&Workspace::Unavailable);
        encoded = body.to_string();
    }
    // The advertisement cannot displace the required inventory.
    body["paneInputEnabled"] = json!(capabilities.pane_input);
    let advertised = body.to_string();
    if advertised.len() <= SNAPSHOT_BODY_LIMIT {
        encoded = advertised;
    } else {
        body.as_object_mut().unwrap().remove("paneInputEnabled");
    }
    // Folder data may use only the budget left after the baseline response.
    if let Workspace::Ready(session) = workspace
        && session.panes.iter().any(|pane| pane.folder.is_some())
        && let Some(entries) = body
            .pointer_mut("/workspace/session/panes")
            .and_then(Value::as_array_mut)
    {
        for (entry, pane) in entries.iter_mut().zip(&session.panes) {
            if let Some(folder) = &pane.folder {
                entry["folder"] = json!({"key": folder.key, "name": folder.name});
            }
        }
        let with_folders = body.to_string();
        if with_folders.len() <= SNAPSHOT_BODY_LIMIT {
            encoded = with_folders;
        } else {
            for entry in body["workspace"]["session"]["panes"]
                .as_array_mut()
                .unwrap()
            {
                entry.as_object_mut().unwrap().remove("folder");
            }
        }
    }
    // Activity cannot displace any previously supported metadata.
    if let Workspace::Ready(session) = workspace
        && session.panes.iter().any(|pane| pane.activity.is_some())
        && let Some(entries) = body
            .pointer_mut("/workspace/session/panes")
            .and_then(Value::as_array_mut)
    {
        for (entry, pane) in entries.iter_mut().zip(&session.panes) {
            if let Some(activity) = pane.activity {
                entry["activity"] = json!(match activity {
                    PaneActivity::Busy => "busy",
                    PaneActivity::Idle => "idle",
                    PaneActivity::Done => "done",
                    PaneActivity::NeedsInput => "needs_input",
                    PaneActivity::Permission => "permission",
                });
            }
        }
        let with_activity = body.to_string();
        if with_activity.len() <= SNAPSHOT_BODY_LIMIT {
            encoded = with_activity;
        } else {
            for entry in body["workspace"]["session"]["panes"]
                .as_array_mut()
                .unwrap()
            {
                entry.as_object_mut().unwrap().remove("activity");
            }
        }
    }
    // Unread never takes space from existing fields.
    if let Workspace::Ready(session) = workspace
        && session.panes.iter().any(|pane| pane.unread)
        && let Some(entries) = body
            .pointer_mut("/workspace/session/panes")
            .and_then(Value::as_array_mut)
    {
        for (entry, pane) in entries.iter_mut().zip(&session.panes) {
            if pane.unread {
                entry["unread"] = json!(true);
            }
        }
        let with_unread = body.to_string();
        if with_unread.len() <= SNAPSHOT_BODY_LIMIT {
            encoded = with_unread;
        } else {
            for entry in body["workspace"]["session"]["panes"]
                .as_array_mut()
                .unwrap()
            {
                entry.as_object_mut().unwrap().remove("unread");
            }
        }
    }
    // Mode is optional and cannot displace any previously supported field.
    if let Workspace::Ready(session) = workspace
        && session.panes.iter().any(|pane| pane.mode.is_some())
        && let Some(entries) = body
            .pointer_mut("/workspace/session/panes")
            .and_then(Value::as_array_mut)
    {
        for (entry, pane) in entries.iter_mut().zip(&session.panes) {
            if let Some(mode) = &pane.mode {
                entry["mode"] = json!(match mode {
                    PaneMode::Terminal => "terminal",
                    PaneMode::Pi(_) => "pi",
                });
            }
        }
        let with_modes = body.to_string();
        if with_modes.len() <= SNAPSHOT_BODY_LIMIT {
            encoded = with_modes;
        } else {
            for entry in body["workspace"]["session"]["panes"]
                .as_array_mut()
                .unwrap()
            {
                entry.as_object_mut().unwrap().remove("mode");
            }
        }
    }
    // Later opt-ins cannot displace inventory or earlier advertisements.
    for (enabled, field) in [
        (capabilities.terminal_input, "terminalInputEnabled"),
        (capabilities.close_pane, "closePaneEnabled"),
    ] {
        if enabled {
            body[field] = json!(true);
            let advertised = body.to_string();
            if advertised.len() <= SNAPSHOT_BODY_LIMIT {
                encoded = advertised;
            } else {
                body.as_object_mut().unwrap().remove(field);
            }
        }
    }
    // Display-only topics use only the space left after all existing fields.
    if let Workspace::Ready(session) = workspace
        && session.panes.iter().any(|pane| pane.topic.is_some())
        && let Some(entries) = body
            .pointer_mut("/workspace/session/panes")
            .and_then(Value::as_array_mut)
    {
        for (entry, pane) in entries.iter_mut().zip(&session.panes) {
            if let Some(topic) = &pane.topic {
                entry["topic"] = json!(topic);
            }
        }
        let with_topics = body.to_string();
        if with_topics.len() <= SNAPSHOT_BODY_LIMIT {
            encoded = with_topics;
        }
    }
    // Display paths never displace existing fields and are only sent with terminal mode.
    if let Workspace::Ready(session) = workspace
        && let Some(entries) = body
            .pointer_mut("/workspace/session/panes")
            .and_then(Value::as_array_mut)
    {
        let mut added = false;
        for (entry, pane) in entries.iter_mut().zip(&session.panes) {
            if entry["mode"] == "terminal"
                && let Some(path) = &pane.working_directory
            {
                entry["workingDirectory"] = json!(path);
                added = true;
            }
        }
        if added {
            let with_paths = body.to_string();
            if with_paths.len() <= SNAPSHOT_BODY_LIMIT {
                encoded = with_paths;
            }
        }
    }
    // Advertise the picker without displacing any earlier snapshot fields.
    let project_field = if capabilities.open_project {
        ",\"openProjectEnabled\":true}"
    } else {
        ",\"openProjectEnabled\":false}"
    };
    if encoded.len() - 1 + project_field.len() <= SNAPSHOT_BODY_LIMIT {
        encoded.pop(); // Closing object brace.
        encoded.push_str(project_field);
    }
    // Close identities are optional and cannot displace any advertised metadata.
    if body["closePaneEnabled"] == true
        && let Workspace::Ready(session) = workspace
        && session
            .panes
            .iter()
            .any(|pane| matches!(pane.mode, Some(PaneMode::Pi(_))))
    {
        let mut sent: Value = serde_json::from_str(&encoded).expect("encoded snapshot JSON");
        if let Some(entries) = sent["workspace"]["session"]["panes"].as_array_mut() {
            let mut remaining = SNAPSHOT_BODY_LIMIT - encoded.len();
            for (entry, pane) in entries.iter_mut().zip(&session.panes) {
                if entry["mode"] == "pi"
                    && let Some(PaneMode::Pi(instance)) = &pane.mode
                {
                    // Verified identities contain only lowercase hex digits; no escaping.
                    let added = ",\"piInstanceId\":\"\"".len() + instance.len();
                    if added > remaining {
                        break;
                    }
                    entry["piInstanceId"] = json!(instance);
                    remaining -= added;
                }
            }
            if remaining < SNAPSHOT_BODY_LIMIT - encoded.len() {
                encoded = sent.to_string();
            }
        }
    }
    const SAVED_CHAT_FIELD: &str = ",\"resumeSavedChat\":true}";
    if capabilities.resume_saved_chat
        && encoded.len() - 1 + SAVED_CHAT_FIELD.len() <= SNAPSHOT_BODY_LIMIT
    {
        encoded.pop();
        encoded.push_str(SAVED_CHAT_FIELD);
    }
    encoded
}

fn workspace_json(workspace: &Workspace) -> Value {
    match workspace {
        Workspace::Ready(session) => {
            let panes: Vec<_> = session
                .panes
                .iter()
                .map(|pane| {
                    let mut entry = json!({"windowId": pane.window_id, "paneId": pane.pane_id});
                    if let Some(name) = &pane.name {
                        entry["name"] = json!(name);
                    }
                    if !pane.eligible {
                        entry["eligible"] = json!(false);
                    }
                    entry
                })
                .collect();
            let Target {
                session_id,
                server_pid,
                server_start,
            } = session.target;
            json!({"status": "ready", "session": {
                "id": format!("${session_id}"), "name": session.name,
                "generation": format!("{server_pid}-{server_start}"), "panes": panes,
            }})
        }
        Workspace::NoSession => json!({"status": "no_session"}),
        Workspace::MultipleSessions => json!({"status": "multiple_sessions"}),
        Workspace::Unavailable => json!({"status": "unavailable"}),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct OpenRequest {
    session_id: String,
    generation: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct ListProjectFoldersRequest {
    folder_id: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct OpenProjectRequest {
    folder_id: String,
    session_id: String,
    generation: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct PaneRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct ClosePaneRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    bridge_revision: String,
    mode: ClosePaneMode,
    #[serde(default, deserialize_with = "present_string")]
    instance_id: Option<String>,
    closes_window: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "lowercase")]
enum ClosePaneMode {
    Pi,
    Terminal,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct SendInputRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    input: InputRequest,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct ReadChatRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    #[serde(default, deserialize_with = "present_string")]
    instance_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct AckUnreadRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    instance_id: String,
    bridge_revision: String,
    token: String,
}

fn present_string<'de, D: serde::Deserializer<'de>>(
    deserializer: D,
) -> Result<Option<String>, D::Error> {
    String::deserialize(deserializer).map(Some)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct DraftRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    instance_id: String,
    draft_revision: String,
    text: String,
    bridge_revision: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "lowercase")]
enum InputRequest {
    Text(String),
    Command(String),
    Key(String),
}

fn decimal<T: std::str::FromStr>(value: &str) -> Option<T> {
    if !value.bytes().all(|byte| byte.is_ascii_digit())
        || (value.len() > 1 && value.starts_with('0'))
    {
        return None;
    }
    value.parse().ok()
}

fn session_target(id: &str, generation: &str) -> Option<Target> {
    let (pid, start) = generation.split_once('-')?;
    Some(Target {
        session_id: decimal(id.strip_prefix('$')?)?,
        server_pid: decimal(pid)?,
        server_start: decimal(start)?,
    })
}

fn pane_target(
    session_id: &str,
    generation: &str,
    window_id: &str,
    pane_id: &str,
) -> Option<PaneTarget> {
    Some(PaneTarget {
        session: session_target(session_id, generation)?,
        window_id: decimal(window_id.strip_prefix('@')?)?,
        pane_id: decimal(pane_id.strip_prefix('%')?)?,
    })
}

async fn read_target<T: serde::de::DeserializeOwned>(request: Request) -> Result<T, StatusCode> {
    let body = read_json_body(request, TARGET_BODY_LIMIT).await?;
    serde_json::from_slice(&body).map_err(|_| StatusCode::BAD_REQUEST)
}

// Keep the bridge's stricter framing, browser-header checks and status codes
// rather than using Axum's default request JSON extractor.
async fn read_json_body(request: Request, body_limit: usize) -> Result<Bytes, StatusCode> {
    let headers = request.headers();
    if headers.contains_key(header::ORIGIN)
        || headers.contains_key(header::REFERER)
        || headers
            .keys()
            .any(|name| name.as_str().starts_with("sec-fetch-"))
    {
        return Err(StatusCode::FORBIDDEN);
    }
    let mut content_types = headers.get_all(header::CONTENT_TYPE).iter();
    if content_types
        .next()
        .is_none_or(|value| !value.as_bytes().eq_ignore_ascii_case(b"application/json"))
        || content_types.next().is_some()
    {
        return Err(StatusCode::UNSUPPORTED_MEDIA_TYPE);
    }
    let mut lengths = headers.get_all(header::CONTENT_LENGTH).iter();
    let Some(length) = lengths
        .next()
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.parse::<usize>().ok())
    else {
        return Err(StatusCode::BAD_REQUEST);
    };
    if headers.contains_key(header::TRANSFER_ENCODING) || lengths.next().is_some() || length == 0 {
        return Err(StatusCode::BAD_REQUEST);
    }
    if length > body_limit {
        return Err(StatusCode::PAYLOAD_TOO_LARGE);
    }
    let body = match timeout(
        Duration::from_secs(2),
        to_bytes(request.into_body(), body_limit),
    )
    .await
    {
        Ok(Ok(body)) => body,
        Ok(Err(_)) => return Err(StatusCode::BAD_REQUEST),
        Err(_) => return Err(StatusCode::REQUEST_TIMEOUT),
    };
    if body.len() != length {
        return Err(StatusCode::BAD_REQUEST);
    }
    Ok(body)
}

async fn open_shell(State(state): State<Arc<BridgeState>>, request: Request) -> StatusCode {
    let request: OpenRequest = match read_target(request).await {
        Ok(request) => request,
        Err(status) => return status,
    };
    let Some(target) = session_target(&request.session_id, &request.generation) else {
        return StatusCode::BAD_REQUEST;
    };
    match state.tmux.open_shell(target).await {
        Ok(()) => StatusCode::NO_CONTENT,
        Err(OpenError::Unavailable) => StatusCode::CONFLICT,
        Err(OpenError::Uncertain) => StatusCode::SERVICE_UNAVAILABLE,
    }
}

async fn close_pane(State(state): State<Arc<BridgeState>>, request: Request) -> StatusCode {
    if !state.capabilities.close_pane {
        return StatusCode::FORBIDDEN;
    }
    let result = async {
        let body = read_json_body(request, TARGET_BODY_LIMIT).await?;
        let request: ClosePaneRequest = parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
        let target = pane_target(
            &request.session_id,
            &request.generation,
            &request.window_id,
            &request.pane_id,
        )
        .ok_or(StatusCode::BAD_REQUEST)?;
        let mode = match (request.mode, request.instance_id.as_deref()) {
            (ClosePaneMode::Pi, Some(id)) => {
                CloseMode::Pi(PiInstanceId::new(id).ok_or(StatusCode::BAD_REQUEST)?)
            }
            (ClosePaneMode::Terminal, None) => CloseMode::Terminal,
            _ => return Err(StatusCode::BAD_REQUEST),
        };
        if request.bridge_revision != state.snapshot.revision {
            return Err(StatusCode::CONFLICT);
        }
        state
            .tmux
            .close_pane(target, mode, request.closes_window)
            .await
            .map_err(|error| match error {
                CloseError::WouldEndSession => StatusCode::UNPROCESSABLE_ENTITY,
                CloseError::Conflict => StatusCode::CONFLICT,
                CloseError::Uncertain => StatusCode::SERVICE_UNAVAILABLE,
            })
    }
    .await;
    result.map_or_else(|status| status, |()| StatusCode::NO_CONTENT)
}

async fn start_agent(State(state): State<Arc<BridgeState>>, request: Request) -> StatusCode {
    if !state.capabilities.start_agent {
        return StatusCode::FORBIDDEN;
    }
    let result = async {
        let body = read_json_body(request, TARGET_BODY_LIMIT).await?;
        let request: PaneRequest = parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
        let target = pane_target(
            &request.session_id,
            &request.generation,
            &request.window_id,
            &request.pane_id,
        )
        .ok_or(StatusCode::BAD_REQUEST)?;
        state
            .tmux
            .start_agent(target)
            .await
            .map_err(open_error_status)
    }
    .await;
    result.map_or_else(|status| status, |()| StatusCode::NO_CONTENT)
}

async fn list_project_folders(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    if !state.capabilities.open_project {
        return StatusCode::FORBIDDEN.into_response();
    }
    let result = async {
        let body = read_json_body(request, PROJECT_BODY_LIMIT).await?;
        let request: ListProjectFoldersRequest =
            parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
        let id = ProjectFolderId::new(request.folder_id).ok_or(StatusCode::BAD_REQUEST)?;
        state.projects.list(id).await.map_err(open_error_status)
    }
    .await;
    match result {
        Ok(folders) => {
            let folders: Vec<_> = folders
                .into_iter()
                .map(|folder| json!({"id": folder.id.as_str(), "name": folder.name}))
                .collect();
            (
                [(header::X_CONTENT_TYPE_OPTIONS, "nosniff")],
                Json(json!({"folders": folders})),
            )
                .into_response()
        }
        Err(status) => status.into_response(),
    }
}

async fn open_project(State(state): State<Arc<BridgeState>>, request: Request) -> StatusCode {
    if !state.capabilities.open_project {
        return StatusCode::FORBIDDEN;
    }
    let result = async {
        let body = read_json_body(request, PROJECT_BODY_LIMIT).await?;
        let request: OpenProjectRequest = parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
        let id = ProjectFolderId::new(request.folder_id).ok_or(StatusCode::BAD_REQUEST)?;
        let target = session_target(&request.session_id, &request.generation)
            .ok_or(StatusCode::BAD_REQUEST)?;
        let path = state.projects.path(id).await.map_err(open_error_status)?;
        state
            .tmux
            .open_project(target, &path)
            .await
            .map_err(open_error_status)
    }
    .await;
    result.map_or_else(|status| status, |()| StatusCode::NO_CONTENT)
}

fn open_error_status(error: OpenError) -> StatusCode {
    match error {
        OpenError::Unavailable => StatusCode::CONFLICT,
        OpenError::Uncertain => StatusCode::SERVICE_UNAVAILABLE,
    }
}

async fn read_pane_response(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    pane_response(read_pane(request, &state.tmux).await)
}

async fn read_pane(request: Request, tmux: &Tmux) -> Result<String, StatusCode> {
    let terminal = request
        .headers()
        .get_all(TERMINAL_READ)
        .iter()
        .any(|value| value == "1");
    let request: PaneRequest = read_target(request).await?;
    let target = pane_target(
        &request.session_id,
        &request.generation,
        &request.window_id,
        &request.pane_id,
    )
    .ok_or(StatusCode::BAD_REQUEST)?;
    tmux.read_pane(target, terminal)
        .await
        .map_err(|error| match error {
            ReadError::TargetUnavailable => StatusCode::CONFLICT,
            ReadError::PiActive => StatusCode::LOCKED,
            ReadError::CaptureFailed => StatusCode::SERVICE_UNAVAILABLE,
        })
}

async fn send_input(State(state): State<Arc<BridgeState>>, request: Request) -> StatusCode {
    if !state.capabilities.terminal_input {
        return StatusCode::FORBIDDEN;
    }
    let body = match read_json_body(request, INPUT_BODY_LIMIT).await {
        Ok(body) => body,
        Err(status) => return status,
    };
    let Some(command) = input_command(&body) else {
        return StatusCode::BAD_REQUEST;
    };
    match state.tmux.send_input(command).await {
        Ok(()) => StatusCode::NO_CONTENT,
        Err(InputError::Rejected) => StatusCode::CONFLICT,
        Err(InputError::Uncertain) => StatusCode::SERVICE_UNAVAILABLE,
    }
}

async fn read_chat_response(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    let (snapshot, unread) =
        match read_chat(request, &state.tmux, state.capabilities.pane_input).await {
            Ok(result) => result,
            Err(status) => return status.into_response(),
        };
    let mut response = chat_response(snapshot, state.capabilities.pane_input);
    if let Some(token) = unread {
        response
            .headers_mut()
            .insert(CHAT_UNREAD, header::HeaderValue::from_str(&token).unwrap());
    }
    response
}

async fn read_chat(
    request: Request,
    tmux: &Tmux,
    input_enabled: bool,
) -> Result<(ChatSnapshot, Option<String>), StatusCode> {
    // Use a header so older bridges still accept the original strict JSON body.
    let include_details = request
        .headers()
        .get(CHAT_DETAILS)
        .is_some_and(|value| value == "1");
    let opening = request
        .headers()
        .get(CHAT_UNREAD)
        .is_some_and(|value| value == "1");
    let mut stop_headers = request.headers().get_all(CHAT_STOP).iter();
    let include_stop = input_enabled
        && stop_headers.next().is_some_and(|value| value == "1")
        && stop_headers.next().is_none();
    let mut activity_headers = request.headers().get_all(CHAT_ACTIVITY).iter();
    let include_activity = activity_headers.next().is_some_and(|value| value == "1")
        && activity_headers.next().is_none();
    let body = read_json_body(request, TARGET_BODY_LIMIT).await?;
    let request: ReadChatRequest = parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
    let target = pane_target(
        &request.session_id,
        &request.generation,
        &request.window_id,
        &request.pane_id,
    )
    .ok_or(StatusCode::BAD_REQUEST)?;
    let expected = match &request.instance_id {
        Some(id) => Some(PiInstanceId::new(id).ok_or(StatusCode::BAD_REQUEST)?),
        None => None,
    };
    read_pi_chat(
        tmux,
        target,
        expected,
        include_details,
        opening,
        include_stop,
        include_activity,
    )
    .await
    .map_err(chat_error_status)
}

async fn ack_unread(State(state): State<Arc<BridgeState>>, request: Request) -> StatusCode {
    let result = async {
        let body = read_json_body(request, 512).await?;
        let request: AckUnreadRequest = parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
        let target = pane_target(
            &request.session_id,
            &request.generation,
            &request.window_id,
            &request.pane_id,
        )
        .ok_or(StatusCode::BAD_REQUEST)?;
        let instance = PiInstanceId::new(&request.instance_id).ok_or(StatusCode::BAD_REQUEST)?;
        let token = UnreadToken::new(&request.token).ok_or(StatusCode::BAD_REQUEST)?;
        if request.bridge_revision != state.snapshot.revision {
            return Err(StatusCode::CONFLICT);
        }
        state
            .tmux
            .acknowledge_unread(target, instance, token)
            .await
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)
    }
    .await;
    result.map_or_else(|status| status, |()| StatusCode::NO_CONTENT)
}

async fn draft_stream(
    State(state): State<Arc<BridgeState>>,
    Extension(started): Extension<Arc<Notify>>,
    request: Request,
) -> Response {
    let opened = async {
        let request: PiTargetRequest = read_target(request).await?;
        let target = pane_target(
            &request.session_id,
            &request.generation,
            &request.window_id,
            &request.pane_id,
        )
        .ok_or(StatusCode::BAD_REQUEST)?;
        let instance = PiInstanceId::new(&request.instance_id).ok_or(StatusCode::BAD_REQUEST)?;
        if request.bridge_revision != state.snapshot.revision {
            return Err(StatusCode::CONFLICT);
        }
        let slot = Arc::clone(&state.draft_slots)
            .try_acquire_owned()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let mut stream = stream_pi_draft(&state.tmux, target, instance)
            .await
            .map_err(chat_error_status)?;
        let first = stream.next(true).await.map_err(chat_error_status)?;
        Ok((stream, Some(first), slot))
    }
    .await;
    let opened = match opened {
        Ok(opened) => opened,
        Err(status) => return status.into_response(),
    };
    started.notify_one();
    let input_enabled = state.capabilities.pane_input;
    let body = stream::unfold(opened, move |(mut stream, first, slot)| async move {
        let mut frame = match first {
            Some(first) => first,
            None => stream.next(false).await.ok()?,
        };
        frame.editable &= input_enabled;
        frame.sendable &= input_enabled;
        let mut line = serde_json::to_vec(&frame).ok()?;
        line.push(b'\n');
        Some((Ok::<_, Infallible>(Bytes::from(line)), (stream, None, slot)))
    });
    (
        [
            (header::CONTENT_TYPE, NDJSON),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
        ],
        Body::from_stream(body),
    )
        .into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct PiTargetRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    instance_id: String,
    bridge_revision: String,
}

impl PiTargetRequest {
    async fn read(request: Request) -> Result<Self, StatusCode> {
        let body = read_json_body(request, TARGET_BODY_LIMIT).await?;
        parse_object(&body).ok_or(StatusCode::BAD_REQUEST)
    }

    fn resolve(&self, bridge_revision: &str) -> Result<(PaneTarget, PiInstanceId<'_>), StatusCode> {
        let target = pane_target(
            &self.session_id,
            &self.generation,
            &self.window_id,
            &self.pane_id,
        )
        .ok_or(StatusCode::BAD_REQUEST)?;
        let instance = PiInstanceId::new(&self.instance_id).ok_or(StatusCode::BAD_REQUEST)?;
        if self.bridge_revision != bridge_revision {
            return Err(StatusCode::CONFLICT);
        }
        Ok((target, instance))
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct RunCommandRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    instance_id: String,
    bridge_revision: String,
    command_revision: String,
    name: String,
    arguments: String,
}

async fn list_commands(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    if !(state.capabilities.pi_commands && state.capabilities.pane_input) {
        return StatusCode::FORBIDDEN.into_response();
    }
    let result = async {
        let request = PiTargetRequest::read(request).await?;
        let (target, instance) = request.resolve(&state.snapshot.revision)?;
        list_pi_commands(&state.tmux, target, instance)
            .await
            .map_err(chat_error_status)
    }
    .await;
    match result {
        Ok(list) => ([(header::X_CONTENT_TYPE_OPTIONS, "nosniff")], Json(list)).into_response(),
        Err(status) => status.into_response(),
    }
}

async fn run_command(State(state): State<Arc<BridgeState>>, request: Request) -> StatusCode {
    if !(state.capabilities.pi_commands && state.capabilities.pane_input) {
        return StatusCode::FORBIDDEN;
    }
    let result = async {
        let body = read_json_body(request, CHAT_REQUEST_LIMIT).await?;
        let request: RunCommandRequest = parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
        let target = pane_target(
            &request.session_id,
            &request.generation,
            &request.window_id,
            &request.pane_id,
        )
        .ok_or(StatusCode::BAD_REQUEST)?;
        let instance = PiInstanceId::new(&request.instance_id).ok_or(StatusCode::BAD_REQUEST)?;
        let invocation =
            PiCommandInvocation::new(&request.command_revision, &request.name, &request.arguments)
                .ok_or(StatusCode::BAD_REQUEST)?;
        if request.bridge_revision != state.snapshot.revision {
            return Err(StatusCode::CONFLICT);
        }
        run_pi_command(&state.tmux, target, instance, invocation)
            .await
            .map_err(chat_error_status)
    }
    .await;
    result.map_or_else(|status| status, |()| StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct NavigateHistoryRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    instance_id: String,
    bridge_revision: String,
    revision: String,
    node_id: String,
    summarize: bool,
    operation_id: String,
}

fn pi_history_json(history: PiHistory) -> Value {
    let nodes: Vec<_> = history
        .nodes
        .into_iter()
        .map(|node| json!({"id": node.id, "parentId": node.parent_id, "label": node.label}))
        .collect();
    let mut body = json!({
        "revision": history.revision,
        "currentId": history.current_id,
        "nodes": nodes,
    });
    if let Some(navigation) = history.navigation {
        let state = match navigation.state {
            PiHistoryState::Pending => "pending",
            PiHistoryState::Succeeded => "succeeded",
            PiHistoryState::Cancelled => "cancelled",
            PiHistoryState::Uncertain => "uncertain",
        };
        body["navigation"] = json!({"id": navigation.id, "state": state});
    }
    body
}

async fn list_history(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    if !state.capabilities.pi_history {
        return StatusCode::FORBIDDEN.into_response();
    }
    let result = async {
        let request = PiTargetRequest::read(request).await?;
        let (target, instance) = request.resolve(&state.snapshot.revision)?;
        state
            .pi_history
            .list(target, instance)
            .await
            .map_err(chat_error_status)
    }
    .await;
    match result {
        Ok(history) => (
            [(header::X_CONTENT_TYPE_OPTIONS, "nosniff")],
            Json(pi_history_json(history)),
        )
            .into_response(),
        Err(status) => status.into_response(),
    }
}

async fn navigate_history(State(state): State<Arc<BridgeState>>, request: Request) -> StatusCode {
    if !(state.capabilities.pi_history && state.capabilities.pane_input) {
        return StatusCode::FORBIDDEN;
    }
    let result = async {
        let body = read_json_body(request, CHAT_REQUEST_LIMIT).await?;
        let request: NavigateHistoryRequest = parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
        let navigation = PiHistoryNavigation::new(
            &request.revision,
            &request.node_id,
            request.summarize,
            &request.operation_id,
        )
        .ok_or(StatusCode::BAD_REQUEST)?;
        let identity = PiTargetRequest {
            session_id: request.session_id,
            generation: request.generation,
            window_id: request.window_id,
            pane_id: request.pane_id,
            instance_id: request.instance_id,
            bridge_revision: request.bridge_revision,
        };
        let (target, instance) = identity.resolve(&state.snapshot.revision)?;
        navigate_pi_history(&state.tmux, target, instance, navigation)
            .await
            .map_err(chat_error_status)
    }
    .await;
    result.map_or_else(|status| status, |()| StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct SetModelSettingsRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    instance_id: String,
    bridge_revision: String,
    revision: String,
    change: ModelSettingsChangeRequest,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "lowercase", deny_unknown_fields)]
enum ModelSettingsChangeRequest {
    Model { provider: String, id: String },
    Effort { effort: String },
}

async fn read_model_settings(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    model_settings_response(request, &state, false).await
}

async fn set_model_settings(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    model_settings_response(request, &state, true).await
}

async fn model_settings_response(request: Request, state: &BridgeState, set: bool) -> Response {
    if !state.capabilities.pane_input {
        return StatusCode::FORBIDDEN.into_response();
    }
    let result = async {
        let (identity, change) = if set {
            let body = read_json_body(request, CHAT_REQUEST_LIMIT).await?;
            let request: SetModelSettingsRequest =
                parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
            let identity = PiTargetRequest {
                session_id: request.session_id,
                generation: request.generation,
                window_id: request.window_id,
                pane_id: request.pane_id,
                instance_id: request.instance_id,
                bridge_revision: request.bridge_revision,
            };
            (identity, Some((request.revision, request.change)))
        } else {
            (PiTargetRequest::read(request).await?, None)
        };
        let update = match &change {
            Some((revision, change)) => {
                let change = match change {
                    ModelSettingsChangeRequest::Model { provider, id } => {
                        PiModelChange::Model { provider, id }
                    }
                    ModelSettingsChangeRequest::Effort { effort } => {
                        PiModelChange::Effort { effort }
                    }
                };
                Some(PiModelUpdate::new(revision, change).ok_or(StatusCode::BAD_REQUEST)?)
            }
            None => None,
        };
        let (target, instance) = identity.resolve(&state.snapshot.revision)?;
        pi_model_settings(&state.tmux, target, instance, update)
            .await
            .map_err(chat_error_status)
    }
    .await;
    match result {
        Ok(settings) => (
            [(header::X_CONTENT_TYPE_OPTIONS, "nosniff")],
            Json(settings),
        )
            .into_response(),
        Err(status) => status.into_response(),
    }
}

async fn new_session(State(state): State<Arc<BridgeState>>, request: Request) -> StatusCode {
    if !(state.capabilities.pi_new_session && state.capabilities.pane_input) {
        return StatusCode::FORBIDDEN;
    }
    let result = async {
        let request = PiTargetRequest::read(request).await?;
        let (target, instance) = request.resolve(&state.snapshot.revision)?;
        new_pi_session(&state.tmux, target, instance)
            .await
            .map_err(chat_error_status)
    }
    .await;
    result.map_or_else(|status| status, |()| StatusCode::NO_CONTENT)
}

fn git_error_status(error: GitError) -> StatusCode {
    match error {
        GitError::Stale => StatusCode::CONFLICT,
        GitError::Unusable => StatusCode::UNPROCESSABLE_ENTITY,
        GitError::TooLarge => StatusCode::PAYLOAD_TOO_LARGE,
        GitError::Uncertain => StatusCode::SERVICE_UNAVAILABLE,
    }
}

async fn read_git_changes(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    let Some(slot) = &state.git_slot else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let result = async {
        let identity = PiTargetRequest::read(request).await?;
        let (pane, instance) = identity.resolve(&state.snapshot.revision)?;
        read_workspace_git_changes(&state.tmux, slot, pane, instance, &state.snapshot.revision)
            .await
            .map_err(git_error_status)
    }
    .await;
    match result {
        Ok(review) => ([(header::X_CONTENT_TYPE_OPTIONS, "nosniff")], Json(review)).into_response(),
        Err(status) => status.into_response(),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct CommitGitChangesRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    instance_id: String,
    bridge_revision: String,
    revision: String,
    paths: Vec<String>,
    message: String,
}

async fn commit_git_changes(State(state): State<Arc<BridgeState>>, request: Request) -> StatusCode {
    let Some(slot) = state.git_slot.clone() else {
        return StatusCode::NOT_FOUND;
    };
    let result = async {
        let body = read_json_body(request, 128 * 1024).await?;
        let request: CommitGitChangesRequest =
            parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
        if request.revision.len() != 64
            || !request
                .revision
                .bytes()
                .all(|byte| matches!(byte, b'0'..=b'9' | b'a'..=b'f'))
        {
            return Err(StatusCode::BAD_REQUEST);
        }
        let identity = PiTargetRequest {
            session_id: request.session_id,
            generation: request.generation,
            window_id: request.window_id,
            pane_id: request.pane_id,
            instance_id: request.instance_id,
            bridge_revision: request.bridge_revision,
        };
        let (pane, _) = identity.resolve(&state.snapshot.revision)?;
        let _ = DraftText::new(&request.message)
            .filter(|text| !text.is_blank())
            .ok_or(StatusCode::BAD_REQUEST)?;
        commit_workspace_git_changes(
            Arc::clone(&state.tmux),
            slot,
            GitCommit {
                pane,
                instance_id: identity.instance_id,
                bridge_revision: identity.bridge_revision,
                revision: request.revision,
                paths: request.paths,
                message: request.message,
            },
        )
        .await
        .map_err(git_error_status)
    }
    .await;
    result.map_or_else(|status| status, |()| StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct StopRunRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    instance_id: String,
    bridge_revision: String,
    stop_revision: String,
}

async fn stop_run(State(state): State<Arc<BridgeState>>, request: Request) -> StatusCode {
    if !state.capabilities.pane_input {
        return StatusCode::FORBIDDEN;
    }
    let result = async {
        let body = read_json_body(request, STOP_BODY_LIMIT).await?;
        let request: StopRunRequest = parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
        let target = pane_target(
            &request.session_id,
            &request.generation,
            &request.window_id,
            &request.pane_id,
        )
        .ok_or(StatusCode::BAD_REQUEST)?;
        let instance = PiInstanceId::new(&request.instance_id).ok_or(StatusCode::BAD_REQUEST)?;
        let stop_revision =
            StopRevision::new(&request.stop_revision).ok_or(StatusCode::BAD_REQUEST)?;
        if request.bridge_revision != state.snapshot.revision {
            return Err(StatusCode::CONFLICT);
        }
        stop_pi_run(&state.tmux, target, instance, stop_revision)
            .await
            .map_err(chat_error_status)
    }
    .await;
    result.map_or_else(|status| status, |()| StatusCode::NO_CONTENT)
}

async fn edit_draft(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    draft_response(request, &state, false).await
}

async fn send_draft(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    draft_response(request, &state, true).await
}

async fn draft_response(request: Request, state: &BridgeState, send: bool) -> Response {
    if !state.capabilities.pane_input {
        return StatusCode::FORBIDDEN.into_response();
    }
    let ack = !send
        && request
            .headers()
            .get(DRAFT_ACK)
            .is_some_and(|value| value == "1");
    match mutate_draft(request, &state.tmux, &state.snapshot.revision, send, ack).await {
        Ok(revision) => {
            let mut response = StatusCode::NO_CONTENT.into_response();
            if let Some(revision) = revision.filter(|_| ack) {
                response
                    .headers_mut()
                    .insert(DRAFT_ACK, header::HeaderValue::from_str(&revision).unwrap());
            }
            response
        }
        Err(status) => status.into_response(),
    }
}

async fn mutate_draft(
    request: Request,
    tmux: &Tmux,
    bridge_revision: &str,
    send: bool,
    ack: bool,
) -> Result<Option<String>, StatusCode> {
    let body = read_json_body(request, CHAT_REQUEST_LIMIT).await?;
    let request: DraftRequest = parse_object(&body).ok_or(StatusCode::BAD_REQUEST)?;
    let target = pane_target(
        &request.session_id,
        &request.generation,
        &request.window_id,
        &request.pane_id,
    )
    .ok_or(StatusCode::BAD_REQUEST)?;
    let expected = PiInstanceId::new(&request.instance_id).ok_or(StatusCode::BAD_REQUEST)?;
    let text = DraftText::new(&request.text).ok_or(StatusCode::BAD_REQUEST)?;
    if send && (text.is_blank() || PiInstanceId::new(&request.draft_revision).is_none()) {
        return Err(StatusCode::BAD_REQUEST);
    }
    if request.bridge_revision != bridge_revision {
        return Err(StatusCode::CONFLICT);
    }
    let result = if send {
        send_pi_draft(tmux, target, expected, &request.draft_revision, text)
            .await
            .map(|()| None)
    } else {
        edit_pi_draft(tmux, target, expected, &request.draft_revision, text, ack).await
    };
    result.map_err(chat_error_status)
}

fn chat_error_status(error: PiChatError) -> StatusCode {
    match error {
        PiChatError::Unsupported => StatusCode::NOT_FOUND,
        PiChatError::Exited => StatusCode::GONE,
        PiChatError::Conflict => StatusCode::CONFLICT,
        PiChatError::Uncertain => StatusCode::SERVICE_UNAVAILABLE,
    }
}

fn chat_response(snapshot: ChatSnapshot, input_enabled: bool) -> Response {
    #[derive(serde::Serialize)]
    #[serde(rename_all = "camelCase")]
    struct ChatResponse {
        #[serde(flatten)]
        snapshot: ChatSnapshot,
        input_enabled: bool,
    }
    (
        [(header::X_CONTENT_TYPE_OPTIONS, "nosniff")],
        Json(ChatResponse {
            snapshot,
            input_enabled,
        }),
    )
        .into_response()
}

fn parse_object<T: serde::de::DeserializeOwned>(body: &[u8]) -> Option<T> {
    if body.iter().find(|byte| !byte.is_ascii_whitespace()) != Some(&b'{') {
        return None;
    }
    serde_json::from_slice(body).ok()
}

fn input_command(body: &[u8]) -> Option<PaneInputCommand> {
    let request: SendInputRequest = parse_object(body)?;
    let target = pane_target(
        &request.session_id,
        &request.generation,
        &request.window_id,
        &request.pane_id,
    )?;
    let input = match request.input {
        InputRequest::Text(text) => PaneInput::Text(LiteralText::new(text)?),
        InputRequest::Command(text) => PaneInput::Command(LiteralText::new(text)?),
        InputRequest::Key(key) => PaneInput::Key(match key.as_str() {
            "enter" => PaneKey::Enter,
            "escape" => PaneKey::Escape,
            "up" => PaneKey::Up,
            "down" => PaneKey::Down,
            "left" => PaneKey::Left,
            "right" => PaneKey::Right,
            "backspace" => PaneKey::Backspace,
            "ctrl-c" => PaneKey::CtrlC,
            "ctrl-o" => PaneKey::CtrlO,
            _ => return None,
        }),
    };
    Some(PaneInputCommand { target, input })
}

fn pane_response(result: Result<String, StatusCode>) -> Response {
    let mut response = match result {
        Ok(text) => ([(header::X_CONTENT_TYPE_OPTIONS, "nosniff")], text).into_response(),
        Err(status) => status.into_response(),
    };
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store"),
    );
    response
}

#[cfg(test)]
mod tests {
    use super::*;

    const IDENTITY: &str = r#""sessionId":"$1","generation":"2-3","windowId":"@4","paneId":"%5""#;

    const INSTANCE: &str = "0123456789abcdef0123456789abcdef";

    fn chat_router(
        enable_pane_input: bool,
        enable_pi_commands: bool,
        enable_pi_new_session: bool,
    ) -> impl Service<Request, Response = Response, Error = Infallible> {
        ServiceBuilder::new()
            .layer(middleware::from_fn(wire_contract))
            .service(router(BridgeState::new(
                Snapshot {
                    revision: INSTANCE.into(),
                },
                Tmux::new(None),
                Capabilities {
                    pane_input: enable_pane_input,
                    pi_commands: enable_pi_commands,
                    pi_new_session: enable_pi_new_session,
                    ..Capabilities::default()
                },
                None,
            )))
    }

    fn command_post(path: &str, body: &str, content_type: &str) -> Request {
        Request::post(path)
            .header(header::CONTENT_TYPE, content_type)
            .header(header::CONTENT_LENGTH, body.len())
            .body(Body::from(body.to_owned()))
            .unwrap()
    }

    #[test]
    fn terminal_capability_does_not_displace_preexisting_snapshot_fields() {
        use crate::features::workspace::{Pane, Session};

        let snapshot = Snapshot {
            revision: INSTANCE.into(),
        };
        let disabled = Capabilities {
            pane_input: true,
            ..Capabilities::default()
        };
        let enabled = Capabilities {
            pane_input: true,
            terminal_input: true,
            ..Capabilities::default()
        };
        let session = |name| {
            Workspace::Ready(Session {
                target: Target {
                    session_id: 0,
                    server_pid: 1,
                    server_start: 2,
                },
                name: "work".into(),
                panes: vec![Pane {
                    window_id: "@0".into(),
                    pane_id: "%0".into(),
                    name: Some(name),
                    eligible: true,
                    folder: None,
                    working_directory: None,
                    activity: None,
                    unread: false,
                    mode: Some(PaneMode::Pi(INSTANCE.into())),
                    topic: None,
                }],
            })
        };
        let small = session("pi".into());
        let baseline = encode_snapshot(&snapshot, &disabled, &small);
        let mut advertised: Value =
            serde_json::from_str(&encode_snapshot(&snapshot, &enabled, &small)).unwrap();
        assert_eq!(
            advertised
                .as_object_mut()
                .unwrap()
                .remove("terminalInputEnabled"),
            Some(json!(true))
        );
        assert_eq!(
            advertised,
            serde_json::from_str::<Value>(&baseline).unwrap()
        );

        let full = session("p".repeat(SNAPSHOT_BODY_LIMIT - baseline.len() + "pi".len()));
        let baseline = encode_snapshot(&snapshot, &disabled, &full);
        assert_eq!(baseline.len(), SNAPSHOT_BODY_LIMIT);
        assert_eq!(encode_snapshot(&snapshot, &enabled, &full), baseline);
    }

    #[test]
    fn close_identity_does_not_displace_snapshot_metadata() {
        use crate::features::workspace::{Pane, Session};

        let snapshot = Snapshot {
            revision: INSTANCE.into(),
        };
        let capabilities = Capabilities {
            close_pane: true,
            ..Capabilities::default()
        };
        let workspace = |path| {
            Workspace::Ready(Session {
                target: Target {
                    session_id: 0,
                    server_pid: 1,
                    server_start: 2,
                },
                name: "work".into(),
                panes: vec![
                    Pane {
                        window_id: "@0".into(),
                        pane_id: "%0".into(),
                        name: None,
                        eligible: true,
                        folder: None,
                        working_directory: None,
                        activity: None,
                        unread: false,
                        mode: Some(PaneMode::Pi(INSTANCE.into())),
                        topic: Some("topic".into()),
                    },
                    Pane {
                        window_id: "@0".into(),
                        pane_id: "%1".into(),
                        name: None,
                        eligible: true,
                        folder: None,
                        working_directory: Some(path),
                        activity: None,
                        unread: false,
                        mode: Some(PaneMode::Terminal),
                        topic: None,
                    },
                ],
            })
        };
        let small = encode_snapshot(&snapshot, &capabilities, &workspace("/".into()));
        let mut baseline: Value = serde_json::from_str(&small).unwrap();
        let rows = "/workspace/session/panes";
        let pi = &mut baseline.pointer_mut(rows).unwrap()[0];
        assert_eq!(
            pi.as_object_mut().unwrap().remove("piInstanceId"),
            Some(json!(INSTANCE))
        );

        let full_path = format!(
            "/{}",
            "p".repeat(SNAPSHOT_BODY_LIMIT - baseline.to_string().len())
        );
        baseline.pointer_mut(rows).unwrap()[1]["workingDirectory"] = json!(full_path);
        let full = encode_snapshot(&snapshot, &capabilities, &workspace(full_path));
        assert_eq!(full.len(), SNAPSHOT_BODY_LIMIT);
        assert_eq!(serde_json::from_str::<Value>(&full).unwrap(), baseline);
    }

    #[tokio::test]
    async fn close_pane_requires_opt_in_and_current_strict_target() {
        let terminal = format!(
            r#"{{{IDENTITY},"bridgeRevision":"old","mode":"terminal","closesWindow":false}}"#
        );
        let pi = format!(
            r#"{{{IDENTITY},"bridgeRevision":"old","mode":"pi","instanceId":"{INSTANCE}","closesWindow":true}}"#
        );
        let null_instance = pi.replace(&format!(r#""{INSTANCE}""#), "null");
        let terminal_instance = pi.replace(r#""pi""#, r#""terminal""#);
        let missing_instance = pi.replace(&format!(r#","instanceId":"{INSTANCE}""#), "");
        let missing_shape = terminal.replace(r#","closesWindow":false"#, "");
        let unknown_mode = terminal.replace(r#""terminal""#, r#""shell""#);
        let tmp = tempfile::tempdir().unwrap();
        for (close_pane, body, expected) in [
            (false, terminal.as_str(), StatusCode::FORBIDDEN),
            (true, terminal.as_str(), StatusCode::CONFLICT),
            (true, pi.as_str(), StatusCode::CONFLICT),
            (true, null_instance.as_str(), StatusCode::BAD_REQUEST),
            (true, terminal_instance.as_str(), StatusCode::BAD_REQUEST),
            (true, missing_instance.as_str(), StatusCode::BAD_REQUEST),
            (true, missing_shape.as_str(), StatusCode::BAD_REQUEST),
            (true, unknown_mode.as_str(), StatusCode::BAD_REQUEST),
        ] {
            let mut app = router(BridgeState::new(
                Snapshot {
                    revision: INSTANCE.into(),
                },
                Tmux::new(Some(tmp.path().join("socket"))),
                Capabilities {
                    close_pane,
                    ..Capabilities::default()
                },
                None,
            ));
            let request = command_post(CLOSE_PANE_PATH, body, "application/json");
            assert_eq!(app.call(request).await.unwrap().status(), expected);
        }
    }

    #[tokio::test]
    async fn raw_input_requires_terminal_opt_in_not_pane_opt_in() {
        for (pane_input, terminal_input, expected) in [
            (false, false, StatusCode::FORBIDDEN),
            (true, false, StatusCode::FORBIDDEN),
            (false, true, StatusCode::BAD_REQUEST),
        ] {
            let mut app = router(BridgeState::new(
                Snapshot {
                    revision: INSTANCE.into(),
                },
                Tmux::new(None),
                Capabilities {
                    pane_input,
                    terminal_input,
                    ..Capabilities::default()
                },
                None,
            ));
            // Invalid target never reaches tmux, even with the route enabled.
            let request = command_post(
                SEND_INPUT_PATH,
                r#"{"input":{"command":"exit"}}"#,
                "application/json",
            );
            assert_eq!(app.call(request).await.unwrap().status(), expected);
        }
    }

    #[tokio::test]
    async fn git_routes_require_opt_in_and_reject_browser_requests() {
        let app = |enabled| {
            router(BridgeState::new(
                Snapshot {
                    revision: INSTANCE.into(),
                },
                Tmux::new(None),
                Capabilities {
                    git_changes: enabled,
                    ..Capabilities::default()
                },
                None,
            ))
        };
        for path in [READ_GIT_CHANGES_PATH, COMMIT_GIT_CHANGES_PATH] {
            let middleware = || ServiceBuilder::new().layer(middleware::from_fn(wire_contract));
            let mut off = middleware().service(app(false));
            let response = off
                .call(command_post(path, "{}", "application/json"))
                .await
                .unwrap();
            assert_eq!(response.status(), StatusCode::NOT_FOUND);
            assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
            let mut on = middleware().service(app(true));
            let mut request = command_post(path, "{}", "application/json");
            request.headers_mut().insert(
                header::ORIGIN,
                header::HeaderValue::from_static("http://example.test"),
            );
            assert_eq!(
                on.call(request).await.unwrap().status(),
                StatusCode::FORBIDDEN
            );
        }
    }

    #[tokio::test]
    async fn git_routes_share_a_permit_and_only_commit_keeps_it_after_disconnect() {
        use std::{fs, path::PathBuf, process::Command};

        struct TestTmux(PathBuf);
        impl TestTmux {
            fn command(&self) -> Command {
                let mut command = Command::new("tmux");
                command.arg("-S").arg(&self.0).args(["-f", "/dev/null"]);
                command.env_remove("TMUX").env_remove("TMUX_PANE");
                command
            }
        }
        impl Drop for TestTmux {
            fn drop(&mut self) {
                let _ = self.command().arg("kill-server").output();
            }
        }

        fn run(command: &mut Command) -> String {
            let output = command.output().unwrap();
            assert!(
                output.status.success(),
                "{command:?}: {}",
                String::from_utf8_lossy(&output.stderr)
            );
            String::from_utf8(output.stdout).unwrap()
        }

        async fn until(mut ready: impl FnMut() -> bool) {
            timeout(Duration::from_secs(5), async {
                while !ready() {
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
            })
            .await
            .expect("Git commit did not reach the expected state");
        }

        let tmp = tempfile::tempdir_in("/tmp").unwrap();
        let repo = tmp.path().join("repo");
        fs::create_dir(&repo).unwrap();
        let git = |args: &[&str]| {
            run(Command::new("git")
                .current_dir(&repo)
                .env("GIT_CONFIG_GLOBAL", "/dev/null")
                .env("GIT_CONFIG_NOSYSTEM", "1")
                .args(args))
        };
        git(&["init", "-qb", "main"]);
        for (key, value) in [
            ("user.name", "Glowkin Test"),
            ("user.email", "test@example.invalid"),
            ("commit.gpgSign", "false"),
            ("core.hooksPath", "/dev/null"),
            ("core.filesRefLockTimeout", "5000"),
        ] {
            git(&["config", key, value]);
        }
        fs::write(repo.join("file"), "initial\n").unwrap();
        git(&["add", "file"]);
        git(&["commit", "-qm", "Initial"]);
        fs::write(repo.join("file"), "reviewed\n").unwrap();

        let tmux = TestTmux(tmp.path().join("socket"));
        let format = "#{session_id} #{pid}-#{start_time} #{window_id} #{pane_id}";
        let ids = run(tmux.command().current_dir(&repo).args([
            "new-session",
            "-dP",
            "-F",
            format,
            "/bin/sleep 30",
        ]));
        let ids: Vec<_> = ids.split_whitespace().collect();
        run(tmux.command().args([
            "set-option",
            "-pt",
            ids[3],
            "@glowkin-chat",
            &format!("active:{INSTANCE}"),
        ]));
        let mut app = router(BridgeState::new(
            Snapshot {
                revision: INSTANCE.into(),
            },
            Tmux::new(Some(tmux.0.clone())),
            Capabilities {
                git_changes: true,
                ..Capabilities::default()
            },
            None,
        ));
        let review_body = json!({
            "sessionId": ids[0], "generation": ids[1], "windowId": ids[2], "paneId": ids[3],
            "instanceId": INSTANCE, "bridgeRevision": INSTANCE,
        });
        let review = || {
            command_post(
                READ_GIT_CHANGES_PATH,
                &review_body.to_string(),
                "application/json",
            )
        };
        let response = app.call(review()).await.unwrap();
        assert_eq!(response.status(), StatusCode::OK);
        assert_eq!(response.headers()[header::CONTENT_TYPE], "application/json");
        assert_eq!(
            response.headers()[header::X_CONTENT_TYPE_OPTIONS],
            "nosniff"
        );
        let bytes = to_bytes(response.into_body(), 4096).await.unwrap();
        let reviewed: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(reviewed["files"][0]["path"], "file");
        assert!(reviewed["files"][0]["diffLines"].is_array());
        let mut commit_body = review_body.clone();
        commit_body["revision"] = reviewed["revision"].clone();
        commit_body["paths"] = json!(["file"]);
        commit_body["message"] = json!("Reviewed");
        let commit = || {
            command_post(
                COMMIT_GIT_CHANGES_PATH,
                &commit_body.to_string(),
                "application/json",
            )
        };

        // Start a review without polling it to completion, then probe both routes.
        let mut pending = Box::pin(app.call(review()));
        tokio::select! {
            biased;
            response = &mut pending => panic!("review ended early: {}", response.unwrap().status()),
            () = std::future::ready(()) => (),
        }
        for request in [review(), commit()] {
            let response = app.call(request).await.unwrap();
            assert_eq!(response.status(), StatusCode::SERVICE_UNAVAILABLE);
        }
        drop(pending);
        assert_eq!(app.call(review()).await.unwrap().status(), StatusCode::OK);

        // Hold the ref lock to keep the real commit in progress until both probes finish.
        let ref_lock = repo.join(".git/refs/heads/main.lock");
        fs::write(&ref_lock, "").unwrap();
        let index_lock = repo.join(".git/index.lock");
        let mut pending = Box::pin(app.call(commit()));
        tokio::select! {
            response = &mut pending => panic!("commit ended early: {}", response.unwrap().status()),
            () = until(|| index_lock.exists()) => (),
        }
        drop(pending); // Disconnect: the response future is no longer polled.
        for request in [review(), commit()] {
            let response = timeout(Duration::from_secs(1), app.call(request))
                .await
                .unwrap()
                .unwrap();
            assert_eq!(response.status(), StatusCode::SERVICE_UNAVAILABLE);
        }

        fs::remove_file(ref_lock).unwrap();
        until(|| !index_lock.exists()).await;
        assert_eq!(git(&["show", "HEAD:file"]), "reviewed\n");
        assert_eq!(app.call(review()).await.unwrap().status(), StatusCode::OK);
    }

    #[tokio::test]
    async fn both_command_routes_require_both_flags() {
        for (pane_input, pi_commands, new_session) in [
            (false, false, false),
            (true, false, false),
            (false, true, false),
            (true, false, true),
        ] {
            let mut app = chat_router(pane_input, pi_commands, new_session);
            for path in [LIST_PI_COMMANDS_PATH, RUN_PI_COMMAND_PATH] {
                let request = command_post(path, "{}", "application/json");
                let response = app.call(request).await.unwrap();
                assert_eq!(response.status(), StatusCode::FORBIDDEN);
                assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
            }
        }
    }

    #[tokio::test]
    async fn validates_command_requests_before_accessing_the_target() {
        let mut app = chat_router(true, true, false);
        let stale = format!(r#"{IDENTITY},"instanceId":"{INSTANCE}","bridgeRevision":"stale""#);
        let run = format!(r#"{stale},"commandRevision":"{INSTANCE}","name":"skill:Review""#);
        let json = "application/json";
        let bad = StatusCode::BAD_REQUEST;
        let conflict = StatusCode::CONFLICT;
        let too_large = StatusCode::PAYLOAD_TOO_LARGE;
        for (path, fields, media, status) in [
            (LIST_PI_COMMANDS_PATH, stale.clone(), json, conflict),
            (LIST_PI_COMMANDS_PATH, stale.replace("%5", "%05"), json, bad),
            (
                LIST_PI_COMMANDS_PATH,
                stale.replace(INSTANCE, "bad-id"),
                json,
                bad,
            ),
            (
                LIST_PI_COMMANDS_PATH,
                format!(r#"{stale},"arguments":"""#),
                json,
                bad,
            ),
            (
                LIST_PI_COMMANDS_PATH,
                stale.clone(),
                "text/plain",
                StatusCode::UNSUPPORTED_MEDIA_TYPE,
            ),
            (
                LIST_PI_COMMANDS_PATH,
                format!("{stale}{}", " ".repeat(TARGET_BODY_LIMIT)),
                json,
                too_large,
            ),
            (
                RUN_PI_COMMAND_PATH,
                format!(r#"{run},"arguments":"""#),
                json,
                conflict,
            ),
            (
                RUN_PI_COMMAND_PATH,
                format!(r#"{run},"arguments":"{}""#, "😀".repeat(4096)),
                json,
                conflict,
            ),
            (
                RUN_PI_COMMAND_PATH,
                format!(r#"{run},"arguments":"{}""#, "😀".repeat(4097)),
                json,
                bad,
            ),
            (
                RUN_PI_COMMAND_PATH,
                format!(r#"{run},"arguments":"\r""#),
                json,
                bad,
            ),
            (RUN_PI_COMMAND_PATH, run.clone(), json, bad),
            (
                RUN_PI_COMMAND_PATH,
                format!(r#"{run},"arguments":null"#),
                json,
                bad,
            ),
            (
                RUN_PI_COMMAND_PATH,
                format!(r#"{run},"arguments":"","name":"Review""#),
                json,
                bad,
            ),
            (
                RUN_PI_COMMAND_PATH,
                format!(r#"{run},"arguments":"""#).replace("skill:Review", "/skill:Review"),
                json,
                bad,
            ),
            (
                RUN_PI_COMMAND_PATH,
                format!(r#"{stale},"commandRevision":"stale","name":"review","arguments":"""#),
                json,
                bad,
            ),
            (
                RUN_PI_COMMAND_PATH,
                format!(r#"{run},"arguments":"{}""#, "a".repeat(CHAT_REQUEST_LIMIT)),
                json,
                too_large,
            ),
        ] {
            let request = command_post(path, &format!("{{{fields}}}"), media);
            assert_eq!(app.call(request).await.unwrap().status(), status, "{path}");
        }
    }

    #[tokio::test]
    async fn routes_new_session_only_with_its_own_flag_and_pane_input() {
        let body = format!(r#"{{{IDENTITY},"instanceId":"{INSTANCE}","bridgeRevision":"stale"}}"#);
        for (pane_input, pi_commands, new_session, status) in [
            (false, false, false, StatusCode::FORBIDDEN),
            (true, false, false, StatusCode::FORBIDDEN),
            (true, true, false, StatusCode::FORBIDDEN),
            (false, true, true, StatusCode::FORBIDDEN),
            (true, false, true, StatusCode::CONFLICT),
            (true, true, true, StatusCode::CONFLICT),
        ] {
            let mut app = chat_router(pane_input, pi_commands, new_session);
            let request = command_post(NEW_PI_SESSION_PATH, &body, "application/json");
            let response = app.call(request).await.unwrap();
            assert_eq!(response.status(), status);
            assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
        }

        let mut app = chat_router(true, false, true);
        let response = app
            .call(
                Request::get(NEW_PI_SESSION_PATH)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::METHOD_NOT_ALLOWED);
        let request = command_post(
            &format!("{NEW_PI_SESSION_PATH}?x=1"),
            &body,
            "application/json",
        );
        assert_eq!(
            app.call(request).await.unwrap().status(),
            StatusCode::NOT_FOUND
        );
    }

    #[tokio::test]
    async fn new_session_preserves_strict_target_and_body_rules() {
        let mut app = chat_router(true, false, true);
        let body = format!(r#"{{{IDENTITY},"instanceId":"{INSTANCE}","bridgeRevision":"stale"}}"#);
        for invalid in [
            format!(r#"["$1","2-3","@4","%5","{INSTANCE}","stale"]"#),
            format!("{body} {{}}"),
            body.replace(r#","bridgeRevision":"stale""#, ""),
            body.replace(r#""stale""#, "42"),
            body.replace('}', r#","text":""}"#),
            body.replace('}', r#","paneId":"%5"}"#),
            body.replace("%5", "%05"),
            body.replace(INSTANCE, &INSTANCE.to_uppercase()),
        ] {
            let request = command_post(NEW_PI_SESSION_PATH, &invalid, "application/json");
            assert_eq!(
                app.call(request).await.unwrap().status(),
                StatusCode::BAD_REQUEST,
                "{invalid}"
            );
        }

        let exact_limit = format!("{body}{}", " ".repeat(TARGET_BODY_LIMIT - body.len()));
        let over_limit = format!("{exact_limit} ");
        for (payload, media, status) in [
            (&exact_limit, "application/json", StatusCode::CONFLICT),
            (
                &over_limit,
                "application/json",
                StatusCode::PAYLOAD_TOO_LARGE,
            ),
            (&body, "text/plain", StatusCode::UNSUPPORTED_MEDIA_TYPE),
        ] {
            let request = command_post(NEW_PI_SESSION_PATH, payload, media);
            assert_eq!(app.call(request).await.unwrap().status(), status);
        }

        let mut request = command_post(NEW_PI_SESSION_PATH, &body, "application/json");
        request.headers_mut().insert(
            header::ORIGIN,
            header::HeaderValue::from_static("https://example.test"),
        );
        assert_eq!(
            app.call(request).await.unwrap().status(),
            StatusCode::FORBIDDEN
        );

        let mut request = command_post(NEW_PI_SESSION_PATH, &body, "application/json");
        request.headers_mut().remove(header::CONTENT_LENGTH);
        assert_eq!(
            app.call(request).await.unwrap().status(),
            StatusCode::BAD_REQUEST
        );
    }

    #[tokio::test]
    async fn stop_run_enforces_pane_input_and_strict_mutation_requests() {
        let stop = "fedcba9876543210fedcba9876543210";
        let fields = format!(r#"{IDENTITY},"instanceId":"{INSTANCE}","bridgeRevision":"stale""#);
        let body = format!(r#"{{{fields},"stopRevision":"{stop}"}}"#);
        let mut disabled = chat_router(false, true, true);
        let response = disabled
            .call(command_post(STOP_PI_RUN_PATH, &body, "application/json"))
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::FORBIDDEN);
        assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");

        let mut enabled = chat_router(true, false, false);
        let at_limit = format!("{body}{}", " ".repeat(STOP_BODY_LIMIT - body.len()));
        for (payload, media, status) in [
            (at_limit.clone(), "application/json", StatusCode::CONFLICT),
            (
                format!("{at_limit} "),
                "application/json",
                StatusCode::PAYLOAD_TOO_LARGE,
            ),
            (
                body.clone(),
                "text/plain",
                StatusCode::UNSUPPORTED_MEDIA_TYPE,
            ),
        ] {
            let request = command_post(STOP_PI_RUN_PATH, &payload, media);
            let response = enabled.call(request).await.unwrap();
            assert_eq!(response.status(), status);
            assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
        }
        for invalid in [
            format!("{{{fields}}}"),
            format!(r#"{{{fields},"stopRevision":null}}"#),
            format!(r#"{{{fields},"stopRevision":"{stop}","stopRevision":"{stop}"}}"#),
            format!(r#"{{{fields},"stopRevision":"{stop}","text":""}}"#),
            body.replace(stop, "short"),
            body.replace(stop, &stop.to_uppercase()),
            body.replace(INSTANCE, "bad-instance"),
            body.replace("%5", "%05"),
            body.replace(r#""stale""#, "42"),
        ] {
            let request = command_post(STOP_PI_RUN_PATH, &invalid, "application/json");
            assert_eq!(
                enabled.call(request).await.unwrap().status(),
                StatusCode::BAD_REQUEST,
                "{invalid}"
            );
        }
        for browser_header in ["origin", "referer", "sec-fetch-site"] {
            let mut request = command_post(STOP_PI_RUN_PATH, &body, "application/json");
            request
                .headers_mut()
                .insert(browser_header, header::HeaderValue::from_static("test"));
            assert_eq!(
                enabled.call(request).await.unwrap().status(),
                StatusCode::FORBIDDEN
            );
        }
    }

    fn parse_input(input: &str) -> Option<PaneInputCommand> {
        input_command(format!(r#"{{{IDENTITY},"input":{input}}}"#).as_bytes())
    }

    #[tokio::test]
    async fn chat_read_response_adds_input_flag_without_a_local_status() {
        let body = json!({
            "instanceId": "0123456789abcdef0123456789abcdef", "draftRevision": "1", "draft": "π",
            "messages": [], "subagents": null, "activity": "idle", "queued": false,
        });
        let mut with_activity = body.clone();
        with_activity["work"] = json!({"subagents": []});
        with_activity["messages"] = json!([
            {"id":"1","role":"assistant","text":"","outcome":"limit"},
        ]);
        for body in [body, with_activity] {
            let snapshot = serde_json::from_value(body.clone()).unwrap();
            let response = chat_response(snapshot, false);
            assert_eq!(response.status(), StatusCode::OK);
            let bytes = to_bytes(response.into_body(), 1024).await.unwrap();
            let actual: Value = serde_json::from_slice(&bytes).unwrap();
            let mut expected = body;
            expected["inputEnabled"] = json!(false);
            assert_eq!(actual, expected);
        }
    }

    #[test]
    fn maps_identity_and_preserves_literal_text() {
        let command = parse_input(r#"{"text":" π -- ; Enter "}"#).unwrap();
        assert_eq!(command.target.session.session_id, 1);
        assert_eq!(command.target.session.server_pid, 2);
        assert_eq!(command.target.session.server_start, 3);
        assert_eq!(command.target.window_id, 4);
        assert_eq!(command.target.pane_id, 5);
        let PaneInput::Text(text) = command.input else {
            panic!("expected literal text");
        };
        assert_eq!(text.as_str(), " π -- ; Enter ");
    }

    #[test]
    fn maps_command_without_interpreting_or_trimming_text() {
        let input = parse_input(r#"{"command":" π -- ; Enter "}"#)
            .unwrap()
            .input;
        let PaneInput::Command(text) = input else {
            panic!("expected command input");
        };
        assert_eq!(text.as_str(), " π -- ; Enter ");
    }

    #[test]
    fn maps_exact_key_names() {
        for name in [
            "enter",
            "escape",
            "up",
            "down",
            "left",
            "right",
            "backspace",
            "ctrl-c",
            "ctrl-o",
        ] {
            let command = parse_input(&format!(r#"{{"key":"{name}"}}"#)).unwrap();
            assert!(matches!(
                (name, command.input),
                ("enter", PaneInput::Key(PaneKey::Enter))
                    | ("escape", PaneInput::Key(PaneKey::Escape))
                    | ("up", PaneInput::Key(PaneKey::Up))
                    | ("down", PaneInput::Key(PaneKey::Down))
                    | ("left", PaneInput::Key(PaneKey::Left))
                    | ("right", PaneInput::Key(PaneKey::Right))
                    | ("backspace", PaneInput::Key(PaneKey::Backspace))
                    | ("ctrl-c", PaneInput::Key(PaneKey::CtrlC))
                    | ("ctrl-o", PaneInput::Key(PaneKey::CtrlO))
            ));
        }
    }

    #[test]
    fn rejects_invalid_input_payloads() {
        for input in [
            r#"{}"#,
            r#"null"#,
            r#""enter""#,
            r#"{"text":null}"#,
            r#"{"text":true}"#,
            r#"{"text":""}"#,
            r#"{"text":"line\nend"}"#,
            r#"{"text":"\u001b[A"}"#,
            r#"{"command":null}"#,
            r#"{"command":""}"#,
            r#"{"command":"line\nend"}"#,
            r#"{"command":"x","key":"enter"}"#,
            r#"{"key":null}"#,
            r#"{"key":{"enter":null}}"#,
            r#"{"key":"Enter"}"#,
            r#"{"key":"ctrl+o"}"#,
            r#"{"key":"ctrl_c"}"#,
            r#"{"key":"C-c"}"#,
            r#"{"Key":"enter"}"#,
            r#"{"key":"enter","text":"x"}"#,
            r#"{"key":"enter","key":"escape"}"#,
            r#"{"key":"enter","extra":true}"#,
        ] {
            assert!(parse_input(input).is_none(), "accepted {input}");
        }
    }

    #[test]
    fn rejects_invalid_request_objects() {
        for body in [
            format!(r#"{{{IDENTITY}}}"#),
            format!(r#"{{{IDENTITY},"input":{{"text":"x"}},"input":{{"key":"enter"}}}}"#),
            format!(r#"{{{IDENTITY},"input":{{"key":"enter"}},"paneId":"%6"}}"#),
            format!(r#"{{{IDENTITY},"input":{{"key":"enter"}},"extra":true}}"#),
            format!(r#"{{{IDENTITY},"input":{{"key":"enter"}}}} {{}}"#),
            r#"["$1","2-3","@4","%5",{"key":"enter"}]"#.to_owned(),
            r#"{"sessionId":"$1","generation":"2-3","windowId":"@4","input":{"key":"enter"}}"#.to_owned(),
            r#"{"sessionId":"$1","generation":"2-3","windowId":"@4","paneId":"%05","input":{"key":"enter"}}"#.to_owned(),
        ] {
            assert!(input_command(body.as_bytes()).is_none(), "accepted {body}");
        }
    }
}
