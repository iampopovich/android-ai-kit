package io.github.iampopovich.aikit.sample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.iampopovich.aikit.ui.AiArtifactsScreen
import io.github.iampopovich.aikit.ui.AiChatScreen
import io.github.iampopovich.aikit.ui.AiContextSourceList
import io.github.iampopovich.aikit.ui.AiConversationsScreen
import io.github.iampopovich.aikit.ui.AiMemoryScreen
import io.github.iampopovich.aikit.ui.AiProfileList
import io.github.iampopovich.aikit.ui.AiSettingsScreen
import io.github.iampopovich.aikit.ui.AiSkillsScreen
import io.github.iampopovich.aikit.ui.ChatContextOptions
import io.github.iampopovich.aikit.ui.agentMemorySections
import io.github.iampopovich.aikit.ui.agentToolLabels

private enum class Screen { HOME, CHAT, CHATS, CONNECTION, MEMORY, SKILLS, ARTIFACTS }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as SampleApp
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Scaffold { insets -> Content(app, Modifier.padding(insets).consumeWindowInsets(insets)) }
            }
        }
    }
}

@Composable
private fun Content(app: SampleApp, modifier: Modifier) {
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    val back = { screen = if (screen == Screen.CHATS) Screen.CHAT else Screen.HOME }
    BackHandler(enabled = screen != Screen.HOME, onBack = back)
    when (screen) {
        Screen.HOME -> Home(app, modifier) { screen = it }
        Screen.CHAT -> AiChatScreen(
            controller = app.chat,
            onOpenSettings = { screen = Screen.CONNECTION },
            modifier = modifier,
            onBack = back,
            context = ChatContextOptions.Toggle("Use my reading list", listOf("your reading list", "your reading profile", "the assistant's notes about you")),
            suggestions = listOf("What should I read next?", "Add Dune to my list"),
            toolLabel = agentToolLabels(app.agent) { if (it == "add_book") "Add a book" else it },
            onOpenConversations = { screen = Screen.CHATS },
        )
        Screen.CHATS -> AiConversationsScreen(app.kit, app.chat, onOpen = { screen = Screen.CHAT }, onBack = back, modifier = modifier)
        Screen.CONNECTION -> AiSettingsScreen(app.kit, onBack = back, modifier = modifier)
        Screen.MEMORY -> AiMemoryScreen(app.kit, onBack = back, modifier = modifier, sections = agentMemorySections(app.agent))
        Screen.SKILLS -> AiSkillsScreen(app.kit, onBack = back, modifier = modifier)
        Screen.ARTIFACTS -> AiArtifactsScreen(app.kit, onBack = back, modifier = modifier)
    }
}

@Composable
private fun Home(app: SampleApp, modifier: Modifier, open: (Screen) -> Unit) {
    val books by app.books.collectAsStateWithLifecycle()
    Column(modifier.verticalScroll(rememberScrollState())) {
        books.forEach { ListItem(headlineContent = { Text(it.title) }, supportingContent = { Text(if (it.read) "Read" else "Not read yet") }) }
        HorizontalDivider()
        ListItem(headlineContent = { Text("Assistant") }, modifier = Modifier.clickable { open(Screen.CHAT) })
        ListItem(headlineContent = { Text("Connection") }, modifier = Modifier.clickable { open(Screen.CONNECTION) })
        ListItem(headlineContent = { Text("Memory") }, modifier = Modifier.clickable { open(Screen.MEMORY) })
        ListItem(headlineContent = { Text("Learned skills") }, modifier = Modifier.clickable { open(Screen.SKILLS) })
        ListItem(headlineContent = { Text("Saved results") }, modifier = Modifier.clickable { open(Screen.ARTIFACTS) })
        HorizontalDivider()
        AiProfileList(app.kit, app.profileFields)
        AiContextSourceList(app.kit, app.sources)
    }
}
