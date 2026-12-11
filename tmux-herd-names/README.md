# Glowkin herd names for tmux

Glowkin uses the nonempty pane-local `@glowkin-name` as the mobile pane name.
New panes get unique labels on their tmux server, such as `Pip` or `Moss`.
Once the short roster is full, new panes get numbered names such as `Pip-17`.
Labels stay with their panes when moved. Leave `@glowkin-name` to the helper.

On PC, new unnamed windows still get a short herd name when one is free.
The first pane shares that name if it is also free among panes. When the
window roster is full, tmux keeps its default window name. Explicit names
from `new-window -n` or `new-session -n` are left untouched. You can rename
any window with `Ctrl+b ,` without changing its mobile pane labels.

From the repository root, install the Rust helper and tmux config:

```sh
cargo install --locked --path tmux-herd-names --root "$HOME/.local"
install -Dm644 tmux-herd-names/herd.tmux "$HOME/.local/share/glowkin-tmux/herd.tmux"
```

Add this line to the tmux config for each server you want to opt in:

```tmux
source-file ~/.local/share/glowkin-tmux/herd.tmux
```

Use a tmux version with the `O/p` and `O/w` format loops (verified on 3.8).
Keep all three hooks enabled: `after-new-window`, `after-new-session`, and
`after-split-window`. Reload the config to label new panes. Existing panes
are not backfilled and do not appear on mobile without a label. Recreate
those panes or restart the tmux server after saving your work. The helper
does not require Pi or Pi signals.

For automatic Pi conversation topics beside herd names in `Ctrl+b w`, see [Pi signals](../pi-tmux-signals/README.md).

Verify on a private server with `bash tmux-herd-names/tests/verify.sh`.
