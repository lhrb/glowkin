# Resume a saved Pi chat

The default-off `--enable-saved-chat` bridge flag adds `resumeSavedChat: true` to the connection snapshot. Use only on a trusted network: reachable peers can read saved-chat metadata and start Pi. Switching an open chat in place also requires `--enable-pane-input`. The bridge uses Pi's session API without a running Pi pane. Use the same Pi installation and default session store for the bridge and tmux. Discovery supports managed and npm Pi installs on Linux with Node available; sessions stored elsewhere via a per-invocation `--session-dir` are not discovered.

There is no default project root. Optional `--saved-chat-root PATH` restricts both scopes to the resolved directory and its descendants. Missing or inaccessible working directories are omitted. The bridge does not infer a sandbox boundary, and the optional root is not a sandbox.

## HTTP

The following JSON `POST` routes live under `/v1/workspace/`. They require the current `bridgeRevision` from the connection snapshot and reject browser-origin requests.

- **`list-saved-pi-sessions`** takes `{scope, bridgeRevision, source?}`. `scope` is `allProjects` or `thisFolder`. Supply `source` only for `thisFolder`: `{sessionId,generation,windowId,paneId,instanceId,bridgeRevision}` for the exact live chat. The bridge resolves the folder from that chat, not a client path. Returns `200` with `{sessions, folder?}`. Rows contain `{key,name,preview,cwd,lastActivity,liveStatus}`. `key` is opaque; `preview` is single-line and at most 256 UTF-8 bytes; `lastActivity` is an ISO 8601 timestamp. `liveStatus` is `open` only when verified, otherwise `unknown`. The list contains at most 200 sessions, newest activity first.
- **`resume-saved-pi-session`** takes the same fields plus `{key, operationId}`. Generate a fresh 32-character lowercase hex `operationId` for a new selection. The bridge resolves the key and revalidates the saved session and working directory. It takes no client-supplied path, command, or launch option.
- **`saved-pi-session-outcome`** takes `{operationId, bridgeRevision}` and only reads the outcome. It never dispatches anything.

Resume and outcome return `200` with `{state, target?}`. With `verified`, `target` is the exact live chat target (the same fields as `source`). With `pending` or `uncertain`, there is no target. Only open chat after verification. Do not retry the mutation after uncertain delivery; use **Check again** to read the outcome.

| Status | Meaning |
| --- | --- |
| `400` | Invalid request. |
| `403` | Capability disabled, pane input required, or browser-origin request. |
| `404` | Unsupported, unknown session key, or operation not found. |
| `409` | Stale live target or bridge revision, or conflicting or blocked operation. |
| `410` | The selected session or folder is no longer available, or the target exited. |
| `503` | Discovery/verification is unavailable or delivery could not be confirmed. |

## Launch and switch

An already open row opens a verified pane. Otherwise, from Agents, the bridge starts `pi --session` in a detached window in the saved working directory. It does not substitute a fallback directory. In chat, the exact old Pi instance must be idle with no queued work, no blocking editor state, and an exactly empty shared draft. Pi keeps the draft intact on rejection.

The bridge uses the private Pi socket to verify saved-session identity. The guarded switch acknowledges admission before invoking Pi's normal `switchSession()` API. Acknowledgment is not completion: the bridge must verify that the selected saved session registered in the intended pane before returning a target. If registration cannot be verified, Android stays in the picker with an outcome check, not an automatic retry.
