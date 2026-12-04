# Pi chat model and reasoning settings

Pi owns the live session settings. The Android composer reads them when its picker is open and sends one explicit change at a time. Neither action edits the draft, submits a prompt, or changes defaults for new Pi sessions.

## HTTP

JSON `POST` routes under `/v1/workspace/`: `read-pi-model-settings` and `set-pi-model-settings`. Both require `--enable-pane-input` and the existing chat target fields `{sessionId, generation, windowId, paneId, instanceId, bridgeRevision}`. Older peers can leave the picker unavailable without affecting chat.

Both return `200` with `{revision, models, model, effort, efforts}`. `models` is an ordered array of `{provider, id, name}`; `model` is the current object of that shape or `null` (it need not be listed). `effort` is Pi's current thinking level string; `efforts` is the supported thinking level string array for `model`, empty when no model is selected. `revision` is an opaque 32-character lowercase hex string covering the live settings and options. A set adds `{revision, change}`; `change` is either `{kind:"model", provider, id}` or `{kind:"effort", effort}`. No automatic replay; reread after rejection or uncertain delivery. Error mapping follows chat actions: `400` invalid, `403` disabled, `404` unsupported, `409` stale or busy, `410` exited, `503` unavailable or uncertain.

## Live Pi socket

Same bodies without `bridgeRevision`, with `op:"readModelSettings"` or `op:"setModelSettings"`. Success adds `status:"ok"` to the HTTP response fields. `unavailable` for an unsupported operation maps to `404`; `conflict`/`blocked` map to `409`. Use the live pane/instance checks for both and reject mutation while Pi is busy, queued, or the editor/history is blocked.

Use Pi's available catalog, restricted to live scoped models in scope order when nonempty (as in Ctrl+P). Apply any scoped thinking preference when switching models. Use Pi's supported thinking levels (as in its thinking cycle). Revalidate the revision and the requested choice against Pi before changing settings. Return freshly confirmed values after Pi applies the change. Send only provider, ID, and name for models. Identifiers and effort strings must be nonempty and at most 256 UTF-8 bytes; names are at most 512 bytes. Keep replies within the existing socket response limit.

## Manual check

Start Pi with two available models scoped via `--models`, preferably with different supported effort levels. Compare the picker with Ctrl+P and Pi's thinking-cycle shortcut. Switch a model and effort from Android and verify both on the PC. Change them on the PC while the picker is open and verify Android updates. Confirm the shared draft is unchanged and that a busy session rejects changes.
