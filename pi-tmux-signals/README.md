# Pi state in the tmux window chooser

See which tmux windows have a running Pi or need your attention. Chooser status is read-only; answer prompts in the original pane. The Android Agent List can show live Pi activity and the same unread dots when its bridge inventories this tmux server.

## Install and use

On Linux with Cargo, tmux, and Pi, run `./pi-tmux-signals/install.sh` from the repository root.

The installer builds the release receiver, installs it to `~/.local/bin/pi-tmux-signals`, and creates the private `~/.local/state/glowkin-pi/work/` directory. It stages the configs and extensions in `~/.local/share/glowkin-pi/` and runs `pi install extension.ts` and `pi install permission-system.ts` there. It does not edit your tmux config.

Add this line to `~/.tmux.conf` (or the config for the server you want). Replace any previous Pi signals startup block:

```tmux
source-file ~/.local/share/glowkin-pi/startup.tmux
```

Opt in only one tmux server: every config that sources this file uses the same default socket. Start that server fresh to load the binding and start the receiver automatically.

Run plain `pi` in a pane and press `Ctrl+b w`. Each window shows its highest-priority state: `[permission]`, `[needs input]`, `[busy]`, `[done]` (finished normally, not necessarily successful), or `[idle]`. Windows without an observed Pi have no label.

The chooser and Android Agent List show a short topic from the active pane's first useful typed request, for example `Fix Android reconnect`. The Android list shows it below the window name without renaming the window. Pi extracts the phrase locally without a model call. Vague requests are skipped. The topic stays fixed until you switch Pi conversations (for example with `/new`), reload, or exit Pi. Topics are on by default and visible to anyone who can reach the unauthenticated bridge. Set `GLOWKIN_PI_TOPICS=0` in Pi's environment to keep prompt excerpts out of both views.

A `●` beside the label means an agent finished or started waiting when that window was not current on an attached terminal client. Opening the chooser or previewing a row keeps the dot. Selecting the window clears it without changing the label or answering a prompt. Starting new work, resolving a prompt, or disconnecting clears that agent’s old dot, not another agent’s. If the receiver stops, dots, labels, and topics expire from the chooser within six seconds of its last update. Reopen an already open chooser to see the expiry.

Opening the matching structured Pi chat from Android also clears that pane’s dot without switching the desktop window or answering a prompt. Listing windows, polling an open chat, and failed opens do not clear dots. A split window may show a dot without offering a chat. Clearing from Android requires an updated app, bridge, receiver, and both Pi extensions; restart Pi after updating its extensions. If the binding or unread event changes before acknowledgement, the newer dot stays.

The permission adapter observes `@gotgenes/pi-permission-system` only if you already use it; the installer does not install that package. Remove any old manually loaded copies of the extensions to avoid duplicates.

## Verify

From the repository root, run `bash pi-tmux-signals/tests/verify-startup.sh` for the offline Pi chooser workflow. Run `bash pi-tmux-signals/tests/verify-unread.sh` for controlled unread transitions, short visits, and lease expiry. Both use private tmux servers and require Python 3.

To also test permission prompts, run `bash pi-tmux-signals/tests/verify-capture.sh` with the permission package installed. Set `PI_PERMISSION_PACKAGE` to the installed package directory if you use a custom location.
