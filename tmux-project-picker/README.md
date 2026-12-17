# Glowkin tmux project picker

An opt-in popup for Linux and tmux 3.8+. It groups live panes in the current tmux session by the first directory under `~/workspace`. Panes outside that tree appear in an **Outside ~/workspace** group. The picker uses each pane's current working directory, so `cd` can change its group.

Split windows get a heading, with their Agent and Term rows in tmux pane order. A window that spans projects appears under each relevant project. Single-pane windows stay on one row. Only pane rows are selectable.

If the Pi signal receiver is running, the picker shows each pane's unread dot (`●`), activity state, and conversation topic as of opening the popup.

## Install

From the repository root:

```sh
./tmux-project-picker/install.sh
```

This installs the executable in `~/.local/bin/` and the tmux snippet in `~/.local/share/glowkin-tmux/`. It does not edit your tmux config.

Add this line to `~/.tmux.conf` if it is not already there:

```tmux
source-file ~/.local/share/glowkin-tmux/project-picker.tmux
```

To enable or reload it in a running tmux server, press `Ctrl+b`, then `:` and run `source-file ~/.local/share/glowkin-tmux/project-picker.tmux`.

The snippet binds uppercase `P`, leaving lowercase `p` (previous window) and `w` (standard picker) alone. If you previously installed the lowercase binding, run `bind-key -T prefix p previous-window` at the tmux prompt once.

The picker uses your terminal's default colors and Glowkin pane names when available. It does not require the bridge or Android app.

## Keys

| Key | Action |
| --- | --- |
| `Ctrl+b`, then `Shift+p` | Open with the current pane highlighted |
| `Tab` / `Shift+Tab` | Highlight the most recently visited pane in the next / previous group; wrap around |
| `↓` / `↑` or `Ctrl+n` / `Ctrl+p` | Move by one pane |
| `Enter` | Focus the highlighted pane |
| `Esc` | Close without switching |

Visit history starts when you source the config and lives only in tmux options. If the picker has no visit history for a group, it falls back to one of that group's visible rows.
