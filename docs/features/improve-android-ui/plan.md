# Replace the Android terminal UI with Pi chat

Goal: Start the bridge on the PC, launch normal interactive Pi in tmux, then open that agent on the phone and send prompts and read replies in a ChatGPT-inspired conversation.

Decisions and assumptions: Android is a chat client, not a terminal. Remove the legacy workspace and terminal UI, including **Open shell**, raw keys, and all terminal fallbacks. Keep connection setup and recovery, the bridge's [v1 contract](../android-agent-control/connection-deployment.md#v1-http-contract), and Pi's independent PC use. Pi owns the conversation and shared draft.

Access: Keep the [trusted-network boundary](../android-agent-control/connection-deployment.md#scope-and-security). Any reachable peer can read chat, tool output, and unsent drafts. Enabling bridge input lets reachable peers edit drafts and still exposes the raw pane input API; removing its Android UI does not restrict network access. Android and the bridge do not log or persist chat or drafts.

| Outcome | Depends on | Status |
| --- | --- | --- |
| Skim tool results | Existing chat view | Done |
| Type into the shared draft | Existing chat view | Done |
| Send from Android on stock Pi and read the reply in the same conversation | Existing Pi chat | Ready |
| Open a live agent in a chat-only app with no terminal fallback | Existing chat view | — |
| [See agent activity by project](../android-agent-overview/plan.md) | Chat-only agent entry; fresh signals matched to exact panes | — |

Next: Send from Android on stock Pi and read the reply in the same conversation.

Review: Skim tool results: accepted

Send decision: The requester approved explicit manual recovery for unconfirmed sends on stock Pi. Never retry automatically. A patched Pi build remains out of scope.

## Review brief — Send from Android

- **Your call:** Run `implement docs/features/improve-android-ui/`.
- **What happened:** The requester approved manual recovery for unconfirmed sends. Phone Send is ready to implement. Until then, Android can edit the draft, but submitting from chat still requires the PC. Dictation remains deferred.
- **See it:** After implementation, type `Reply with hello` in Android and tap **Send**. Expect the prompt and reply in the same chat. If the outcome is unclear, expect **Send unconfirmed**, never an automatic retry. Not yet implemented or verified.

## PC setup

**Load `pi-chat` as an extension, not a wrapper.** Add the absolute path to [`pi-chat/extension.ts`](../../../pi-chat/extension.ts) to the `extensions` list in `~/.pi/agent/settings.json`. Keep existing entries and the extension's sibling files. For a one-off trial, run `pi -e /absolute/path/to/glowkin/pi-chat/extension.ts` instead. See [deployment and security](../android-agent-control/connection-deployment.md#pi-conversation-and-shared-draft).

1. On the Linux PC, run `./server/run-server.sh --bind <trusted-PC-IP>` from the repository root. The helper enables input; use it only on a restricted network. Run the bridge and Pi as the same OS user against the same tmux server.
2. In a single-pane window in the one tmux session served by the bridge, run `pi` with the extension loaded. The bridge can already be running when Pi starts.
3. In Android, connect to the PC IP on port `8787` and open the agent. The current build shares the draft but still submits on the PC and still has a terminal fallback.

## Skim tool results

Depends on: Existing Pi chat view.

### Outcome

Scan tool output without crowding out the conversation.

### Guarantees

- Tool results start collapsed with a short, ellipsized text preview when there is output. A subtle themed background and tool label distinguish them from agent replies in light and dark modes.
- An explicit **Expand** / **Collapse** control remains available without a gesture. Long-pressing inside an expanded result collapses it without scrolling back to its header or jumping to the latest message. Preserve Markdown and horizontal code scrolling when expanded.

### Scope boundary

Only tool-result presentation in the chat view. No composer changes, bridge protocol changes, phone Send, or legacy-route removal.

### Done when

- Open a real chat with short and very long tool outputs. Check the bounded previews, expand a long result, and long-press far from its header. Confirm it collapses near its own position and code blocks still scroll when expanded. Inspect the result at compact width, large text, and in light and dark modes.

### Verification and handoff

- Stock interactive Pi and the real bridge served short and long `read` results to Android on an emulator. A local fixture supplied model responses. Deep long-press collapsed the long result in place. No physical phone or hosted model was used.
- Four focused instrumentation tests passed, including explicit toggling, horizontal code scrolling, and follow behavior. Compact 320 dp at 1.5× font scale passed in both themes and was inspected visually. All 19 unit tests, debug lint, and the debug APK build passed.
- Full instrumentation passed 36 of 37 tests. `WorkspaceScreenTest#windowRowsKeepBridgeOrderAndDescribeWhatCanOpen` failed identically on clean `HEAD` on the same emulator.
- The tool label leads into the preview, with the conversation still the focal point. Expand is the primary action; long-press is a shortcut. A Material 3 surface groups the output. If collapse removes the scrolled-to content, the preview replaces it at the viewport top, subject to normal end-of-list bounds.

### Review

Try skimming and collapsing a long tool result without losing your place.

## Type into the shared draft

Android edits an ordinary multiline draft without submitting it. Keep credential autofill and saving disabled, request no personalized keyboard learning, and retain secure-window protection. Preserve revisions, PC conflict priority, read-only behavior, and reconciliation without replay.

### Verification and handoff

- Stock interactive Pi 1.6.0, the real bridge, and an Android emulator verified multiline typing without submission, read-only behavior, PC priority on a stale edit, and reconciliation without replay after unavailable and lost-response cases. The bridge used a private tmux socket.
- The native editor excludes its text from autofill and view-state saving, opts out of Content Capture on Android 11+, and requests no personalized keyboard learning. It leaves the existing secure-window protection intact. During routine sync it blocks buffer edits without restarting the keyboard. The live emulator confirmed both behaviors during a forced slow sync.
- Inspected the focused draft and **Send on PC** hint above the keyboard at 320 dp and 1.5× font scale in both themes. All 19 unit tests and all 41 instrumentation tests passed. Debug lint, app APK, and test APK builds passed.
- The requester confirmed the password manager no longer appears. Dictation is deferred by request: Gboard's mic is grayed out in Glowkin but works in Obsidian on the same phone. The cause is unknown; no experiment ran and no privacy protections changed.

## Carry forward

- Chat-only navigation must never show terminal output or raw controls, including on missing extensions, unsupported bridges, and confirmed exit. Distinguish an unavailable agent from an exited one. Never silently retarget a chat. Keep setup and recovery actionable and verify the live startup path plus independent v1 compatibility. Use a private socket for automated tmux verification (`tmp=$(mktemp -d)` and `tmux -S "$tmp/socket"` for every tmux command, including cleanup); point the test bridge at that socket.
- Existing evidence: Pi type checking, seven extension tests, Rust formatting/Clippy/builds and 15 non-tmux tests, and Android unit tests/lint/debug APK builds passed. An emulator used the real bridge with mock tmux/Pi to edit a draft and show tools and subagents. Draft conflict, wrong target, compaction, input-disabled, and lost-response behavior were exercised. Instrumentation passed 29/30; the targeted legacy reselection test passed after a fix, but a concurrent install interrupted the full rerun. No independent live structured-chat workflow or standalone Compose preview rendering was verified.
- Pi 1.6.0 and upstream `main` expose `sendUserMessage()` as fire-and-forget in an existing TUI. An HTTP timeout can mean either the request or just its response was lost. Even after handoff to Pi, idle can mean preflight is still pending, and working can mean unrelated work. The [upstream acknowledgement proposal](https://github.com/earendil-works/pi/issues/9236) was auto-closed. [Herdr documents the same ambiguity](https://herdr.dev/tui/docs/agent-automation/): its prompt wait observes activity, does not track individual turns, and recommends reading before retrying after a timeout.

## Send from Android on stock Pi and read the reply in the same conversation

Depends on: Existing Pi chat. Dictation and chat-only navigation are not prerequisites.

### Outcome

Tap **Send** on Android to submit the visible draft to the selected stock Pi conversation and read its reply in the same chat.

### Guarantees

- Send ordinary prompts only while Pi is idle. Use a structured extension call against the exact pane, Pi instance, and shown draft revision. Reject stale drafts, blocked or busy sessions, and input-disabled bridges. Do not silently retarget or submit an older draft while edits are syncing.
- Distinguish **Handed to Pi**, **Seen in chat**, and **Send unconfirmed**. Compare the attempted text with a new user message after the pre-send history position, not the previous bubble or activity alone. A match means the text is visible, not that the phone originated it. No match is not proof of failure.
- Never auto-resend. On uncertainty, refresh the same chat and offer **Review and resend** only as a deliberate new send after review, with a duplicate warning. Keep the attempted text available for review in memory; never overwrite a newer PC draft. Do not rely on Abort to undo tool effects. No durable outbox or automatic resend after restart.

### Scope boundary

Add structured Send to the existing chat, extension, and bridge without changing existing v1 behavior. Keep it behind the existing bridge input setting and document that reachable peers on an input-enabled bridge can also submit. No raw-key fallback, patched Pi, RPC replacement, dictation fixes, or navigation changes.

### Done when

- Use Android with stock interactive Pi and the real bridge on a private tmux socket. Send a typed draft, see the prompt and reply in the same chat, and verify Pi still works independently on the PC.
- Check stale revisions, wrong instances, read-only and busy states, and an unsupported bridge. Exercise lost responses before and after handoff. Confirm no automatic resend, no false confirmation, and no overwrite of a newer PC draft.
