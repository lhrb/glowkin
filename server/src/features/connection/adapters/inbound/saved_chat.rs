use super::{BridgeState, PiTargetRequest, parse_object, read_json_body};
use crate::features::workspace::{
    SavedChatError, SavedChatKey, SavedChatOutcome, SavedChatScope, SavedOperationId, SavedPiTarget,
};

use std::sync::Arc;

use axum::{
    Json,
    extract::{Request, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use serde::Deserialize;
use serde_json::{Value, json};

pub(super) const LIST_SAVED_CHAT_PATH: &str = "/v1/workspace/list-saved-pi-sessions";
pub(super) const RESUME_SAVED_CHAT_PATH: &str = "/v1/workspace/resume-saved-pi-session";
pub(super) const SAVED_CHAT_OUTCOME_PATH: &str = "/v1/workspace/saved-pi-session-outcome";
const BODY_LIMIT: usize = 1024;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
enum Scope {
    AllProjects,
    ThisFolder,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct ListRequest {
    scope: Scope,
    bridge_revision: String,
    #[serde(default, deserialize_with = "source_target")]
    source: Option<PiTargetRequest>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct ResumeRequest {
    scope: Scope,
    bridge_revision: String,
    #[serde(default, deserialize_with = "source_target")]
    source: Option<PiTargetRequest>,
    key: String,
    operation_id: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct OutcomeRequest {
    operation_id: String,
    bridge_revision: String,
}

fn source_target<'de, D: serde::Deserializer<'de>>(
    d: D,
) -> Result<Option<PiTargetRequest>, D::Error> {
    PiTargetRequest::deserialize(d).map(Some)
}

fn resolve_scope(
    state: &BridgeState,
    revision: &str,
    scope: Scope,
    source: Option<PiTargetRequest>,
) -> Result<SavedChatScope, StatusCode> {
    let scope = match (scope, source) {
        (Scope::AllProjects, None) => SavedChatScope::AllProjects,
        (Scope::ThisFolder, Some(source)) => {
            let (pane, _) = source.resolve(&state.snapshot.revision)?;
            SavedChatScope::ThisFolder(SavedPiTarget {
                pane,
                instance_id: source.instance_id,
            })
        }
        _ => return Err(StatusCode::BAD_REQUEST),
    };
    check_revision(state, revision)?;
    Ok(scope)
}

fn check_revision(state: &BridgeState, revision: &str) -> Result<(), StatusCode> {
    if revision != state.snapshot.revision {
        return Err(StatusCode::CONFLICT);
    }
    Ok(())
}

async fn read<T: serde::de::DeserializeOwned>(request: Request) -> Result<T, StatusCode> {
    parse_object(&read_json_body(request, BODY_LIMIT).await?).ok_or(StatusCode::BAD_REQUEST)
}

pub(super) async fn list(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    let result = async {
        let saved_chats = state.saved_chats.as_ref().ok_or(StatusCode::FORBIDDEN)?;
        let request: ListRequest = read(request).await?;
        let scope = resolve_scope(
            &state,
            &request.bridge_revision,
            request.scope,
            request.source,
        )?;
        let list = saved_chats.list(scope).await.map_err(error_status)?;
        let sessions: Vec<_> = list
            .sessions
            .into_iter()
            .map(|entry| {
                json!({
                    "key": entry.key.as_str(), "name": entry.name, "preview": entry.preview,
                    "cwd": entry.cwd, "lastActivity": entry.last_activity,
                    "liveStatus": if entry.open { "open" } else { "unknown" },
                })
            })
            .collect();
        let mut response = json!({ "sessions": sessions });
        if let Some(folder) = list.folder {
            response["folder"] = json!(folder);
        }
        Ok(response)
    }
    .await;
    json_response(result)
}

pub(super) async fn resume(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    let result = async {
        let saved_chats = state.saved_chats.as_ref().ok_or(StatusCode::FORBIDDEN)?;
        let request: ResumeRequest = read(request).await?;
        let key = SavedChatKey::new(request.key).ok_or(StatusCode::BAD_REQUEST)?;
        let id = SavedOperationId::new(request.operation_id).ok_or(StatusCode::BAD_REQUEST)?;
        let scope = resolve_scope(
            &state,
            &request.bridge_revision,
            request.scope,
            request.source,
        )?;
        let outcome = saved_chats
            .resume(scope, key, id, state.capabilities.pane_input)
            .await
            .map_err(error_status)?;
        Ok(outcome_json(&state, outcome))
    }
    .await;
    json_response(result)
}

pub(super) async fn outcome(State(state): State<Arc<BridgeState>>, request: Request) -> Response {
    let result = async {
        let saved_chats = state.saved_chats.as_ref().ok_or(StatusCode::FORBIDDEN)?;
        let request: OutcomeRequest = read(request).await?;
        let id = SavedOperationId::new(request.operation_id).ok_or(StatusCode::BAD_REQUEST)?;
        check_revision(&state, &request.bridge_revision)?;
        let outcome = saved_chats.outcome(id).await.map_err(error_status)?;
        Ok(outcome_json(&state, outcome))
    }
    .await;
    json_response(result)
}

fn outcome_json(state: &BridgeState, outcome: SavedChatOutcome) -> Value {
    match outcome {
        SavedChatOutcome::Verified(target) => {
            let pane = target.pane;
            json!({ "state": "verified", "target": {
                "sessionId": format!("${}", pane.session.session_id),
                "generation": format!("{}-{}", pane.session.server_pid, pane.session.server_start),
                "windowId": format!("@{}", pane.window_id), "paneId": format!("%{}", pane.pane_id),
                "instanceId": target.instance_id, "bridgeRevision": state.snapshot.revision,
            } })
        }
        SavedChatOutcome::Pending => json!({ "state": "pending" }),
        SavedChatOutcome::Uncertain => json!({ "state": "uncertain" }),
    }
}

fn error_status(error: SavedChatError) -> StatusCode {
    match error {
        SavedChatError::Forbidden => StatusCode::FORBIDDEN,
        SavedChatError::NotFound => StatusCode::NOT_FOUND,
        SavedChatError::Conflict => StatusCode::CONFLICT,
        SavedChatError::Gone => StatusCode::GONE,
        SavedChatError::Unavailable => StatusCode::SERVICE_UNAVAILABLE,
    }
}

fn json_response(result: Result<Value, StatusCode>) -> Response {
    match result {
        Ok(body) => Json(body).into_response(),
        Err(status) => status.into_response(),
    }
}
