# Use Pi from the phone without breaking the PC workflow

Goal: Use Android as a live keyboard and conversation view for the same Pi agent, then delegate work while away from home.

Working: The repository has structured chat reads, revision-checked shared-draft edits, and deliberate Send into an existing Pi TUI. Android polls every two seconds after each cycle and debounces draft edits by 300 ms. The user considers the integration a PoC, not usable. Code inspection is not product acceptance or end-to-end verification.

Current: Make the phone feel like a keyboard for the selected PC agent — Ready within the existing trusted-network boundary; planning only, not implementation authorization.

Recommended next: Build and try the live shared draft with an existing agent and the phone's existing text input. After acceptance, add only a demonstrated missing capability; there is no preselected second feature.

## Requirements and assumptions

- One human uses one device at a time. Both devices may remain connected.
- Draft text must become visible promptly in both directions while Android has the same agent open.
- Preserve the existing Pi TUI and its editor. Do not create a second independent conversation.
- Typing changes the draft; only explicit Send submits a prompt.
- Automatic concurrent merging is not a goal. Manual conflict resolution is acceptable.
- Use existing Pi agents first; new-session creation is out of scope.
- Keep existing identity, local socket permissions, input gating, size limits, and no-automatic-send-replay guarantees.

## Roadmap

| Observable outcome | Status | Prerequisite |
| --- | --- | --- |
| Type on either device and see the same draft promptly on the other | Current | Existing trusted connection and selected Pi TUI |

Tailscale connectivity and Android dictation are composed external capabilities, not Glowkin roadmap outcomes. Dictation compatibility is checked within the current outcome. Live response delivery, creating sessions, steering runs, and permission interaction are possible later needs, not commitments. Agent overview work remains in [its own plan](../android-agent-overview/plan.md) and does not block live input.

## Architectural direction

```text
Android editor / keyboard dictation
        ↕ selected-chat live connection
Rust bridge: network boundary and exact-target routing
        ↕ local Pi adapter
Pi extension: authoritative editor and conversation
        ↕
Existing Pi TUI / agent
```

Keep three responsibilities distinct within the current system, not three new services:

1. Connection: use the configured endpoint over the externally provided trusted network, select an exact agent, preserve input gating, and report connection state.
2. Shared draft: observe text, propose replacement text, acknowledge application, and expose stale edits.
3. Agent conversation: submit explicitly and observe messages/activity.

The Pi editor owns the accepted draft. Android renders typing locally immediately and learns when Pi has applied it. Keep local selection and IME composition local; do not mirror raw keys or cursor movements.

Use a persistent bidirectional channel as the default transport direction, with WebSocket as the ordinary candidate between Android and the bridge. The local adapter must also expose changes promptly; WebSocket around a two-second poll is not enough. Keep inventory refresh and history loading out of the draft hot path.

Prefer complete bounded draft replacements plus revision checks over per-keystroke operations or a CRDT. Preserve the latest pending local edit while an earlier edit is acknowledged. Continuous typing must make progress without waiting for a typing pause. Acknowledgements and echoed updates must not reset newer local text, cursor position, or keyboard composition. Let the builder choose bounded coalescing and observation mechanics based on measured behavior.

Separate draft state, explicit commands, and conversation events conceptually even if they share one connection. A lost Send acknowledgement is not permission to resend. Reconnect starts from a fresh snapshot of the same identity; do not add durable event replay yet.

Compose ordinary text input, the live draft path, and the existing Pi adapter rather than building a generic chat framework. Android dictation already produces text for this path and may be the permanent solution. Do not build or reserve an audio subsystem, transcription provider interface, or VPN integration.

Preserve the current HTTP contract while introducing live capability. Old combinations may retain polling or report that live mode needs an update; they must not silently appear live. Do not replace the TUI with a headless runtime for this outcome.

## Current outcome

Open an existing Pi agent on Android and use the phone as its keyboard, then continue typing at the PC without a manual refresh or device-switch action.

### Requirements

- Mirror ordinary text edits both ways while the same chat is open, including paste, deletion, multiline text, and keyboard-generated replacements.
- Render local input immediately. Remote echoes must not interrupt typing.
- Keep draft updates independent of full workspace/history refresh and assistant output volume.
- Show a clear distinction between applied, pending, and disconnected input without making routine status the focal point.
- Keep text editing separate from Send. Preserve existing explicit-send behavior and restrictions.
- Stop applying edits when the connection or target becomes invalid. Never follow a replacement agent silently.
- On stale edits, preserve unsent local text for explicit review while the screen remains alive; do not silently overwrite the PC. No automatic merging or new durable storage policy.
- On reconnect, read authoritative state before further mutations. Do not replay a possibly submitted prompt.
- Preserve existing limits, unsupported-editor behavior, and permission/compaction blocks with clear recovery.

