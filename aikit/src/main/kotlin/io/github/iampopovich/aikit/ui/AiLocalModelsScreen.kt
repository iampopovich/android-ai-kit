package io.github.iampopovich.aikit.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.iampopovich.aikit.R
import io.github.iampopovich.aikit.core.AiKit
import io.github.iampopovich.aikit.local.LocalModelRoute

/**
 * Models on the phone: what fits this phone, download, speed test, "Use in chat". [AiSettingsScreen] opens it by
 * itself; a host needs it only for its own link. Empty when the host left the engine out ([AiKit.local]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun AiLocalModelsScreen(kit: AiKit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val parts = kit.local.parts ?: return
    Column(modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.aikit_local_title)) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.aikit_back)) } },
            windowInsets = WindowInsets(0),
        )
        LocalModelRoute(parts, Modifier.weight(1f))
    }
}
