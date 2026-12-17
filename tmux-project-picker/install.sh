#!/bin/sh
set -eu

CDPATH= cd -- "$(dirname -- "$0")"
cargo install --locked --force --path . --root "$HOME/.local"
install -Dm644 project-picker.tmux "$HOME/.local/share/glowkin-tmux/project-picker.tmux"

printf '\nAdd this line to ~/.tmux.conf if it is not already there:\n'
printf '%s\n' 'source-file ~/.local/share/glowkin-tmux/project-picker.tmux'