### Boundaries

- One open chat and one active human writer; no all-agent streaming.
- No cursor synchronization, collaborative editor, CRDT, or editing leases.
- No offline send queue, durable draft history, background service, or notifications.
- No custom audio capture, audio streaming, transcription provider, or wake-word support.
- No new session creation, busy-agent controls, command expansion policy, or permission approvals.
- No public Internet exposure or new cloud relay.
- Existing conversation and Send must not regress. Live assistant-response delivery is not required for this outcome and has no scheduled follow-up.

### Verification

Use the actual Android app and Pi TUI, not just protocol fixtures:

1. Open a selected agent and type a real prompt on Android. Observe continuous updates in the PC editor during typing, not just after a pause.
2. Continue the draft on the PC. Observe updates on Android without reselecting or refreshing.
3. Try paste, newline, deletion, autocorrect, and the user's keyboard dictation. Check that echoes do not move the cursor or cancel composition.
4. Check updates during assistant output and with a large conversation. Input must not wait behind history processing.
5. Interrupt the connection with an unapplied edit, then reconnect. Verify visible disconnection, preserved reviewable local text, and no blind overwrite or submission.
6. Switch agents and restart the selected Pi instance. Verify late traffic cannot affect the replacement target.
7. Verify deliberate Send still submits only the chosen synchronized text and uncertain outcomes are not replayed.

Provisional performance target: after connection establishment on a healthy local network, aim for p95 input-to-visible latency below 150 ms in each direction during ordinary continuous typing. Record the measurement method and distribution, not just an average. This is a review target, not a measured result or a WAN guarantee. Separately report network RTT, application scheduling/queueing, and rendering costs where practical.

Human acceptance: the user can compose normally and says it feels like using the phone as a keyboard. Passing tests alone does not complete this outcome.

## Unknowns to resolve while building the current outcome

- **Pi editor observation:** the extension currently sees terminal input and can read/set editor text, but does not publish draft changes. Verify observation occurs after text mutation and catches paste, editor replacements, and relevant programmatic changes without replacing the editor. Raw terminal-input notifications are not themselves text-change events.
- **Echo and IME behavior:** establish that acknowledgements do not replace newer local text or interrupt composition. Test real dictation early; committed-text timing may be controlled by the keyboard rather than Glowkin.
- **Actual latency:** current delays are visible in code; actual bottlenecks are unmeasured. Include per-request tmux identity checks and local socket setup in measurement without removing safety checks to improve numbers.
- **Lifecycle:** test app background/foreground, Wi-Fi interruption, and Pi restart through the ordinary workflow. Keep this slice foreground-only rather than promising seamless background operation.
- **Deployment compatibility:** verify the installed Pi version and ordinary editor support. Existing HTTP send capability is opt-in. The README's linked `docs/features/android-agent-control/connection-deployment.md` is absent, so current deployment claims need verification against code and the real setup.

These are implementation and acceptance questions, not separate experiments. No standalone probe is authorized by this plan.

## Settled scope and external prerequisites

- The user accepted existing agents for the first version.
- The priority is the smallest usable integration, composed from simple parts without speculative extension points.

The current bridge is unauthenticated plaintext HTTP. Keep access restricted to authorized devices through external Tailscale access controls and appropriate bind/firewall rules; do not expose it publicly. Network access grants broader bridge powers than chat alone. These are deployment prerequisites, not features for Glowkin to implement.

## Deliberately deferred

- Durable offline work and background notifications: no planned work without a demonstrated need.
- Stronger send receipts and durable deduplication: revisit if manual reconciliation proves disruptive; never promise exactly-once execution today.
- Multiple users, shared cursors, automatic merge, multi-PC routing, and generic plugin frameworks: no present requirement.
- Perfect terminal parity: slash commands, permission UI, attachments, and specialized editors each need their own demonstrated use case and safety boundary.

## Evidence and limits

Planning used code inspection of `pi-chat/{extension,chat,socket}.ts`, Android connection/chat behavior, Rust bridge behavior, and existing tests. The implementation is snapshot/request-response based today. No implementation, tests, network probes, or product acceptance were performed for this plan.
