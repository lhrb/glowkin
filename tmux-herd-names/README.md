# Glowkin herd names for Pi

The Herd Names Pi extension assigns interactive Pi agents a pane title and a pane-local `@glowkin-name`. Names such as `Pip` and `Moss` are unique across all sessions on the tmux server. If the roster is full, agents get numbered names such as `Pip-17`. Shells and other programs do not get names. Android, the bridge, and `pi-chat` are not required.

The first Pi agent in a window supplies its status-bar name when tmux automatic naming is enabled. Split agents keep their own pane titles. When the naming agent exits, another agent takes over or the window returns to normal tmux naming. Manually named windows keep their names. A forced kill that skips Pi shutdown can leave stale labels.

## Install

Use Linux and tmux 3.8 or later. From the repository root:

```sh
cargo install --locked --path tmux-herd-names --root "$HOME/.local"
pi install "$PWD/tmux-herd-names/extension.ts"
```

Restart Pi in tmux. If you also use `pi-chat`, update it so chat registration no longer manages names. To show individual titles on split borders, add `set -g pane-border-status top` to your tmux config. If you customize the border format, include `#{pane_title}`.

## Remove the old tmux hooks

If you installed the old version, remove the line sourcing `~/.local/share/glowkin-tmux/herd.tmux` from your tmux config. A fresh server needs no other cleanup. To keep an existing server, quit its Pi agents, set `socket` to that server's socket, and run:

```sh
socket=/path/to/tmux.sock
for hook in after-new-window after-new-session after-split-window; do
    tmux -S "$socket" set-hook -gu "${hook}[18766]"
done
tmux -S "$socket" list-panes -a -F '#{pane_id}' | sort -u |
    while IFS= read -r pane; do
        tmux -S "$socket" set-option -pqu -t "$pane" @glowkin-name
    done
```

Restart Pi to assign agent names. Leave existing window names intact: tmux does not distinguish an old generated window name from a manually set one.

Verify the helper on a private server with `bash tmux-herd-names/tests/verify.sh`.
