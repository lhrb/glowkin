package dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme

private val allProjects = ResumeChatUiState(ResumeScope.ALL_PROJECTS, chats = ResumeChatDemo.chats)
private val currentFolder = ResumeChatUiState(ResumeScope.CURRENT_FOLDER,
    chats = ResumeChatDemo.chats.filter { it.folder == ResumeScope.CURRENT_FOLDER.folder })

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
    ResumeChatScreen(ResumeChatUiState(ResumeScope.ALL_PROJECTS, loadFailed = true))
}

@Preview(name = "Open failure with retained query", widthDp = 360, heightDp = 720)
@Composable
private fun ResumeOpenErrorPreview() = GlowkinTheme {
    ResumeChatScreen(currentFolder.copy(query = "search", failedOpen = ResumeChatDemo.chats.first { it.id == "search" }))
}

@Preview(name = "Opening", widthDp = 360, heightDp = 720)
@Composable
private fun ResumeOpeningPreview() = GlowkinTheme {
    ResumeChatScreen(allProjects.copy(opening = ResumeChatDemo.chats.first()))
}
