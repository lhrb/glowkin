# New Pi session from chat

**Chat → + → New session** starts a fresh Pi conversation in the same tmux pane. It does not send a user message, type into the terminal, start another process, or delete the previous session. Prompt and skill discovery and literal Send are unchanged.

## HTTP

`POST /v1/workspace/new-pi-session` takes a JSON object with exactly `sessionId`, `generation`, `windowId`, `paneId`, `instanceId`, and `bridgeRevision` (all strings). Use the same target validation and request limits as `list-pi-commands`. It requires `--enable-pane-input` and a separate, default-off `--enable-pi-new-session`. This unauthenticated bridge is for trusted networks only.

| Status | Meaning |
| --- | --- |
| `204` | Pi accepted this request, not proof it switched. A Pi hook can still cancel it. |
| `400` | Invalid target or JSON. Existing body limits and media rules also apply. |
| `403` | Disabled or browser-origin headers were present. |
| `404` | Older bridge or extension does not support the action. |
| `409` | Stale target or bridge revision, or Pi is blocked (busy, pending work, non-empty or inaccessible draft, or another New session in progress). |
| `410` | Confirmed exit. |
| `503` | Unavailable or outcome uncertain. |

## Pi socket and admission

`{op:"newSession",sessionId,generation,windowId,paneId,instanceId}` → `{status:"ok"}` on acceptance. `conflict`/`blocked` map to `409`, `unavailable` to `404`. Socket transport failures are uncertain. There is no fallback dispatch and no automatic retry.

Validate the existing pane marker, foreground TUI, live instance, and session before admission. Pi must be idle with no queued work, no blocking/custom editor, and an exactly empty shared draft (including no whitespace). Do not clear, copy, or send a draft. Serialize overlapping New session requests for the old instance. While an accepted switch is pending, block remote draft edits, Send, and command runs on that instance. Flush the acceptance reply before calling Pi's session-switch API since shutdown closes the old endpoint. Recheck live editor and session state before switching. Use Pi's extension command context to call `newSession()`; do not broaden the public prompt/skill allowlist. On actual replacement, Pi's normal shutdown/start lifecycle publishes a fresh instance ID.

## Android behavior

Offer **New session** in the **+** menu of a live chat. Disable it if the known state is unsafe (busy, pending write/Send/command, unsynced or non-empty draft, or existing New session request). The Pi check is authoritative. After acceptance or uncertain delivery, show a notice and offer **Reopen chat**; never retry the action or automatically follow the new instance. Reopen is an explicit new chat read on the same still-eligible pane; it must not carry draft changes or work over from the old chat. Rejected, unsupported, or disabled requests leave the current chat in place and explain the blocker.
