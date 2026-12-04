# Pi conversation history

**Chat | History | Changes** keeps navigation in the open Pi conversation. History shows branch points and the current position. Continuing uses Pi's native `/tree` navigation within the same session. It does not revert files, start another session, or type into the terminal. Pi can restore a selected user message to the editor as a draft. Optional summarization uses Pi's configured model to summarize the branch being left.

## HTTP

Both JSON `POST` routes are under `/v1/workspace/`. Both require the default-off `--enable-pi-history` flag because inactive branches can contain sensitive text. Navigation also requires `--enable-pane-input`. Use only on trusted networks. Both use the targeted Pi chat fields `sessionId`, `generation`, `windowId`, `paneId`, `instanceId`, and `bridgeRevision` and the existing target, origin, and request checks.

- `list-pi-history` returns `200` with `{revision, currentId, nodes, navigation?}`. Each node is `{id, parentId, label}`. There are at most 512 nodes, oldest first, with parents preceding their children. `parentId` and `currentId` are null or refer to a returned node. The display is a bounded projection, not a session export. IDs match `[A-Za-z0-9_-]{1,64}`. Labels are short single-line previews, at most 256 UTF-8 bytes.
- `navigate-pi-history` also takes `{revision, nodeId, summarize, operationId}`. `revision` is the latest displayed history revision. The phone generates `operationId`; both tokens are 32 lowercase hex characters. `204` confirms admission, not completion. The phone reads history to reconcile the operation and does not retry the mutation automatically.

`navigation`, when present, records the latest admitted operation as `{id, state}`. Match the ID before interpreting `pending`, `succeeded`, `cancelled`, or `uncertain`. On success, refresh Chat in the same instance and show what Pi actually loaded. If completion cannot be confirmed, use **Check again** to read the outcome without sending another navigation request.

`400` means invalid input; `403` means disabled or browser-origin headers; `404` means unsupported; `409` means stale target/revision or blocked; `410` means confirmed exit; `503` means unavailable or uncertain.

## Pi socket and admission

`listHistory` returns `{status:"ok", ...snapshot}`. `navigateHistory` takes the same navigation fields and returns `{status:"ok"}` on admission. The bridge sends the existing socket target fields without `bridgeRevision`. `conflict`/`blocked` map to `409`, `unavailable` to `404`.

Only admit navigation for a listed point on the live revision. Pi must be idle with no queued work, no blocking editor state, and an exactly empty shared draft. Summarization requires a model. Recheck state before using Pi's command-context navigation API. Serialize remote session mutations during navigation and let Pi own its normal tree hooks and draft behavior. A PC `/tree` navigation invalidates the displayed revision; chat's existing history reset applies to both local and remote navigation.
