# Android bridge deployment

Run `./server/run-server.sh --bind <PC-address>` on the PC. Add `--tmux-socket <absolute-path>` if the bridge should inventory a non-default tmux server. See the [custom socket example](../../../README.md#bridge-with-a-custom-tmux-socket).

The bridge serves unauthenticated HTTP. Bind to a trusted network and restrict reachable peers with firewall or Tailscale policy. Never expose it publicly. Reachable peers can see window and folder names and live Pi activity, and can read eligible pane contents. Enabling pane input also allows peers to type into eligible panes.

## v1 HTTP contract

Android polls `GET /v1/connection/snapshot` every two seconds in the overview. The protocol version stays at `1`. A ready workspace lists tmux windows with `id`, `name`, and an optional eligible `paneId`. Optional `folder` metadata contains a display `name` and a snapshot-local grouping `key`, not the full path.

A window with an eligible `paneId` can also include `activity`: `busy`, `idle`, `done`, `needs_input`, or `permission`. `done` means the run finished normally, not necessarily successfully. These labels do not change eligibility, authorize input, or replace chat state.

Install [Pi signals](../../../pi-tmux-signals/README.md) on the same tmux server the bridge inventories. No separate Android setup is needed. The bridge reads the receiver's leased `@glowkin-pi-signals` server option with inventory and matches state by exact pane ID. It omits activity when the receiver has no state for the pane, the lease has expired, or the state is malformed or unsupported. It also skips the option read if it would run a tmux `after-show-options` hook. Unread markers and acknowledgement stay local to the tmux chooser.

Missing or unrecognized activity means unknown, not idle. Older bridges and installations without Pi signals still provide the existing overview. The bridge drops activity before sacrificing folder grouping, pane IDs, inventory, or the input capability advertisement at the 64 KiB tmux-output and snapshot-response limits.
