# Open project

`--enable-open-project` enables the folder picker and launch. It is off by default and independent of `--enable-start-agent`. Reachable peers can browse folders and start Pi; use only on a trusted network. The connection snapshot advertises `openProjectEnabled`.

Both endpoints take `Content-Type: application/json` with a `Content-Length` of at most 32 KiB. They reject browser-origin headers. `folderId` is opaque to clients. Use `""` for the root or an ID returned by a listing.

| Endpoint | JSON request | Success |
| --- | --- | --- |
| `POST /v1/workspace/list-project-folders` | `{"folderId":""}` | `200` with `{"folders":[{"id":"…","name":"…"}]}` |
| `POST /v1/workspace/open-project` | `{"folderId":"…","sessionId":"$0","generation":"1234-1712345678"}` | `204` when tmux accepts the detached window, not when Pi is ready |

The bridge lists only directories beneath its own `~/workspace` and does not follow directory symlinks. It rejects oversized listings rather than returning a partial list. It revalidates the folder and the sole tmux session at launch, then runs `pi` without arguments in that folder. There is no pane anchor, terminal input, or command supplied by the client.

A disabled capability returns `403`. On launch, `409` means no window was started and `503` means the outcome is uncertain. After an uncertain response or lost connection, check the workspace before deliberately trying again. Neither Android nor the bridge automatically retries launch.
