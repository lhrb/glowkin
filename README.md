# Glowkin

Glowkin is a collection of tools and extensions for working with Pi in tmux. The goal is to control agent sessions from your phone, use it for input (including keyboard dictation), and add small conveniences like seeing which panes are idle or waiting for a reply and hearing a tone when an agent needs permission.

## Repository layout

- [`android/`](android/) — Android app for mobile input and session control.
- [`server/`](server/) — Standalone Rust bridge for Android. See [bridge setup](#bridge-with-a-custom-tmux-socket).
- [`pi-tmux-signals/`](pi-tmux-signals/) — Local Pi state inspection by tmux pane.
- [`tmux-herd-names/`](tmux-herd-names/) — Short, stable names for new tmux windows.
- [`sandbox-example/`](sandbox-example/) — Optional Linux example for running Pi and Glowkin's tmux helpers in a private tmux server.

## Bridge with a custom tmux socket

In the harness Alacritty sandbox, screenshot paste and tmux share `/glowkin/tmux.sock`.
Run the bridge from inside that sandbox:

```sh
./server/run-server.sh --bind 192.168.178.20 --tmux-socket /glowkin/tmux.sock
```

Replace the bind address with your PC's address on a trusted network. Omit
`--tmux-socket` to use the default tmux socket.

## Run Pi prompts and skills from Android

Use the updated `pi-chat` extension and start the bridge with:

```sh
./server/run-server.sh --enable-pi-commands
```

The script also enables pane input, which commands require. Keep your existing bind and tmux socket arguments. Enable this only on a trusted network: the bridge has no authentication.

In an open chat, type `/` or tap **+ → Commands**. Select a prompt or skill, add optional arguments, and tap **Send**. This does not change the shared PC draft. See the [API contract](docs/pi-commands-api.md).

## Change the Pi model and reasoning effort from chat

Update Android, the bridge, and the `pi-chat` extension. Restart Pi with the updated extension and start the bridge with `--enable-pane-input` (`run-server.sh` enables it by default). Enable pane input only on a trusted network.

Tap the model label in the chat composer, or **+ → Model & effort** when the composer is collapsed. Choose a model from Pi’s live scope or an effort supported by the current model. Changes apply to the open Pi session, not defaults for new sessions. See the [API contract](docs/pi-model-settings-api.md).

## See live Pi activity in Android chat

Update Android, the bridge, and the `pi-chat` extension. No new bridge flag is required. Chat shows Pi’s current tool, delegated tasks and their progress, and response failures such as usage limits. See the [API contract](docs/pi-chat-activity-api.md).

## Stop a Pi run from chat

Update Android, the bridge, and the `pi-chat` extension. Start the bridge as usual with pane input enabled (`run-server.sh` enables it by default). Keep your existing bind and tmux socket arguments. Enable pane input only on a trusted network.

Send a prompt from Android, then tap **Stop** next to the working indicator. Pi runs its normal Escape action and restores queued messages to the draft. The phone keeps the chat open and shows when Pi is no longer working. See the [API contract](docs/pi-stop-api.md).

## Start a fresh Pi session from chat

Update the bridge and `pi-chat` extension, then start the bridge with:

```sh
./server/run-server.sh --enable-pi-new-session
```

Keep your existing bind and tmux socket arguments. The script also enables the required pane input. Enable this only on a trusted network: the bridge has no authentication.

When Pi is idle and the shared draft is empty, tap **+ → New session**. This starts a fresh conversation in the same pane without deleting the old session. Tap **Reopen chat** to read the current session after Pi accepts the request. See the [API contract](docs/pi-new-session-api.md).

## Browse and continue Pi conversation history

Update Android, the bridge, and the `pi-chat` extension. Restart Pi with the updated extension and start the bridge with:

```sh
./server/run-server.sh --enable-pi-history
```

Keep your existing bind and tmux socket arguments. Enable this only on a trusted network: the unauthenticated bridge exposes inactive conversation branches as well as the current one. Continuing from a point also requires pane input, which the script enables.

Open a live chat and tap **History**. Select a point and tap **Continue from here**, with or without a summary. Pi must be idle and the shared draft empty. This changes the conversation, not your files. See the [API contract](docs/pi-history-api.md).

## Review and commit Git changes from Android

Update Android and the bridge. Start the bridge with `--enable-git-changes`, keeping your existing bind and tmux socket arguments. The flag is off by default and independent of pane input. It lets reachable peers read diffs and create local commits, so enable it only on a trusted network. No Pi extension update is needed.

Open a live Pi chat and tap **Changes**. Review the diffs, select whole files, enter a commit message, and tap **Commit**. The bridge resolves the worktree from the pane on the PC and does not push. See the [API contract](docs/git-changes-api.md).

## Start Pi through the bridge

Enable `--enable-start-agent` on the PC bridge to allow reachable peers to start Pi. It is off by default and independent of `--enable-pane-input`. Use only on a trusted network: the bridge has no authentication. To opt in without the pane-input flag that `run-server.sh` adds, run the bridge directly:

```sh
cargo run --release --locked --manifest-path server/Cargo.toml -- --enable-start-agent
```

Send `POST /v1/workspace/start-agent` with `Content-Type: application/json` and a `Content-Length` of at most 256 bytes. Use the exact IDs from `GET /v1/connection/snapshot` for a live single-pane window with a project folder in the sole tmux session:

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
