# Glowkin

Glowkin is a collection of tools and extensions for working with Pi in tmux. The goal is to control agent sessions from your phone, use it for input (including keyboard dictation), and add small conveniences like seeing which panes are idle or waiting for a reply and hearing a tone when an agent needs permission.

## Repository layout

- [`android/`](android/) — Android app for mobile input and session control.
- [`server/`](server/) — Standalone Rust bridge for Android. See [bridge setup](#bridge-with-a-custom-tmux-socket).
- [`pi-tmux-signals/`](pi-tmux-signals/) — Local Pi state inspection by tmux pane.
- [`tmux-herd-names/`](tmux-herd-names/) — Short tmux pane and window names, assigned locally when Pi starts.
- [`tmux-project-picker/`](tmux-project-picker/) — Optional tmux popup for jumping between panes grouped by project.
- [`sandbox-example/`](sandbox-example/) — Optional Linux example for running Pi and Glowkin's tmux helpers in a private tmux server.

## Bridge with a custom tmux socket

In the harness Alacritty sandbox, screenshot paste and tmux share `/glowkin/tmux.sock`.
Run the bridge from inside that sandbox:

```sh
./server/run-server.sh --bind 192.168.178.20
```

The script uses `/glowkin/tmux.sock` and enables pane input, starting Pi, Pi commands, new sessions, Git changes, and Pi history. Without `--bind` it listens only on `127.0.0.1`. For phone access, use your PC's address on a trusted network only: the bridge has no authentication.

For a different tmux socket or fewer capabilities, run the bridge directly with `cargo run --release --locked --manifest-path server/Cargo.toml -- --help` to see its options. The direct bridge defaults are unchanged.

## View and control a terminal from Android

Use tmux 3.8 or later. Terminal rows show the pane’s full working directory when available. Only Pi agents use [Herd Names](tmux-herd-names/README.md).

Update Android and the bridge, then tap a row under **Terminals** to see its tmux pane. The view is read-only unless you start the bridge with `--enable-terminal-input`, which is independent of Pi chat input. For example, `./server/run-server.sh --bind 192.168.178.20 --enable-terminal-input`. Only opt in on a trusted network: reachable peers can send commands to tmux panes.

A pane stays under **Terminals** while it runs a foreground program such as a dev server. Reopen it to see its text output, or tap **Ctrl+C** to send an interrupt when input is enabled.

If you start Pi in the pane and the bridge verifies its chat registration, Android moves the pane into the agent list and opens chat in place of Terminal. Split panes appear as separate rows and open independently. See the [API contract](docs/workspace-pane-mode-api.md#terminal-v1).

## Close a pane from Android

Use tmux 3.8 or later and start the bridge with `./server/run-server.sh --enable-close-pane` (add `--bind` as needed). The flag is off by default. Only enable it on a trusted network: any peer that can reach the bridge can close eligible panes and stop their running work.

In **Agents** or **Terminals**, swipe an eligible row left to reveal **Close**, then tap it and confirm. In chat, use **⋮ → Close agent**. In Terminal detail, use **⋮ → Close**. Closing a split pane leaves its siblings open. Closing a window's only pane also closes the window. Android cannot close the last pane of the tmux session. See the [API contract](docs/workspace-pane-mode-api.md#close-pane).

## Run Pi prompts and skills from Android

Use the updated `pi-chat` extension. `run-server.sh` enables Pi commands and the required pane input.

In an open chat, type `/` or tap **+ → Commands**. Select a prompt or skill, add optional arguments, and tap **Send**. This does not change the shared PC draft. See the [API contract](docs/pi-commands-api.md).

## Change the Pi model and reasoning effort from chat

Update Android, the bridge, and the `pi-chat` extension. Restart Pi with the updated extension and start the bridge with `--enable-pane-input` (`run-server.sh` enables it by default). Enable pane input only on a trusted network.

Tap the model label in the chat composer, or **+ → Model & effort** when the composer is collapsed. Choose a model from Pi’s live scope or an effort supported by the current model. Changes apply to the open Pi session, not defaults for new sessions. See the [API contract](docs/pi-model-settings-api.md).

## See live Pi activity in Android chat

Update Android, the bridge, and the `pi-chat` extension. No new bridge flag is required. Chat shows Pi’s current tool, delegated tasks and their progress, and response failures such as usage limits. See the [API contract](docs/pi-chat-activity-api.md).

## Stop a Pi run from chat

Update Android, the bridge, and the `pi-chat` extension. Start the bridge as usual with pane input enabled (`run-server.sh` enables it by default). Enable pane input only on a trusted network.

Send a prompt from Android, then tap **Stop** next to the working indicator. Pi runs its normal Escape action and restores queued messages to the draft. The phone keeps the chat open and shows when Pi is no longer working. See the [API contract](docs/pi-stop-api.md).

## Start a fresh Pi session from chat

Update the bridge and `pi-chat` extension. `run-server.sh` enables new sessions and the required pane input.

When Pi is idle and the shared draft is empty, tap **+ → New session**. This starts a fresh conversation in the same pane without deleting the old session. Tap **Reopen chat** to read the current session after Pi accepts the request. See the [API contract](docs/pi-new-session-api.md).

## Resume a saved Pi chat

Update Android, the bridge, and `pi-chat`, then restart any open Pi panes. Start the bridge with `--enable-saved-chat`; this is off by default. Only enable it on a trusted network: reachable peers can read saved-chat previews and start Pi. Make the same Pi installation and session store available to the bridge and tmux.

Use **Agents → Resume saved chat** to open a verified pane or start the saved chat in a detached window. Use **Resume saved chat** inside a live chat to browse just its folder; switching in place requires pane input, idle Pi, and an empty shared draft.

There is no default project root. To limit both pickers to a directory and its descendants, use `./server/run-server.sh --enable-saved-chat --saved-chat-root "$HOME/workspace"`. Missing or inaccessible folders are hidden from the list. See the [API contract](docs/pi-saved-chat-api.md).

## Browse and continue Pi conversation history

Update Android, the bridge, and the `pi-chat` extension. Restart Pi with the updated extension. `run-server.sh` enables history and the pane input required to continue from a point. Use only on a trusted network: the unauthenticated bridge exposes inactive conversation branches as well as the current one.

Open a live chat and tap **History**. Select a point and tap **Continue from here**, with or without a summary. Pi must be idle and the shared draft empty. This changes the conversation, not your files. See the [API contract](docs/pi-history-api.md).

## Review and commit Git changes from Android

Update Android and the bridge. `run-server.sh` enables Git changes, letting reachable peers read diffs and create local commits. Use only on a trusted network. No Pi extension update is needed.

Open a live Pi chat and tap **Changes**. Review the diffs, select whole files, enter a commit message, and tap **Commit**. The bridge resolves the worktree from the pane on the PC and does not push. See the [API contract](docs/git-changes-api.md).

## Open a project from Android

Start the bridge with `./server/run-server.sh --enable-open-project` (add `--bind` as needed). Use only on a trusted network: reachable peers can browse project folder names and start Pi. This flag is off by default and independent of `--enable-start-agent`.

On the **Agents** tab, tap **Open project**, browse the bridge host's `~/workspace`, and tap **Open** in the project folder. The bridge starts `pi` in a detached window in the sole tmux session. Make sure the bridge and tmux see `~/workspace` at the same absolute path inside the sandbox. See the [API contract](docs/open-project-api.md).

## Start Pi through the bridge

`run-server.sh` lets reachable peers start Pi. Use only on a trusted network: the bridge has no authentication. To enable agent launch without pane input or the other launcher capabilities, run the bridge directly:

```sh
cargo run --release --locked --manifest-path server/Cargo.toml -- --enable-start-agent
```

Send `POST /v1/workspace/start-agent` with `Content-Type: application/json` and a `Content-Length` of at most 256 bytes. Use the exact IDs from `GET /v1/connection/snapshot` for a live pane with a project folder in the sole tmux session:

```json
{"sessionId":"$0","generation":"1234-1712345678","windowId":"@2","paneId":"%3"}
```

The bridge uses the anchor pane's current folder on the PC and starts `pi` without arguments in a detached window in that session. It resolves `pi` from absolute directories on the bridge's `PATH` and never types into an existing pane. The request accepts no path, folder key, command, or options.

| Status | Meaning |
| --- | --- |
| `204` | tmux accepted the new window. Pi startup and chat readiness are not confirmed. |
| `400` | Malformed JSON, identity, or body framing. |
| `403` | Launch is disabled, or browser-origin headers were present. |
| `408` / `413` / `415` | Body timed out, exceeded the size limit, or had the wrong content type. |
| `409` | No launch: the target is stale or ineligible, its folder is unavailable, or the bridge could not find an executable `pi`. |
| `503` | The bridge could not confirm the outcome. Refresh the workspace before deciding whether to launch again. The bridge never retries. |
