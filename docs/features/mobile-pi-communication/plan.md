# Live Android ↔ Pi draft

Goal: Type on either device and see the same draft promptly on the other.

Working: Android reads the existing Pi TUI conversation, edits its draft by revision, and supports explicit Send. Chat polls every two seconds after each cycle; Android debounces draft edits by 300 ms.

Current: Stream the selected agent’s draft both ways — Ready.

Recommended next: `/implement docs/features/mobile-pi-communication/plan.md`

## Roadmap

- Stream the selected agent’s draft both ways — current. Choose any follow-up after real use.

## Current outcome

Open an existing Pi agent on Android. Start a prompt on either device and continue it on the other without refreshing or switching input modes.

**Requirements**

- Stream draft updates end to end independently of workspace and conversation polling. Show local typing immediately and remote edits during continuous typing, not just after a pause.
- Pi owns the accepted draft. Prefer bounded text replacements with revision checks over raw keystrokes or merge logic. Observe actual editor changes, including paste and programmatic edits, without replacing Pi’s editor.
- Distinguish pending, applied, and disconnected input. Acknowledgements and echoes must not clobber newer text, move the cursor, or interrupt Android keyboard composition.
- On stale edits or disconnection, keep unapplied phone text available for manual recovery while the chat screen remains alive. Do not silently overwrite Pi. On reconnect, read fresh state for the same target before accepting mutations. Never apply late edits to another pane or replacement Pi instance.
- Preserve the existing HTTP contract, exact-target checks, input gating, local socket permissions, size limits, and editor/activity blocks. Keep conversation reads and explicit Send working. Typing never submits; never replay an uncertain Send.

**Boundaries**

- One foreground chat, one human editing on one device at a time, and an existing Pi TUI. No automatic merging, cursor sync, durable draft storage, offline replay, or live response streaming.
- Android dictation is ordinary text input. Tailscale supplies remote connectivity outside Glowkin. Keep the unauthenticated bridge restricted to trusted devices; do not expose it publicly.

**Verification**

Follow the [Android instructions](../../../android/AGENTS.md).

- **JVM:** Check sync states, continuous typing, and delayed acks or echoes preserving newer text. Exercise stale edits, disconnect/reconnect, agent switches, and Pi restarts. Verify recoverable text, fresh same-target state before writes, no blind overwrite or late edits, and explicit Send without replay.
- **Real adapters:** Verify the stream, HTTP compatibility (conversation and Send), and existing target, input, socket, size, and editor/activity safeguards.
- **Android instrumentation:** Verify editor/lifecycle wiring, stable focus, cursor and composition through sync, and visible recovery text while the chat is open.
- **Real workflow:** Hand off a real draft mid-typing in both directions. Try paste, deletion, multiline text, autocorrect, and phone dictation. Check that long history and assistant output don’t slow updates. Report the method and measured input-to-visible latency (local p95 target: under 150 ms each way). Accept when it feels like using the phone as a keyboard.
