package dev.lhrb.app.glowkin.features.connection.domain

internal data class PiChangesTarget(
    val endpoint: Endpoint,
    val pane: PaneTarget,
    val bridgeRevision: String,
    val instanceId: String,
)

internal data class GitChangedFile(val path: String, val diffLines: List<String>)

internal data class GitChangesSnapshot(val worktree: String, val branch: String, val revision: String, val files: List<GitChangedFile>)

internal data class GitCommit(val revision: String, val paths: List<String>, val message: String)

internal enum class GitChangesFailure { UNSUPPORTED, STALE, REJECTED, TOO_LARGE, UNAVAILABLE }

internal sealed interface GitChangesRead {
    data class Available(val snapshot: GitChangesSnapshot) : GitChangesRead
    data class Failed(val failure: GitChangesFailure) : GitChangesRead
}

internal enum class GitChangesRequest { REFRESH, COMMIT }

/** A commit always consumes the reviewed snapshot. Only a fresh read can authorize another. */
internal data class PiGitChanges(
    val target: PiChangesTarget,
    val snapshot: GitChangesSnapshot? = null,
    val paths: Set<String> = emptySet(),
    val message: String = "",
    val request: GitChangesRequest? = null,
    val readFailure: GitChangesFailure? = null,
    val commitFailure: GitChangesFailure? = null,
    val committed: Boolean = false,
) {
    fun select(shown: GitChangesSnapshot, selected: Set<String>): PiGitChanges =
        if (request == null && snapshot === shown) copy(paths = shown.files.map { it.path }.filter { it in selected }.toSet()) else this

    fun commit(shown: GitChangesSnapshot): GitCommit? =
        if (request == null && snapshot === shown && paths.isNotEmpty() && message.isNotBlank()) {
            GitCommit(shown.revision, shown.files.map { it.path }.filter { it in paths }, message)
        } else null

    fun refreshing() = copy(snapshot = null, paths = emptySet(), request = GitChangesRequest.REFRESH, readFailure = null)

    fun afterRefresh(read: GitChangesRead) = when (read) {
        is GitChangesRead.Available -> copy(snapshot = read.snapshot, request = null)
        is GitChangesRead.Failed -> copy(readFailure = read.failure, request = null)
    }

    fun committing() = copy(snapshot = null, paths = emptySet(), request = GitChangesRequest.COMMIT,
        commitFailure = null, committed = false)

    fun afterCommit(failure: GitChangesFailure?) = copy(
        request = null, message = if (failure == null) "" else message,
        commitFailure = failure, committed = failure == null,
    )
}
