package dev.lhrb.app.glowkin.features.connection.domain

internal enum class PiCommandKind { PROMPT, SKILL }
internal data class PiCommand(val name: String, val kind: PiCommandKind, val description: String) {
    val invocation: String get() = "/$name"
}
internal data class PiCommandCatalog(val revision: String, val commands: List<PiCommand>)

internal enum class PiCommandFailure { DISABLED, UNSUPPORTED, STALE, EXITED, UNAVAILABLE, INVALID, BUSY }
internal sealed interface PiCommandList {
    data class Available(val catalog: PiCommandCatalog) : PiCommandList
    data class Failed(val failure: PiCommandFailure) : PiCommandList
}
internal sealed interface PiCommandRun {
    data object HandedToPi : PiCommandRun
    data object Uncertain : PiCommandRun
    data class Rejected(val failure: PiCommandFailure) : PiCommandRun
}

/** Phone-only input for one confirmed Pi conversation. Neither discovery nor review can run a command. */
internal class PiCommandComposer {
    class Discovery
    class Attempt(val revision: String, val command: PiCommand, val arguments: String)

    private sealed interface Input {
        val text: String
        data class Search(override val text: String) : Input
        data class Arguments(override val text: String, val command: PiCommand?) : Input
    }

    private var input: Input? = null
    private var browsing = false
    private var discovery: Discovery? = null
    private var listing: PiCommandList? = null
    private var revision: String? = null
    private var running: Attempt? = null
    private var outcome: PiCommandRun? = null

    data class View(
        val text: String?,
        val command: PiCommand?,
        val pickerOpen: Boolean,
        val searching: Boolean,
        val matches: List<PiCommand>,
        val emptyCatalog: Boolean,
        val loading: Boolean,
        val listFailure: PiCommandFailure?,
        val running: Boolean,
        val outcome: PiCommandRun?,
        val canRun: Boolean,
        val needsSelection: Boolean,
    ) {
        val blocksChatSend: Boolean get() = pickerOpen || text != null
        val detachedArguments: Boolean get() = text != null && !searching && command == null
        fun editorText(draft: String): String = if (blocksChatSend) text.orEmpty() else draft
    }

    private val pickerOpen: Boolean get() = browsing || input is Input.Search
    private val canRun: Boolean get() = !pickerOpen && running == null && revision != null &&
        (input as? Input.Arguments)?.let { it.command != null && isValidPiDraft(it.text) } == true

    val view: View get() {
        val search = input as? Input.Search
        val catalog = (listing as? PiCommandList.Available)?.catalog
        val query = if (browsing) "" else search?.text.orEmpty().removePrefix("/").takeWhile { !it.isWhitespace() }
        return View(input?.text, (input as? Input.Arguments)?.command, pickerOpen, search != null,
            catalog?.commands.orEmpty().filter { it.name.contains(query, ignoreCase = true) },
            catalog?.commands?.isEmpty() == true, discovery != null, (listing as? PiCommandList.Failed)?.failure,
            running != null, outcome, canRun, revision == null && input is Input.Arguments)
    }

    // Only a slash typed into an empty message field opens search. Existing drafts and pasted messages stay literal.
    fun edit(before: String, text: String, wasLocal: Boolean): Boolean {
        val current = input
        val local = current != null || browsing
        // The native editor can report one more change before the new mode renders.
        // Only a continued edit to a slash search just opened from that editor can cross modes.
        if (wasLocal != local && (wasLocal || current !is Input.Search || current.text != before)) return true
        if (!local && (before.isNotEmpty() || text != "/")) return false
        if (running != null) return true
        input = when {
            current is Input.Arguments -> if (text.isEmpty() && current.command == null) null else current.copy(text = text)
            text.startsWith('/') || browsing -> {
                browsing = false
                Input.Search(text)
            }
            else -> text.takeIf { it.isNotEmpty() }?.let { Input.Arguments(it, null) }
        }
        if (!pickerOpen) clearListing()
        return true
    }

    fun browse() {
        if (running == null) browsing = true
    }

    fun closePicker() {
        browsing = false
        if (input is Input.Search) input = null
        clearListing()
    }

    fun discover(): Discovery? {
        if (!pickerOpen || discovery != null || outcome == PiCommandRun.Uncertain) return null
        revision = null
        listing = null
        return Discovery().also { discovery = it }
    }

    fun listed(request: Discovery, result: PiCommandList) {
        if (request !== discovery) return
        discovery = null
        listing = result
    }

    fun select(command: PiCommand): Boolean {
        val catalog = (listing as? PiCommandList.Available)?.catalog ?: return false
        if (!pickerOpen || command !in view.matches) return false
        val arguments = when (val current = input) {
            is Input.Search -> current.text.takeIf { it.startsWith('/') }
                ?.dropWhile { !it.isWhitespace() }?.trimStart().orEmpty()
            is Input.Arguments -> current.text
            null -> ""
        }
        input = Input.Arguments(arguments, command)
        revision = catalog.revision
        outcome = null
        closePicker()
        return true
    }

    fun removeCommand() {
        if (running != null) return
        val arguments = input as? Input.Arguments ?: return
        input = arguments.text.takeIf { it.isNotEmpty() }?.let { Input.Arguments(it, null) }
        revision = null
    }

    fun begin(): Attempt? {
        if (!canRun) return null
        val arguments = input as Input.Arguments
        return Attempt(checkNotNull(revision), checkNotNull(arguments.command), arguments.text).also {
            revision = null
            running = it
            outcome = null
        }
    }

    fun finished(attempt: Attempt, result: PiCommandRun) {
        if (attempt !== running) return
        running = null
        outcome = result
        if (result == PiCommandRun.HandedToPi) input = null
    }

    fun restoreUncertainty() {
        invalidateRoute()
        outcome = PiCommandRun.Uncertain
    }

    fun reviewedChat() {
        if (outcome == PiCommandRun.Uncertain) outcome = null
    }

    fun invalidateRoute() {
        revision = null
        clearListing()
        if (pickerOpen) listing = PiCommandList.Failed(PiCommandFailure.STALE)
    }

    private fun clearListing() {
        discovery = null
        listing = null
    }
}
