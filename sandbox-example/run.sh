#!/usr/bin/env bash
set -euo pipefail

fail() { printf 'sandbox: %s\n' "$*" >&2; exit 1; }

[[ $# == 1 ]] || fail "usage: $0 PROJECT_DIRECTORY"
[[ $UID != 0 ]] || fail 'run as a normal user'
project=$(realpath -e -- "$1") && [[ -d $project ]] || fail 'project must be an existing directory'
host_home=$(realpath -e -- "${HOME:?}")
case $host_home/ in
    "${project%/}/"*) fail 'choose a project directory, not your home or an ancestor' ;;
esac
script_dir=$(dirname -- "$(realpath -e -- "$0")")

command -v bwrap >/dev/null && [[ -x /usr/bin/tmux ]] || fail 'install Bubblewrap and tmux'
# Keep the client PTY for job control and resizing, but disallow legacy input injection.
[[ -t 0 && -t 1 && $(ps -o tty= -p "$$") == pts/* ]] || fail 'run from a pseudoterminal'
[[ -r /proc/sys/dev/tty/legacy_tiocsti && $(</proc/sys/dev/tty/legacy_tiocsti) == 0 ]] ||
    fail 'requires dev.tty.legacy_tiocsti=0'

home=/home/sandbox
agent=$home/.pi/agent
data=$home/.local/share
host_agent=$host_home/.pi/agent
host_share=$host_home/.local/share
args=(
    --unshare-all --unshare-user --disable-userns --share-net --die-with-parent
    --clearenv
    --ro-bind /usr /usr
    --proc /proc --dev /dev
    --perms 1777 --tmpfs /tmp
    --perms 0700 --tmpfs "$home"
    --bind "$project" /workspace
    --ro-bind "$script_dir/tmux.conf" /sandbox.tmux.conf
    --chdir /workspace
    --setenv HOME "$home"
    --setenv SHELL /bin/bash
    --setenv PATH "$agent/bin:$data/pi-node/current/bin:/usr/local/bin:/usr/bin:/bin"
    --setenv TERM "${TERM:-xterm-256color}"
    --setenv COLORTERM "${COLORTERM:-}"
    --setenv LANG "${LANG:-C.UTF-8}"
)
for path in /bin /lib /lib64 /etc/{ld.so.cache,passwd,group,nsswitch.conf,hosts,resolv.conf,ssl,pki}; do
    args+=(--ro-bind-try "$path" "$path")
done

# Make a managed Pi install available without sharing host auth, settings, or sessions.
if [[ -x $host_agent/bin/pi && -d $host_agent/install ]]; then
    args+=(--ro-bind "$host_agent/bin/pi" "$agent/bin/pi"
        --ro-bind "$host_agent/install" "$agent/install"
        --ro-bind-try "${XDG_DATA_HOME:-$host_share}/pi-node" "$data/pi-node")
fi

# Use installed Glowkin helpers when present, but keep their sockets sandbox-local.
signals=$host_share/glowkin-pi
if [[ -x $host_home/.local/bin/pi-tmux-signals && -f $signals/startup.tmux && -f $signals/extension.ts ]]; then
    args+=(--ro-bind "$host_home/.local/bin/pi-tmux-signals" "$home/.local/bin/pi-tmux-signals"
        --ro-bind "$signals" "$data/glowkin-pi"
        --ro-bind "$signals/extension.ts" "$agent/extensions/glowkin-signals.ts"
        --perms 0700 --dir "$home/.local/state/glowkin-pi/work")
fi

herd=$host_share/glowkin-tmux/herd.tmux
if [[ -x $host_home/.local/bin/tmux-herd-names && -f $herd ]]; then
    args+=(--ro-bind "$host_home/.local/bin/tmux-herd-names" "$home/.local/bin/tmux-herd-names"
        --ro-bind "$herd" "$data/glowkin-tmux/herd.tmux")
fi

exec bwrap "${args[@]}" -- /usr/bin/tmux -S /tmp/glowkin-tmux.sock -f /sandbox.tmux.conf new-session -s sandbox
