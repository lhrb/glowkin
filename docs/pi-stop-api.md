# Stop a Pi run from chat

**Stop** invokes Pi's normal editor Escape action for the run shown on the phone. It does not send a prompt or a raw terminal key. Pi owns interruption and restoration of queued messages to the draft.

## Read and target

Android requests `X-Glowkin-Pi-Stop: 1` on `read-pi-chat`. When pane input is enabled, the bridge opts into `includeStop: true` on the Pi socket `read`. Both replies may include `stopRevision`, a 32-character lowercase hex token for the current stoppable run. Pi omits it when the run is not stoppable, and must not emit it to older bridges that did not opt in. Older bridges and extensions omit the field; Android does not offer Stop without it.

## Mutation

`POST /v1/workspace/stop-pi-run` takes exactly `sessionId`, `generation`, `windowId`, `paneId`, `instanceId`, `bridgeRevision`, and `stopRevision` (all strings). It uses the existing `--enable-pane-input` gate and chat mutation request rules, including browser-header rejection and a 512-byte body limit. The bridge validates the revision, target, and Pi marker before sending `{op:"stopRun",sessionId,generation,windowId,paneId,instanceId,stopRevision}` to the instance's socket.

| HTTP | Socket status | Meaning |
| --- | --- | --- |
| `204` | `ok` | Pi invoked Escape. This is not proof the run has stopped. |
| `400` | — | Invalid request. Existing body limits and media rules also apply. |
| `403` | — | Pane input disabled or browser headers rejected. |
| `404` | `unavailable` | Action unsupported. |
| `409` | `conflict` / `blocked` | Stale target, bridge, instance or run; or Pi is no longer in a stoppable state. |
| `410` | — | Confirmed Pi exit. |
| `503` | — | Unavailable or outcome uncertain. |

Before invoking Escape, Pi verifies the socket target, marker, session, and foreground process, then checks the exact run token, `working` activity, and normal editor focus without an intervening await. It consumes the token before invoking the handler, so duplicate requests cannot invoke it twice. A later run gets a new token. No fallback or automatic retry.

Android shows Stop next to the working indicator when the live chat offers a token. Disable it while the request is pending and do not resubmit an accepted token. Keep the chat and draft open; live Pi state, not the HTTP response, determines when work has stopped. Report rejected or uncertain requests without claiming the run stopped.
