# Use the new pane from the command's hook context, even for detached opens.
# A naming failure must not change the creating command's output or exit status.
set-hook -g after-new-window[18766] { run-shell '"$HOME/.local/bin/tmux-herd-names" #{q:socket_path} #{pane_id} #{window_id} >/dev/null 2>&1 || :' }

# Joining an existing group links windows. Starting a new group creates one.
set-hook -g after-new-session[18766] {
    if-shell -F '#{?session_grouped,#{==:#{session_group_size},1},1}' {
        run-shell '"$HOME/.local/bin/tmux-herd-names" #{q:socket_path} #{pane_id} #{window_id} >/dev/null 2>&1 || :'
    }
}

set-hook -g after-split-window[18766] { run-shell '"$HOME/.local/bin/tmux-herd-names" #{q:socket_path} #{pane_id} >/dev/null 2>&1 || :' }
