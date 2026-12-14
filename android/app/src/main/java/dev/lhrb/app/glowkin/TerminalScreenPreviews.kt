package dev.lhrb.app.glowkin

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.TerminalPane
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.TerminalStatus
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme

@Preview(name = "Terminal · light", widthDp = 390, heightDp = 740, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Preview(name = "Terminal · dark", widthDp = 390, heightDp = 740, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun TerminalOutputPreview() = TerminalPreview(
    """
        ~/website ${'$'} ./scripts/serve.sh
        Starting dev server…
        Listening on http://127.0.0.1:8080
        GET / 200  12ms
        Server stopped.
    """.trimIndent(),
)

@Preview(name = "Terminal · compact, large text", widthDp = 320, heightDp = 420, fontScale = 1.4f)
@Composable
private fun TerminalCommandPreview() {
    val path = "/home/dev/workspaces/website-redesign/deployment/staging-overrides"
    TerminalPreview(output = "${'$'} pwd\n$path", draft = "./scripts/serve.sh", workingDirectory = path)
}

@Preview(name = "Terminal · no path", widthDp = 320, heightDp = 420)
@Composable
private fun TerminalWithoutPathPreview() = TerminalPreview(output = "${'$'} echo 'Ready'\nReady", workingDirectory = null)

@Composable
private fun TerminalPreview(output: String, draft: String = "", workingDirectory: String? = "/home/dev/website") {
    GlowkinTheme {
        TerminalScreen(
            workingDirectory = workingDirectory,
            pane = TerminalPane(output, TerminalStatus.LIVE, draft),
            showInput = true,
            canInput = true,
            onEdit = {},
            onSubmit = {},
            onKey = {},
            onBack = {},
        )
    }
}
