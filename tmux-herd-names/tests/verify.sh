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
bin=$tmp/target/debug/tmux-herd-names

label() { t show-options -pqv -t "$1" @glowkin-name; }
field() { t display-message -p -t "$1" "#{${2}}"; }
expect() {
  if [[ $1 != "$2" ]]; then
    printf 'Expected <%s>, got <%s>\n' "$2" "$1" >&2
    exit 1
  fi
}
window_name() {
  local actual
  for _ in {1..50}; do
    actual=$(field "$1" window_name)
    [[ $actual != "$2" ]] || return 0
    sleep .05
  done
  expect "$actual" "$2"
}

first=$(tmux -S "$tmp/socket" -f /dev/null new-session -dPs one -F '#{pane_id}')
second=$(t split-window -dP -t "$first" -F '#{pane_id}')
terminal=$(t split-window -dP -t "$first" -F '#{pane_id}')
other=$(t new-session -dPs two -n custom -F '#{pane_id}')
t set-option -gw automatic-rename-format normal
t select-pane -t "$first" -T 'Original; ##{pane_id}'
t select-pane -t "$second" -T 'Other title'
t set-option -p -t "$second" allow-set-title on
expect "$(label "$first")" ''
expect "$(label "$second")" ''
expect "$(label "$terminal")" ''
window_name "$first" normal

generation=$(t display-message -p -t "$first" '#{pid}-#{start_time}')
first_token=0123456789abcdef0123456789abcdef
second_token=fedcba9876543210fedcba9876543210
herd() { "$bin" "$1" "$tmp/socket" "$2" "$generation" "${3:-$first_token}"; }

# Reject a stale server identity and ignore inherited labels when allocating.
"$bin" start "$tmp/socket" "$first" "${generation%-*}-1" "$first_token" || true
expect "$(label "$first")" ''
t set-option -gw @glowkin-name Pip
herd start "$first"
expect "$(label "$first")" Pip
expect "$(field "$first" pane_title)" Pip
window_name "$first" Pip
t set-option -gwu @glowkin-name

# A replacement in the same pane keeps the name. The old instance cannot clear it.
replacement=abcdef0123456789abcdef0123456789
herd start "$first" "$replacement"
herd stop "$first" || true
expect "$(label "$first")" Pip
first_token=$replacement

# A split agent gets its own title, but focusing it does not rename the window.
herd start "$second" "$second_token"
expect "$(label "$second")" Moss
expect "$(field "$second" pane_title)" Moss
t select-pane -t "$second"
window_name "$second" Pip
herd stop "$first" "$second_token" || true
expect "$(label "$first")" Pip
window_name "$first" Pip

# Pi (and other programs) may emit OSC titles after the lifecycle hook.
t send-keys -t "$first" -l "printf '\\033]0;App title\\007'; tmux -S '$tmp/socket' set-option -p -t '$first' @title-test done"
t send-keys -t "$first" Enter
for _ in {1..50}; do
  [[ $(t show-options -pqv -t "$first" @title-test) != done ]] || break
  sleep .05
done
expect "$(t show-options -pqv -t "$first" @title-test)" done
expect "$(field "$first" pane_title)" Pip

herd stop "$first"
expect "$(label "$first")" ''
expect "$(field "$first" pane_title)" 'Original; #{pane_id}'
expect "$(t show-options -pqv -t "$first" allow-set-title)" ''
expect "$(label "$second")" Moss
window_name "$second" Moss
t select-pane -t "$second" -T 'My pane'
herd stop "$second" "$second_token"
expect "$(label "$second")" ''
expect "$(field "$second" pane_title)" 'My pane'
expect "$(t show-options -pqv -t "$second" allow-set-title)" on
window_name "$second" normal
expect "$(t show-options -wqv -t "$second" automatic-rename-format)" ''
expect "$(label "$terminal")" ''

# Existing and mid-run manual names (including a rename to the same name) win.
herd start "$other"
expect "$(field "$other" pane_title)" Pip
window_name "$other" custom
herd stop "$other"
window_name "$other" custom
t set-option -w -t "$first" automatic-rename-format 'Local #{window_index}; name'
herd start "$first"
window_name "$first" Pip
t rename-window -t "$first" Pip
herd start "$second" "$second_token"
herd stop "$first"
window_name "$second" Pip
herd stop "$second" "$second_token"
window_name "$second" Pip
expect "$(field "$second" automatic-rename)" 0
expect "$(t show-options -wqv -t "$second" automatic-rename-format)" 'Local #{window_index}; name'

# Concurrent starts use one roster across sessions and get unique overflow labels.
panes=("$other")
for i in {1..17}; do
  session=one
  (( i % 2 )) || session=two
  panes+=("$(t new-window -dP -t "$session:" -F '#{pane_id}')")
done
workers=()
for id in "${panes[@]}"; do
  herd start "$id" &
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
expect "$(sort -u "$tmp/labels" | wc -l)" 18
expect "$(grep -v '^Pip-' "$tmp/labels" | sort | paste -sd ' ' -)" \
  'Bramble Clover Fawn Fern Finch Lark Moss Moth Nettle Newt Otter Pip Tansy Thistle Wisp Wren'
window_name "$other" custom
expect "$(label "$terminal")" ''
printf '%s\n' 'tmux agent herd names verified'
