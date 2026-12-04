# Git changes from Pi chat

The bridge serves these endpoints only with `--enable-git-changes`. The flag is off by default and independent of pane input. On a trusted network, reachable peers can read diffs and create local commits. The Pi extension does not execute Git commands.

Both endpoints accept the same string fields as a targeted Pi chat request: `sessionId`, `generation`, `windowId`, `paneId`, `bridgeRevision`, and `instanceId`. The bridge verifies the target and resolves the worktree from the pane on the PC. The phone never supplies a repository directory.

- `POST /v1/workspace/read-git-changes` returns `200` with `worktree`, `branch`, `revision`, and `files` (an array of `{path, diffLines}`). The revision is opaque to the client.
- `POST /v1/workspace/commit-git-changes` also takes `revision`, `paths` (selected paths from the review), and `message`. It returns `204` on success. Selection commits whole files and leaves unrelated staged changes alone. The bridge does not push.

The bridge supports bounded UTF-8 text changes, including new files, on a named branch with an existing commit. Repositories in an active Git operation or with unsupported index features, filters, or submodules must be handled on the PC. The bridge refuses commits when commit hooks or signing are configured rather than bypassing them.

A `404` means the feature is not available. On `409`, refresh and review the current changes. On `413` or `422`, the review or request exceeds a limit or Git cannot complete the operation. On a transport or server failure, the commit outcome may be unknown. Refresh before deciding whether to commit again; never retry a commit automatically.
