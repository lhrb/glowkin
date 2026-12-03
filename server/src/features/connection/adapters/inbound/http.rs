use std::{convert::Infallible, io, sync::Arc, time::Duration};

use futures_util::stream;
use http_body_util::{BodyExt, Full, Limited, StreamBody, combinators::UnsyncBoxBody};
use hyper::{
    Method, Request, Response, StatusCode,
    body::{Bytes, Frame, Incoming},
    header,
    server::conn::http1,
    service::service_fn,
};
use hyper_util::rt::{TokioIo, TokioTimer};
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::{
    net::TcpListener,
    sync::{Notify, Semaphore},
    time::timeout,
};

use super::domain::Snapshot;
use crate::features::workspace::{
    CHAT_REQUEST_LIMIT, ChatSnapshot, DraftText, InputError, LiteralText, OpenError, PaneActivity,
    PaneInput, PaneInputCommand, PaneKey, PaneTarget, PiChatError, PiInstanceId, ReadError, Target,
    Tmux, UnreadToken, Workspace, edit_pi_draft, read_pi_chat, send_pi_draft, stream_pi_draft,
};

const SNAPSHOT_PATH: &str = "/v1/connection/snapshot";
const START_AGENT_PATH: &str = "/v1/workspace/start-agent";
const OPEN_PATH: &str = "/v1/workspace/open-shell";
const READ_PATH: &str = "/v1/workspace/read-pane";
const SEND_INPUT_PATH: &str = "/v1/workspace/send-input";
const READ_PI_CHAT_PATH: &str = "/v1/workspace/read-pi-chat";
const ACK_PI_UNREAD_PATH: &str = "/v1/workspace/ack-pi-unread";
const EDIT_PI_DRAFT_PATH: &str = "/v1/workspace/edit-pi-draft";
const SEND_PI_DRAFT_PATH: &str = "/v1/workspace/send-pi-draft";
const STREAM_PI_DRAFT_PATH: &str = "/v1/workspace/stream-pi-draft";
const DRAFT_ACK: &str = "x-glowkin-draft-revision";
const CHAT_DETAILS: &str = "x-glowkin-chat-details";
const CHAT_UNREAD: &str = "x-glowkin-pi-unread";
const NDJSON: &str = "application/x-ndjson";
type ResponseBody = UnsyncBoxBody<Bytes, Infallible>;

const SNAPSHOT_BODY_LIMIT: usize = 65536;
const TARGET_BODY_LIMIT: usize = 256;
const INPUT_BODY_LIMIT: usize = 2048;

