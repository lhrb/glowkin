# Glowkin tmux project picker

An opt-in popup for Linux and tmux 3.8+. It groups live panes in the current tmux session by the first directory under `~/workspace`. Agents appear above terminals. Panes outside that tree appear in an **Outside ~/workspace** group. The picker uses each pane's current working directory, so `cd` can change its group.

## Install

From the repository root:

```sh
cargo install --locked --path tmux-project-picker --root "$HOME/.local"
```

Add this line to `~/.tmux.conf`, using the full path to your checkout, then reload the config:

```tmux
source-file ~/workspace/glowkin/tmux-project-picker/project-picker.tmux
```

To reload, press `Ctrl+b`, then `:` and run `source-file ~/.tmux.conf`.

The snippet takes over `p` in the tmux prefix table. It leaves the `w` picker alone and does not require the bridge or Android app. It uses Glowkin pane names when available.

## Keys

| Key | Action |
| --- | --- |
| `Ctrl+b`, then `p` | Open with the current pane highlighted |
| `Tab` / `Shift+Tab` | Highlight the most recently visited pane in the next / previous group; wrap around |
| `↓` / `↑` or `Ctrl+n` / `Ctrl+p` | Move by one pane |
| `Enter` | Focus the highlighted pane |
| `Esc` | Close without switching |

Visit history starts when you source the config and lives only in tmux options. If the picker has no visit history for a group, it falls back to one of that group's visible rows.
