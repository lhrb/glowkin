# Glowkin

Glowkin is a collection of tools and extensions for working with Pi in tmux. The goal is to control agent sessions from your phone, use it for input (including keyboard dictation), and add small conveniences like seeing which panes are idle or waiting for a reply and hearing a tone when an agent needs permission.

## Repository layout

- [`android/`](android/) — Android app for mobile input and session control.
- [`server/`](server/) — Standalone Rust bridge for Android. See [deployment](docs/features/android-agent-control/connection-deployment.md).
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
