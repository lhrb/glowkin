# Glowkin herd names for Pi

The `pi-chat` extension assigns a pane-local `@glowkin-name` when it registers an interactive Pi agent in tmux. Names are unique on the tmux server, such as `Pip` or `Moss`. If the roster is full, agents get numbered names such as `Pip-17`. Pi clears its label on shutdown. Terminals do not get names, and the helper never renames tmux windows.

## Install

Use tmux 3.8 or later and the current [`pi-chat` extension](../pi-chat/extension.ts). From the repository root:

```sh
cargo install --locked --path tmux-herd-names --root "$HOME/.local"
```

Restart Pi in tmux to register with the updated extension. If the helper is missing, chat still registers without a herd name.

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
