package dev.lhrb.app.glowkin

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow

@Composable
internal fun DestinationScaffold(topBar: @Composable () -> Unit, content: @Composable (Modifier) -> Unit) {
    Scaffold(modifier = Modifier.fillMaxSize().imePadding(), topBar = topBar) { padding ->
        content(Modifier.padding(padding).consumeWindowInsets(padding))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppHeader(title: String, onBack: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_back), contentDescription = "Back to agents")
                }
            }
        },
        actions = actions,
    )
}
