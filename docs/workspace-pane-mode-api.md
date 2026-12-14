# Workspace pane mode

`GET /v1/connection/snapshot` (protocol v1) lists all panes in the sole tmux session in `workspace.session.panes`. Each row has a `paneId` and a parent `windowId`. An optional `name` comes only from a nonempty pane-local `@glowkin-name` option. Rows with `eligible: false` cannot be opened. An eligible live pane can include an optional `mode`:

| Value | Meaning |
| --- | --- |
| `terminal` | The bridge observed a foreground command and no active Pi registration. The command can be a shell or a running program. |
| `pi` | The registered Pi instance answered a chat read for that pane. The check does not acknowledge unread activity. |
| Omitted | The bridge could not classify the pane. Android also treats unrecognized values as unknown. |

Mode is advisory, not authorization or a guarantee about what is running now. Opening chat still verifies the exact pane and Pi instance. A failed Pi check does not imply terminal mode. Panes without an observable foreground command and ineligible panes can be unknown.

Only rows with `mode: "terminal"` can include `workingDirectory`, an absolute path on the PC. The bridge omits it if the path is unavailable, unsafe to display, or would exceed the snapshot size limit. Full paths are visible to clients that can reach the bridge; use a trusted network.

Android lists known terminals separately from the project groups. Terminal rows and titles use `workingDirectory` instead of `name`, or show “Terminal” if no path is available. The existing `folder` remains available for agent grouping and launch. Changing directory does not change a pane's target identity. Split siblings open independently. Android does not show tmux IDs.

## Close pane

Start the bridge with `--enable-close-pane` to advertise `closePaneEnabled: true` in the connection snapshot. This is independent of terminal and Pi input. The bridge has no authentication; opt in only on a trusted network.

`POST /v1/workspace/close-pane` takes the exact pane target from the snapshot (`sessionId`, `generation`, `windowId`, `paneId`), its `bridgeRevision`, the confirmed `mode` (`pi` or `terminal`), and a boolean `closesWindow` indicating whether the pane was the only one in its window. For `pi`, send `instanceId` from the row's verified `piInstanceId`. For `terminal`, omit it.

The bridge rechecks the target, mode, layout, and relevant tmux hooks in the same tmux command queue as the close. A split close preserves siblings. A single-pane window closes with its pane, unless it is the last window in the session.

| Status | Meaning |
| --- | --- |
| `204` | Pane closed. |
| `400` | Invalid request. |
| `403` | Closing is disabled or browser-origin headers were present. |
| `409` | No close: the target or expected layout changed, or the pane could not be closed safely. |
| `422` | No close: closing the pane would end the tmux session. |
| `503` | The bridge could not confirm the outcome. Refresh before deciding whether to try again; never retry automatically. |

## Terminal v1

Open a known Terminal row to follow a plain-text snapshot of its original pane. You can open or reopen a Terminal while a non-Pi foreground program is running. When fresh inventory confirms `mode: "pi"` for the same target, Android switches the detail to structured chat. It does not import the terminal draft or fall back to raw input if chat fails.

- `POST /v1/workspace/read-pane` accepts the pane target (`sessionId`, `generation`, `windowId`, `paneId`). With `X-Glowkin-Terminal: 1`, it returns `423` instead of output while the pane has an active Pi registration. Android pauses terminal input and waits for verified inventory before switching.
- `POST /v1/workspace/send-input` accepts the same target plus `input: {"command":"…"}` to type a literal single line (up to 256 UTF-8 bytes) followed by Enter in one guarded operation. This types into the current foreground program; it does not replace text already typed on the PC. The existing `text` and `key` variants remain available. `input: {"key":"ctrl-c"}` sends Ctrl+C to the foreground program without submitting the Android draft. Raw writes reject a pane with an active Pi registration or with tmux `synchronize-panes` enabled. Android does not retry an uncertain send automatically.
- `--enable-terminal-input` is off by default and gates all `/send-input` variants, independently of `--enable-pane-input` for structured Pi actions. An absent or false `terminalInputEnabled` snapshot field means read-only in Android. The bridge has no authentication; opt in only on a trusted network.