pub(super) async fn serve(
    listener: TcpListener,
    snapshot: Snapshot,
    enable_pane_input: bool,
    enable_start_agent: bool,
    tmux: Tmux,
) -> io::Result<()> {
    let snapshot = Arc::new(snapshot);
    let tmux = Arc::new(tmux);
    let mut http = http1::Builder::new();
    http.keep_alive(false)
        .timer(TokioTimer::new())
        .header_read_timeout(Duration::from_secs(5));

    let draft_slots = Arc::new(Semaphore::new(8));
    loop {
        let (stream, _) = listener.accept().await?;
        let snapshot = Arc::clone(&snapshot);
        let tmux = Arc::clone(&tmux);
        let slots = Arc::clone(&draft_slots);
        let streaming = Arc::new(Notify::new());
        let started = Arc::clone(&streaming);
        let service = service_fn(move |request: Request<Incoming>| {
            let slots = Arc::clone(&slots);
            let started = Arc::clone(&started);
            let snapshot = Arc::clone(&snapshot);
            let tmux = Arc::clone(&tmux);
            async move {
                if request.method() == Method::POST
                    && request
                        .uri()
                        .path_and_query()
                        .is_some_and(|p| p.as_str() == STREAM_PI_DRAFT_PATH)
                {
                    return Ok::<_, Infallible>(
                        draft_stream(
                            request,
                            &tmux,
                            &snapshot.revision,
                            enable_pane_input,
                            slots,
                            started,
                        )
                        .await,
                    );
                }
                Ok(respond(
                    request,
                    &snapshot,
                    &tmux,
                    enable_pane_input,
                    enable_start_agent,
                )
                .await
                .map(BodyExt::boxed_unsync))
            }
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

async fn respond(
    request: Request<Incoming>,
    snapshot: &Snapshot,
    tmux: &Tmux,
    enable_pane_input: bool,
    enable_start_agent: bool,
) -> Response<Full<Bytes>> {
    let is_chat = matches!(
        request.uri().path(),
        READ_PI_CHAT_PATH
            | ACK_PI_UNREAD_PATH
            | EDIT_PI_DRAFT_PATH
            | SEND_PI_DRAFT_PATH
            | STREAM_PI_DRAFT_PATH
    );
    let mut response = dispatch(
        request,
        snapshot,
        tmux,
        enable_pane_input,
        enable_start_agent,
    )
    .await;
    if is_chat {
        response.headers_mut().insert(
            header::CACHE_CONTROL,
            header::HeaderValue::from_static("no-store"),
        );
    }
    response
}

async fn dispatch(
    request: Request<Incoming>,
    snapshot: &Snapshot,
    tmux: &Tmux,
    enable_pane_input: bool,
    enable_start_agent: bool,
) -> Response<Full<Bytes>> {
    let method = request.method();
    if !matches!(
        *method,
        Method::GET | Method::POST | Method::PUT | Method::PATCH | Method::DELETE
    ) {
        return empty(StatusCode::NOT_IMPLEMENTED);
    }

    // Match the path and query together so query strings are rejected too.
    let path = request.uri().path_and_query().map(|target| target.as_str());
    let allowed = match path {
        Some(SNAPSHOT_PATH) => Method::GET,
        Some(
            START_AGENT_PATH | OPEN_PATH | READ_PATH | SEND_INPUT_PATH | READ_PI_CHAT_PATH
            | ACK_PI_UNREAD_PATH | EDIT_PI_DRAFT_PATH | SEND_PI_DRAFT_PATH | STREAM_PI_DRAFT_PATH,
        ) => Method::POST,
        _ => return empty(StatusCode::NOT_FOUND),
    };
    if *method != allowed {
        let mut response = empty(StatusCode::METHOD_NOT_ALLOWED);
        response.headers_mut().insert(
            header::ALLOW,
            header::HeaderValue::from_str(allowed.as_str()).unwrap(),
        );
        return response;
    }

    match path {
        Some(START_AGENT_PATH) => {
            if !enable_start_agent {
                return empty(StatusCode::FORBIDDEN);
            }
            return empty(start_agent(request, tmux).await);
        }
        Some(OPEN_PATH) => return empty(open_shell(request, tmux).await),
        Some(READ_PATH) => return pane_response(read_pane(request, tmux).await),
        Some(READ_PI_CHAT_PATH) => {
            let (snapshot, unread) = match read_chat(request, tmux).await {
                Ok(result) => result,
                Err(status) => return empty(status),
            };
            let mut response = chat_response(Ok(snapshot), enable_pane_input);
            if let Some(token) = unread {
                response
                    .headers_mut()
                    .insert(CHAT_UNREAD, header::HeaderValue::from_str(&token).unwrap());
            }
            return response;
        }
        Some(ACK_PI_UNREAD_PATH) => {
            return empty(ack_unread(request, tmux, &snapshot.revision).await);
        }
        Some(EDIT_PI_DRAFT_PATH | SEND_PI_DRAFT_PATH) => {
            if !enable_pane_input {
                return empty(StatusCode::FORBIDDEN);
            }
            let send = path == Some(SEND_PI_DRAFT_PATH);
            let ack = !send
                && request
                    .headers()
                    .get(DRAFT_ACK)
                    .is_some_and(|value| value == "1");
            return match mutate_draft(request, tmux, &snapshot.revision, send, ack).await {
                Ok(revision) => {
                    let mut response = empty(StatusCode::NO_CONTENT);
                    if let Some(revision) = revision.filter(|_| ack) {
                        response
                            .headers_mut()
                            .insert(DRAFT_ACK, header::HeaderValue::from_str(&revision).unwrap());
                    }
                    response
                }
                Err(status) => empty(status),
            };
        }
        Some(SEND_INPUT_PATH) => {
            if !enable_pane_input {
                return empty(StatusCode::FORBIDDEN);
            }
            return empty(send_input(request, tmux).await);
        }
        _ => (),
    }

    let workspace = tmux.inventory().await;
    let mut body = json!({
        "protocolVersion": 1,
        "revision": snapshot.revision,
        "workspace": workspace_json(&workspace, true),
    });
    let mut encoded = body.to_string();
    if encoded.len() > SNAPSHOT_BODY_LIMIT {
        body["workspace"] = workspace_json(&workspace, false);
        encoded = body.to_string();
        if encoded.len() > SNAPSHOT_BODY_LIMIT {
            body["workspace"] = workspace_json(&Workspace::Unavailable, false);
            encoded = body.to_string();
        }
    }
    // Fit the advertisement only after choosing the same inventory older clients received.
    body["paneInputEnabled"] = json!(enable_pane_input);
    let advertised = body.to_string();
    if advertised.len() <= SNAPSHOT_BODY_LIMIT {
        encoded = advertised;
    } else {
        body.as_object_mut().unwrap().remove("paneInputEnabled");
    }
    // Folder data may use only the budget left after the baseline response.
    if let Workspace::Ready(session) = &workspace
        && session.windows.iter().any(|window| window.folder.is_some())
        && let Some(entries) = body
            .pointer_mut("/workspace/session/windows")
            .and_then(Value::as_array_mut)
    {
        for (entry, window) in entries.iter_mut().zip(&session.windows) {
            if let Some(folder) = &window.folder {
                entry["folder"] = json!({"key": folder.key, "name": folder.name});
            }
        }
        let with_folders = body.to_string();
        if with_folders.len() <= SNAPSHOT_BODY_LIMIT {
            encoded = with_folders;
        } else {
            for entry in body["workspace"]["session"]["windows"]
                .as_array_mut()
                .unwrap()
            {
                entry.as_object_mut().unwrap().remove("folder");
            }
        }
    }
    // Activity cannot displace any previously supported metadata or imply a pane target.
    if let Workspace::Ready(session) = &workspace
        && session
            .windows
            .iter()
            .any(|window| window.activity.is_some())
        && let Some(entries) = body
            .pointer_mut("/workspace/session/windows")
            .and_then(Value::as_array_mut)
    {
        let mut added = false;
        for (entry, window) in entries.iter_mut().zip(&session.windows) {
            if let Some(activity) = window.activity.filter(|_| entry.get("paneId").is_some()) {
                entry["activity"] = json!(match activity {
                    PaneActivity::Busy => "busy",
                    PaneActivity::Idle => "idle",
                    PaneActivity::Done => "done",
                    PaneActivity::NeedsInput => "needs_input",
                    PaneActivity::Permission => "permission",
                });
                added = true;
            }
        }
        if added {
            let with_activity = body.to_string();
            if with_activity.len() <= SNAPSHOT_BODY_LIMIT {
                encoded = with_activity;
            } else {
                for entry in body["workspace"]["session"]["windows"].as_array_mut().unwrap() {
                    entry.as_object_mut().unwrap().remove("activity");
                }
            }
        }
    }
    // Unread is window-level and never takes space from existing fields.
    if let Workspace::Ready(session) = &workspace
        && session.windows.iter().any(|window| window.unread)
        && let Some(entries) = body
            .pointer_mut("/workspace/session/windows")
            .and_then(Value::as_array_mut)
    {
        for (entry, window) in entries.iter_mut().zip(&session.windows) {
            if window.unread {
                entry["unread"] = json!(true);
            }
        }
        let with_unread = body.to_string();
        if with_unread.len() <= SNAPSHOT_BODY_LIMIT {
            encoded = with_unread;
        }
    }
    let mut response = Response::new(Full::new(Bytes::from(encoded)));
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

fn workspace_json(workspace: &Workspace, with_panes: bool) -> Value {
    match workspace {
        Workspace::Ready(session) => {
            let windows: Vec<_> = session
                .windows
                .iter()
                .map(|window| {
                    let mut entry = json!({"id": window.id, "name": window.name});
                    if with_panes && let Some(pane_id) = &window.pane_id {
                        entry["paneId"] = json!(pane_id);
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
                "generation": format!("{server_pid}-{server_start}"), "windows": windows,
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
struct PaneRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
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

async fn read_target<T: serde::de::DeserializeOwned>(
    request: Request<Incoming>,
) -> Result<T, StatusCode> {
    let body = read_json_body(request, TARGET_BODY_LIMIT).await?;
    serde_json::from_slice(&body).map_err(|_| StatusCode::BAD_REQUEST)
}

async fn read_json_body(
    request: Request<Incoming>,
    body_limit: usize,
) -> Result<Bytes, StatusCode> {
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
        Limited::new(request.into_body(), body_limit).collect(),
    )
    .await
    {
        Ok(Ok(body)) => body.to_bytes(),
        Ok(Err(_)) => return Err(StatusCode::BAD_REQUEST),
        Err(_) => return Err(StatusCode::REQUEST_TIMEOUT),
    };
    if body.len() != length {
        return Err(StatusCode::BAD_REQUEST);
    }
    Ok(body)
}

async fn open_shell(request: Request<Incoming>, tmux: &Tmux) -> StatusCode {
    let request: OpenRequest = match read_target(request).await {
        Ok(request) => request,
        Err(status) => return status,
    };
    let Some(target) = session_target(&request.session_id, &request.generation) else {
        return StatusCode::BAD_REQUEST;
    };
    match tmux.open_shell(target).await {
        Ok(()) => StatusCode::NO_CONTENT,
        Err(OpenError::Unavailable) => StatusCode::CONFLICT,
        Err(OpenError::Uncertain) => StatusCode::SERVICE_UNAVAILABLE,
    }
}

async fn start_agent(request: Request<Incoming>, tmux: &Tmux) -> StatusCode {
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
        tmux.start_agent(target).await.map_err(|error| match error {
            OpenError::Unavailable => StatusCode::CONFLICT,
            OpenError::Uncertain => StatusCode::SERVICE_UNAVAILABLE,
        })
    }
    .await;
    result.map_or_else(|status| status, |()| StatusCode::NO_CONTENT)
}

async fn read_pane(request: Request<Incoming>, tmux: &Tmux) -> Result<String, StatusCode> {
    let request: PaneRequest = read_target(request).await?;
    let target = pane_target(
        &request.session_id,
        &request.generation,
        &request.window_id,
        &request.pane_id,
    )
    .ok_or(StatusCode::BAD_REQUEST)?;
    tmux.read_pane(target).await.map_err(|error| match error {
        ReadError::TargetUnavailable => StatusCode::CONFLICT,
        ReadError::CaptureFailed => StatusCode::SERVICE_UNAVAILABLE,
    })
}

async fn send_input(request: Request<Incoming>, tmux: &Tmux) -> StatusCode {
    let body = match read_json_body(request, INPUT_BODY_LIMIT).await {
        Ok(body) => body,
        Err(status) => return status,
    };
    let Some(command) = input_command(&body) else {
        return StatusCode::BAD_REQUEST;
    };
    match tmux.send_input(command).await {
        Ok(()) => StatusCode::NO_CONTENT,
        Err(InputError::Rejected) => StatusCode::CONFLICT,
        Err(InputError::Uncertain) => StatusCode::SERVICE_UNAVAILABLE,
    }
}

async fn read_chat(
    request: Request<Incoming>,
    tmux: &Tmux,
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
    read_pi_chat(tmux, target, expected, include_details, opening)
        .await
        .map_err(chat_error_status)
}

async fn ack_unread(request: Request<Incoming>, tmux: &Tmux, bridge_revision: &str) -> StatusCode {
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
        if request.bridge_revision != bridge_revision {
            return Err(StatusCode::CONFLICT);
        }
        tmux.acknowledge_unread(target, instance, token)
            .await
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)
    }
    .await;
    result.map_or_else(|status| status, |()| StatusCode::NO_CONTENT)
}

async fn draft_stream(
    request: Request<Incoming>,
    tmux: &Tmux,
    bridge_revision: &str,
    input_enabled: bool,
    slots: Arc<Semaphore>,
    started: Arc<Notify>,
) -> Response<ResponseBody> {
    let opened = async {
        let request: StreamDraftRequest = read_target(request).await?;
        let target = pane_target(
            &request.session_id,
            &request.generation,
            &request.window_id,
            &request.pane_id,
        )
        .ok_or(StatusCode::BAD_REQUEST)?;
        let instance = PiInstanceId::new(&request.instance_id).ok_or(StatusCode::BAD_REQUEST)?;
        if request.bridge_revision != bridge_revision {
            return Err(StatusCode::CONFLICT);
        }
        let slot = slots
            .try_acquire_owned()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let mut stream = stream_pi_draft(tmux, target, instance)
            .await
            .map_err(chat_error_status)?;
        let first = stream.next(true).await.map_err(chat_error_status)?;
        Ok((stream, Some(first), slot))
    }
    .await;
    let mut response = match opened {
        Err(status) => empty(status).map(BodyExt::boxed_unsync),
        Ok(state) => {
            started.notify_one();
            let body = stream::unfold(state, move |(mut stream, first, slot)| async move {
                let mut frame = match first {
                    Some(first) => first,
                    None => stream.next(false).await.ok()?,
                };
                frame.editable &= input_enabled;
                frame.sendable &= input_enabled;
                let mut line = serde_json::to_vec(&frame).ok()?;
                line.push(b'\n');
                Some((Ok(Frame::data(Bytes::from(line))), (stream, None, slot)))
            });
            let mut response = Response::new(StreamBody::new(body).boxed_unsync());
            response.headers_mut().insert(
                header::CONTENT_TYPE,
                header::HeaderValue::from_static(NDJSON),
            );
            response.headers_mut().insert(
                header::X_CONTENT_TYPE_OPTIONS,
                header::HeaderValue::from_static("nosniff"),
            );
            response
        }
    };
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store"),
    );
    response
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct StreamDraftRequest {
    session_id: String,
    generation: String,
    window_id: String,
    pane_id: String,
    instance_id: String,
    bridge_revision: String,
}

async fn mutate_draft(
    request: Request<Incoming>,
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

fn chat_response(
    result: Result<ChatSnapshot, StatusCode>,
    input_enabled: bool,
) -> Response<Full<Bytes>> {
    let snapshot = match result {
        Ok(snapshot) => snapshot,
        Err(status) => return empty(status),
    };
    #[derive(serde::Serialize)]
    #[serde(rename_all = "camelCase")]
    struct ChatResponse {
        #[serde(flatten)]
        snapshot: ChatSnapshot,
        input_enabled: bool,
    }
    let body = serde_json::to_vec(&ChatResponse {
        snapshot,
        input_enabled,
    })
    .unwrap();
    let mut response = Response::new(Full::new(Bytes::from(body)));
    response.headers_mut().insert(
        header::CONTENT_TYPE,
        header::HeaderValue::from_static("application/json"),
    );
    response.headers_mut().insert(
        header::X_CONTENT_TYPE_OPTIONS,
        header::HeaderValue::from_static("nosniff"),
    );
    response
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
        InputRequest::Key(key) => PaneInput::Key(match key.as_str() {
            "enter" => PaneKey::Enter,
            "escape" => PaneKey::Escape,
            "up" => PaneKey::Up,
            "down" => PaneKey::Down,
            "left" => PaneKey::Left,
            "right" => PaneKey::Right,
            "backspace" => PaneKey::Backspace,
            "ctrl-o" => PaneKey::CtrlO,
            _ => return None,
        }),
    };
    Some(PaneInputCommand { target, input })
}

fn pane_response(result: Result<String, StatusCode>) -> Response<Full<Bytes>> {
    let mut response = match result {
        Ok(text) => {
            let mut response = Response::new(Full::new(Bytes::from(text)));
            response.headers_mut().insert(
                header::CONTENT_TYPE,
                header::HeaderValue::from_static("text/plain; charset=utf-8"),
            );
            response.headers_mut().insert(
                header::X_CONTENT_TYPE_OPTIONS,
                header::HeaderValue::from_static("nosniff"),
            );
            response
        }
        Err(status) => empty(status),
    };
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store"),
    );
    response
}

fn empty(status: StatusCode) -> Response<Full<Bytes>> {
    let mut response = Response::new(Full::default());
    *response.status_mut() = status;
    response
}

#[cfg(test)]
mod tests {
    use super::*;

    const IDENTITY: &str = r#""sessionId":"$1","generation":"2-3","windowId":"@4","paneId":"%5""#;

    fn parse_input(input: &str) -> Option<PaneInputCommand> {
        input_command(format!(r#"{{{IDENTITY},"input":{input}}}"#).as_bytes())
    }

    #[tokio::test]
    async fn chat_read_response_adds_input_flag_without_a_local_status() {
        let body = json!({
            "instanceId": "0123456789abcdef0123456789abcdef", "draftRevision": "1", "draft": "π",
            "messages": [], "subagents": null, "activity": "idle", "queued": false,
        });
        let snapshot = serde_json::from_value(body.clone()).unwrap();
        let response = chat_response(Ok(snapshot), false);
        assert_eq!(response.status(), StatusCode::OK);
        let bytes = response.into_body().collect().await.unwrap().to_bytes();
        let actual: Value = serde_json::from_slice(&bytes).unwrap();
        let mut expected = body;
        expected["inputEnabled"] = json!(false);
        assert_eq!(actual, expected);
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
    fn maps_exact_key_names() {
        for name in [
            "enter",
            "escape",
            "up",
            "down",
            "left",
            "right",
            "backspace",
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
            r#"{"key":null}"#,
            r#"{"key":{"enter":null}}"#,
            r#"{"key":"Enter"}"#,
            r#"{"key":"ctrl+o"}"#,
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
