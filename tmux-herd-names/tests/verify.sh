#!/usr/bin/env bash
set -euo pipefail

product=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
tmp=$(mktemp -d)
t() { tmux -S "$tmp/socket" "$@"; }
cleanup() {
  t kill-server >/dev/null 2>&1 || true
  rm -rf -- "$tmp"
}
trap cleanup EXIT

cargo build --quiet --locked --manifest-path "$product/Cargo.toml" --target-dir "$tmp/target"
export HOME=$tmp/home SHELL=/bin/sh
bin=$HOME/.local/bin/tmux-herd-names
install -Dm755 "$tmp/target/debug/tmux-herd-names" "$bin"
name() { t display-message -p -t "$1" '#{window_name}'; }
pane() { t display-message -p -t "$1" '#{pane_id}'; }
label() { t show-options -pqv -t "$1" @glowkin-name; }
new() { t new-window -dP -F '#{window_id}' -t "$1:" "${@:2}"; }
split() { t split-window -dP -F '#{pane_id}' -t "$1"; }
expect() {
  if [[ $1 != "$2" ]]; then
    printf 'Expected <%s>, got <%s>\n' "$2" "$1" >&2
    exit 1
  fi
}

# The first new-session loads the hook and names its own window.
t -f "$product/herd.tmux" new-session -ds one
expect "$(name @0)" Pip
expect "$(label %0)" Pip

# Simulate a pre-install pane and a default-named window that grouping must not touch.
t set-option -pu -t %0 @glowkin-name
t rename-window -t one: seed
t set-window-option -g automatic-rename off
t set-window-option -u -t one: automatic-rename
t new-session -ds two -n Pip
t set-option -p -t "$(pane @1)" @glowkin-name existing
t set-hook -g 'after-new-window[18765]' 'set-option -sq @other-hook ran'
t source-file "$product/herd.tmux"
t source-file "$product/herd.tmux"
t new-session -ds grouped -t one
expect "$(name @0)" seed
expect "$(label %0)" ''
t kill-session -t grouped
t rename-window -t @0 seed
t new-session -ds fresh
expect "$(name fresh:)" Moss
expect "$(label "$(pane fresh:)")" Moss  # Prefer the new PC name even though Pip is free.
t kill-session -t fresh
t new-session -ds group-leader -t new-group
expect "$(name group-leader:)" Moss
expect "$(label "$(pane group-leader:)")" Moss
t kill-session -t group-leader
t new-session -ds named -n custom
expect "$(name named:)" custom
expect "$(label "$(pane named:)")" Pip
t kill-session -t named
t set-window-option -g automatic-rename on

# An inherited option is not a pane label and must not reserve a roster name.
t set-option -gw @glowkin-name Pip
explicit=$(new two -n Fern)
first=$(new one)
expect "$(name "$first")" Moss
expect "$(label "$(pane "$first")")" Moss
expect "$(name "$explicit")" Fern
expect "$(label "$(pane "$explicit")")" Pip
expect "$(label %0)" ''
expect "$(name @0)" seed
expect "$(name @1)" Pip
expect "$(t show-options -sv @other-hook)" ran
t rename-window -t "$first" custom
second=$(new two)
expect "$(name "$first")" custom
expect "$(label "$(pane "$first")")" Moss
expect "$(name "$second")" Moss
expect "$(label "$(pane "$second")")" Fern
t kill-window -t "$second"
t set-window-option -g automatic-rename off
expect "$(name "$(new one)")" Moss

# Fill the remaining 13 slots from both sessions at once.
workers=()
for i in {1..13}; do
  session=one
  (( i % 2 )) || session=two
  new "$session" > "$tmp/window-$i" &
  workers+=("$!")
done
for worker in "${workers[@]}"; do wait "$worker"; done
for i in {1..13}; do name "$(<"$tmp/window-$i")"; done > "$tmp/names"
expect "$(sort -u "$tmp/names" | wc -l)" 13
t set-window-option -g automatic-rename on
expect "$(t list-windows -a -F '#{automatic-rename}' | sort -u)" 0
expect "$(t list-windows -a -F '#{window_name}' | sort -u | wc -l)" 18
fallback=$(new two)
expect "$(t display-message -p -t "$fallback" '#{automatic-rename}')" 1
fallback_pane=$(pane "$fallback")
[[ $(label "$fallback_pane") =~ ^Pip-[0-9]+$ ]]

# A detached split must name the new pane, not the active pane in that window.
parent=$(pane "$explicit")
child=$(split "$parent")
expect "$(pane "$explicit")" "$parent"
expect "$(label "$parent")" Pip
child_label=$(label "$child")
expect "$child_label" "Pip-$((${child#%} + 1))"

# Mix window and split hook clients; every live, eligible pane keeps a unique label.
workers=()
for i in {1..4}; do
  (window=$(new two -n parallel); split "$(pane "$window")" > /dev/null) &
  workers+=("$!")
  split "$(pane "$(<"$tmp/window-$i")")" > /dev/null &
  workers+=("$!")
done
for worker in "${workers[@]}"; do wait "$worker"; done
pane_ids=$(t list-panes -a -F '#{pane_id}' | sort -u)
while read -r id; do
  [[ $id != %0 ]] || continue
  value=$(label "$id")
  [[ -n $value ]]
  printf '%s\n' "$value"
done <<< "$pane_ids" > "$tmp/labels"
expect "$(sort -u "$tmp/labels" | wc -l)" "$(wc -l < "$tmp/labels")"

t join-pane -d -s "$child" -t "$first"
expect "$(t display-message -p -t "$child" '#{window_id}')" "$first"
expect "$(label "$child")" "$child_label"
"$bin" "$tmp/socket" "$child"
expect "$(label "$child")" "$child_label"
expect "$(name "$first")" custom
expect "$(name "$explicit")" Fern

t kill-window -t "$(<"$tmp/window-1")"
mv -- "$bin" "$tmp/helper-disabled"
opened=$(t new-window -dP -F 'opened #{window_id}' -t two:)
expect "${opened%% *}" opened
expect "$(t display-message -p -t "${opened#* }" '#{automatic-rename}')" 1
expect "$(label "$(split "$(pane "${opened#* }")")")" ''
printf '%s\n' 'tmux herd names verified'
