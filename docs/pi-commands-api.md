# Pi prompt and skill commands

Android discovers commands for the open Pi chat. Glowkin does not expose built-ins (`/new`, `/resume`, `/tree`) or extension commands through this API. [New session](pi-new-session-api.md) and [History](pi-history-api.md) are separate chat actions. Command input stays on the phone and never edits or clears the shared draft. Existing chat and literal Send APIs are unchanged.

## HTTP (Android → Rust bridge)

Both routes are JSON `POST` requests under `/v1/workspace/`. Both require `--enable-pane-input` and the separate, default-off `--enable-pi-commands` flag. The bridge has no authentication; enable this only on a trusted network.

- `list-pi-commands`: request `{sessionId, generation, windowId, paneId, instanceId, bridgeRevision}`. `200` with `{commandRevision, commands}`. An empty list is supported. A command is `{name, kind, description}`; `name` is its exact Pi invocation without the leading slash, `kind` is `"prompt"` or `"skill"`, and `description` is a string (empty when absent). Only this metadata is exposed.
- `run-pi-command`: same target fields plus `{commandRevision, name, arguments}`. `204` means handed to Pi, not necessarily started or completed. No automatic replay. On uncertain delivery, tell the user to check the chat before acting again.

Both routes use existing pane/instance and bridge-revision checks, request limits, and error conventions. `403` = disabled; `404` = unsupported (including older bridges/extensions); `409` = target/revision changed, Pi busy/blocked, or command no longer available; `410` = confirmed exit; `503` = unavailable or uncertain. Invalid payloads get `400` (existing HTTP body/media limits still apply). No fallback to terminal injection or plain Send.

## NDJSON (bridge → live Pi extension socket)

- `{op:"listCommands", sessionId, generation, windowId, paneId, instanceId}` → `{status:"ok", commandRevision, commands}`.
- `{op:"runCommand", sessionId, generation, windowId, paneId, instanceId, commandRevision, name, arguments}` → `{status:"ok"}` on handoff. `conflict`/`blocked` map to HTTP `409`; `unavailable` (an unsupported op on an older extension) maps to `404`. A transport failure may be uncertain.

A command revision is an opaque 32-character lowercase hex token for this live Pi instance, separate from the draft revision. Lists return the current token. The extension requires the current token and consumes it before handoff; the next explicit run needs a fresh list. A rejection before handoff does not consume it. Names match `^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$`. Arguments are required, may be empty, and follow existing draft-text encoding and 16 KiB UTF-8 limits (not its revision/sync rules). Return at most 128 commands, each with a single-line description of at most 512 UTF-8 bytes and no control characters.

Pi uses its live catalog to both discover and revalidate the exact name. Exclude built-ins and any name that could dispatch an extension command, even when shadowing a prompt or skill. Only admit runs when the existing live target checks pass and Pi is idle, with no pending work or blocking editor state. Dispatch via Pi's prompt/skill expansion path without requesting queuing. Pi's extension API does not acknowledge preflight or expose it through `isIdle()`, so the idle check is a point-in-time admission check. Do not touch the shared draft. Keep normal Send literal.
