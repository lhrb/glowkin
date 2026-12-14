#!/bin/sh
set -eu

usage() {
    printf 'Usage: %s [--bind ADDRESS] [--enable-terminal-input] [--enable-close-window] [--enable-open-project]\nDefault bind: 127.0.0.1. Use only on a trusted network; the bridge has no authentication.\n' "$0"
}

if [ "$#" -eq 1 ]; then
    case $1 in -h|--help) usage; exit 0 ;; esac
fi

bad_args() { usage >&2; exit 2; }
bind=
terminal_input=
close_window=
open_project=
while [ "$#" -gt 0 ]; do
    case $1 in
        --bind)
            [ -z "$bind" ] && [ "$#" -ge 2 ] || bad_args
            case $2 in ''|-*) bad_args ;; esac
            bind=$2
            shift ;;
        --bind=?*) [ -z "$bind" ] || bad_args; bind=${1#--bind=} ;;
        --enable-terminal-input) [ -z "$terminal_input" ] || bad_args; terminal_input=$1 ;;
        --enable-close-window) [ -z "$close_window" ] || bad_args; close_window=$1 ;;
        --enable-open-project) [ -z "$open_project" ] || bad_args; open_project=$1 ;;
        *) bad_args ;;
    esac
    shift
done
set --
if [ -n "$terminal_input" ]; then set -- "$terminal_input"; fi
if [ -n "$close_window" ]; then set -- "$@" "$close_window"; fi
if [ -n "$open_project" ]; then set -- "$@" "$open_project"; fi

server_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)

exec cargo run --release --locked --manifest-path "$server_dir/Cargo.toml" -- \
    --bind "${bind:-127.0.0.1}" \
    --tmux-socket /glowkin/tmux.sock \
    --enable-pane-input \
    --enable-start-agent \
    --enable-terminal-input \
    --enable-pi-commands \
    --enable-pi-new-session \
    --enable-git-changes \
    --enable-close-window \
    --enable-open-project \
    --enable-pi-history "$@"
