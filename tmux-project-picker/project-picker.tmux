# Keep visits in tmux, with no files on disk. Indexed hooks coexist with other extensions.
set-option -so @glowkin-project-picker-clock 0
set-hook -g session-window-changed[18767] {
    set-option -sF @glowkin-project-picker-clock '#{e|+:#{@glowkin-project-picker-clock},1}'
    set-option -pF @glowkin-project-picker-visit '#{@glowkin-project-picker-clock}'
}
set-hook -g after-select-pane[18767] {
    if-shell -F '#{&&:#{window_active},#{pane_active}}' {
        set-option -sF @glowkin-project-picker-clock '#{e|+:#{@glowkin-project-picker-clock},1}'
        set-option -pF @glowkin-project-picker-visit '#{@glowkin-project-picker-clock}'
    }
}

set-hook -g after-split-window[18767] {
    if-shell -F '#{&&:#{window_active},#{pane_active}}' {
        set-option -sF @glowkin-project-picker-clock '#{e|+:#{@glowkin-project-picker-clock},1}'
        set-option -pF @glowkin-project-picker-visit '#{@glowkin-project-picker-clock}'
    }
}

# tmux 3.8 expands formats in run-shell, but not in display-popup's -e arguments.
bind-key -T prefix P run-shell -C "display-popup -EE -w 85% -h 80% \
    -s fg=terminal,bg=terminal -S fg=blue,bg=terminal \
    -e GLOWKIN_PICKER_SOCKET=#{q:socket_path} \
    -e GLOWKIN_PICKER_SESSION=#{q:session_id} \
    -e GLOWKIN_PICKER_PANE=#{q:pane_id} \
    'exec \"\$HOME/.local/bin/glowkin-tmux-project-picker\"'"
