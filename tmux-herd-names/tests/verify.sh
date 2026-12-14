#!/usr/bin/env bash
set -euo pipefail

product=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
tmp=$(mktemp -d)
t() { tmux -N -S "$tmp/socket" "$@"; }
cleanup() {
  t kill-server >/dev/null 2>&1 || true
  rm -rf -- "$tmp"
}
trap cleanup EXIT

cargo build --quiet --locked --manifest-path "$product/Cargo.toml" --target-dir "$tmp/target"
export HOME=$tmp/home SHELL=/bin/sh
bin=$HOME/.local/bin/tmux-herd-names
install -Dm755 "$tmp/target/debug/tmux-herd-names" "$bin"

label() { t show-options -pqv -t "$1" @glowkin-name; }
marker() { t set-option -p -t "$1" @glowkin-chat "$2"; }
allocate() { "$bin" "$tmp/socket" "$1" "$2" "$3"; }
windows() { t list-windows -a -F '#{window_id} #{window_name} #{automatic-rename}' | sort; }
expect() {
  if [[ $1 != "$2" ]]; then
    printf 'Expected <%s>, got <%s>\n' "$2" "$1" >&2
    exit 1
  fi
}

first=$(tmux -S "$tmp/socket" -f /dev/null new-session -dPs one -F '#{pane_id}')
second=$(t split-window -dP -t "$first" -F '#{pane_id}')
expect "$(t display-message -p -t one: '#{pane_id}')" "$first"
expect "$(label "$first")" ''
expect "$(label "$second")" ''
original_windows=$(windows)

generation=$(t display-message -p -t "$first" '#{pid}-#{start_time}')
active=active:0123456789abcdef0123456789abcdef
replacement=active:fedcba9876543210fedcba9876543210

# Inherited options are neither active registrations nor reserved pane names.
t set-option -gw @glowkin-chat "$active"
t set-option -gw @glowkin-name Pip
allocate "$first" "$generation" "$active"
expect "$(label "$first")" ''
t set-option -gwu @glowkin-chat

marker "$first" "$active"
allocate "$first" "${generation%-*}-1" "$active"
expect "$(label "$first")" ''
allocate "$first" "$generation" "$replacement"
expect "$(label "$first")" ''
allocate "$first" "$generation" "$active"
expect "$(label "$first")" Pip

marker "$second" "$active"
allocate "$second" "$generation" "$active"
allocate "$second" "$generation" "$active"
expect "$(label "$second")" Moss
expect "$(windows)" "$original_windows"

# Simulate Pi releasing the first pane and replacing the second registration.
t set-option -pu -t "$first" @glowkin-chat \; set-option -pu -t "$first" @glowkin-name
marker "$second" "$replacement"
allocate "$first" "$generation" "$active"
expect "$(label "$first")" ''
allocate "$second" "$generation" "$replacement"
expect "$(label "$second")" Moss  # Keep the existing name even though Pip is free.

# Concurrent registrations share one roster across sessions and get unique overflow labels.
other=$(t new-session -dPs two -n custom -F '#{pane_id}')
panes=("$other")
for i in {1..16}; do
  session=one
  (( i % 2 )) || session=two
  panes+=("$(t new-window -dP -t "$session:" -F '#{pane_id}')")
done
original_windows=$(windows)
workers=()
for id in "${panes[@]}"; do
  (marker "$id" "$active"; allocate "$id" "$generation" "$active") &
  workers+=("$!")
done
for worker in "${workers[@]}"; do wait "$worker"; done
for id in "${panes[@]}"; do
  value=$(label "$id")
  case $value in
    Pip-*) expect "$value" "Pip-$((${id#%} + 1))" ;;
    *) [[ -n $value ]] ;;
  esac
  printf '%s\n' "$value"
done > "$tmp/labels"
printf '%s\n' "$(label "$second")" >> "$tmp/labels"
expect "$(sort -u "$tmp/labels" | wc -l)" 18
expect "$(grep -v '^Pip-' "$tmp/labels" | sort | paste -sd ' ' -)" \
  'Bramble Clover Fawn Fern Finch Lark Moss Moth Nettle Newt Otter Pip Tansy Thistle Wisp Wren'
expect "$(windows)" "$original_windows"
expect "$(label "$first")" ''
printf '%s\n' 'tmux agent herd names verified'
