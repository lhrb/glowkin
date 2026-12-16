package dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import dev.lhrb.app.glowkin.features.resumechat.domain.ResumeScope
import dev.lhrb.app.glowkin.features.resumechat.domain.SavedChat
import dev.lhrb.app.glowkin.features.resumechat.domain.SavedChatFailure
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import java.time.Instant

private const val Folder = "/home/demo/workspace/glowkin"
private val chats = listOf(
    SavedChat("release", "Release checklist", "Review the Android release checklist before the next build.",
        Folder, Instant.parse("2026-03-12T10:24:00Z")),
    SavedChat("search", null, "Make search results easier to scan on a small screen.",
        Folder, Instant.parse("2026-03-11T16:08:00Z")),
    SavedChat("tests", "Garden layout tests", "Add tests for the spring planting calendar.",
        "/home/demo/workspace/garden-planner", Instant.parse("2026-03-11T09:52:00Z")),
    SavedChat("drafts", "Draft recovery", "Keep unsent text when the connection drops.",
        Folder, Instant.parse("2026-03-10T14:15:00Z"), alreadyOpen = true),
)
private val allProjects = ResumeChatUiState(ResumeScope.ALL_PROJECTS, chats = chats)
private val currentFolder = ResumeChatUiState(ResumeScope.CURRENT_FOLDER, folder = Folder, chats = chats.filter { it.folder == Folder })

@Preview(name = "All projects · light", widthDp = 360, heightDp = 720)
@Composable
private fun ResumeAllProjectsPreview() = GlowkinTheme(darkTheme = false) { ResumeChatScreen(allProjects) }

@Preview(name = "This folder · compact, large text, dark", widthDp = 320, heightDp = 600, fontScale = 1.6f)
@Composable
private fun ResumeCurrentFolderPreview() = GlowkinTheme(darkTheme = true) { ResumeChatScreen(currentFolder) }

@Preview(name = "Loading", widthDp = 360, heightDp = 720)
@Composable
private fun ResumeLoadingPreview() = GlowkinTheme { ResumeChatScreen(ResumeChatUiState(ResumeScope.ALL_PROJECTS)) }

@Preview(name = "No saved chats", widthDp = 360, heightDp = 720)
@Composable
private fun ResumeEmptyPreview() = GlowkinTheme { ResumeChatScreen(allProjects.copy(chats = emptyList())) }

@Preview(name = "No search matches", widthDp = 360, heightDp = 720)
@Composable
private fun ResumeNoMatchesPreview() = GlowkinTheme { ResumeChatScreen(allProjects.copy(query = "Unmatched query")) }

@Preview(name = "Draft blocks switching · compact, large text", widthDp = 320, heightDp = 600, fontScale = 1.6f)
@Composable
private fun ResumeBlockedPreview() = GlowkinTheme {
    ResumeChatScreen(currentFolder, blocker = "Go back and send or clear your draft before switching chats.")
}

@Preview(name = "Load failure and Retry", widthDp = 360, heightDp = 720)
@Composable
private fun ResumeLoadErrorPreview() = GlowkinTheme {
    ResumeChatScreen(ResumeChatUiState(ResumeScope.ALL_PROJECTS, loadFailure = SavedChatFailure.UNAVAILABLE))
}

@Preview(name = "Uncertain open with retained query", widthDp = 360, heightDp = 720)
@Composable
private fun ResumeOpenErrorPreview() = GlowkinTheme {
    ResumeChatScreen(currentFolder.copy(query = "search", recovery = ResumeRecovery.UNCERTAIN))
}

@Preview(name = "Opening", widthDp = 360, heightDp = 720)
@Composable
private fun ResumeOpeningPreview() = GlowkinTheme {
    ResumeChatScreen(allProjects.copy(opening = chats.first()))
}
