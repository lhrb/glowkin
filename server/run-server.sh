#!/bin/sh
set -eu

usage() {
    printf 'Usage: %s [--bind ADDRESS] [--enable-terminal-input] [--enable-close-pane] [--enable-open-project] [--enable-saved-chat] [--saved-chat-root PATH]\nDefault bind: 127.0.0.1. Use only on a trusted network; the bridge has no authentication.\n' "$0"
}

if [ "$#" -eq 1 ]; then
    case $1 in -h|--help) usage; exit 0 ;; esac
fi

bad_args() { usage >&2; exit 2; }
bind=
terminal_input=
close_pane=
open_project=
saved_chat=
saved_chat_root=
while [ "$#" -gt 0 ]; do
    case $1 in
        --bind)
            [ -z "$bind" ] && [ "$#" -ge 2 ] || bad_args
            case $2 in ''|-*) bad_args ;; esac
            bind=$2
            shift ;;
        --bind=?*) [ -z "$bind" ] || bad_args; bind=${1#--bind=} ;;
        --enable-terminal-input) [ -z "$terminal_input" ] || bad_args; terminal_input=$1 ;;
        --enable-close-pane) [ -z "$close_pane" ] || bad_args; close_pane=$1 ;;
        --enable-open-project) [ -z "$open_project" ] || bad_args; open_project=$1 ;;
        --enable-saved-chat) [ -z "$saved_chat" ] || bad_args; saved_chat=$1 ;;
        --saved-chat-root)
            [ -z "$saved_chat_root" ] && [ "$#" -ge 2 ] || bad_args
            case $2 in ''|-*) bad_args ;; esac
            saved_chat_root=$2
            shift ;;
        --saved-chat-root=?*) [ -z "$saved_chat_root" ] || bad_args; saved_chat_root=${1#--saved-chat-root=} ;;
        *) bad_args ;;
    esac
    shift
done
set --
if [ -n "$terminal_input" ]; then set -- "$terminal_input"; fi
if [ -n "$close_pane" ]; then set -- "$@" "$close_pane"; fi
if [ -n "$open_project" ]; then set -- "$@" "$open_project"; fi
if [ -n "$saved_chat" ]; then set -- "$@" "$saved_chat"; fi
if [ -n "$saved_chat_root" ]; then set -- "$@" --saved-chat-root "$saved_chat_root"; fi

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
    --enable-close-pane \
    --enable-open-project \
    --enable-saved-chat \
    --enable-pi-history "$@"
