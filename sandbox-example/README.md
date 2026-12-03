# Sandbox example

Run Pi in a private tmux server with one writable project directory. This is an optional Linux example, not part of the Android connection setup.

## Run

Run from a terminal as a normal user. Install Bash, tmux (`/usr/bin/tmux`), and Bubblewrap with unprivileged user namespaces and `--disable-userns` support. The launcher requires `dev.tty.legacy_tiocsti=0` to keep the terminal attached safely.

Use Pi and Node installed under `/usr`, or Pi's managed install under `~/.pi/agent`.

```sh
./sandbox-example/run.sh /path/to/project
```

Run `pi` in the tmux pane and log in there if needed. The project is mounted at `/workspace`; use a self-contained checkout, since linked worktrees and files outside the chosen directory may not be visible. Exit tmux to end the sandbox; detaching does not leave a server to reattach to.

If [Pi signals](../pi-tmux-signals/) or [herd names](../tmux-herd-names/) are installed, the sandbox loads them automatically. You don't need to change your host tmux config. The private server is not wired up to the Android app.

## Limits

Network access is shared, including access to local services. The sandbox can read and modify the entire chosen project, including its Git metadata and any secrets stored there. It mounts the Pi installation and Glowkin helper files read-only, not your host Pi credentials, sessions, or tmux socket. Its temporary home is discarded on exit, including any credentials entered there. Use trusted projects and tools; this is not a hardened boundary for untrusted code.
