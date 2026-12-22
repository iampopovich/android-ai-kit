package io.github.iampopovich.aikit.local

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.iampopovich.aikit.core.AiKit
import io.github.iampopovich.aikit.core.AiKitConfig
import io.github.iampopovich.aikit.core.AiStores
import io.github.iampopovich.aikit.core.LlmProviderKind
import io.github.iampopovich.aikit.core.ReversingCipher
import io.github.iampopovich.aikit.ui.AiSettingsScreen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** One kit, two kinds of inference: the choice of the user decides who answers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp")
class LocalAiTest {
    @get:Rule val compose = createComposeRule()
    private val kit = AiKit.create(RuntimeEnvironment.getApplication(), AiKitConfig(stores = AiStores(cipher = ReversingCipher)))
    private val parts = kit.local.parts!!
    private val model = LocalModel("model-custom-x-1", "x.litertlm", "Tiny", "", null, 10, null, false, ModelOrigin.CUSTOM_FILE, "", "", "file")

    @After fun tearDown() = kit.close()

    private suspend fun choose() {
        parts.models.add(model)
        parts.store.activate(model.packId, BackendKind.CPU)
    }

    private fun waitFor(text: String) = compose.waitUntil(5_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun `the chosen model answers, the cloud connection waits untouched`() = runBlocking {
        assertNull(kit.engine.provider())
        kit.settings.save(LlmProviderKind.OPENAI, "gpt", null, "sk-1")
        assertEquals("OPENAI", kit.engine.provider()?.key)
        choose()
        val local = kit.engine.provider()!!
        assertTrue(local.onDevice)
        assertEquals("Tiny (CPU)", local.model)
        assertEquals(local, kit.connection.first())
        assertFalse(kit.engine.limits().toolCalls)
        kit.local.stopUsing()
        assertEquals("OPENAI", kit.connection.first()?.key)
        assertTrue(kit.settings.settings.first()!!.hasKey)
    }

    @Test
    fun `on device is offered next to the providers and shown when it is in use`() {
        compose.setContent { MaterialTheme { AiSettingsScreen(kit, onBack = {}) } }
        waitFor("OpenRouter")
        compose.onNodeWithText("On device").performClick()
        compose.onAllNodesWithText("Check connection").fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
        compose.onNodeWithText("Choose a model").assertIsDisplayed()
        runBlocking { choose() }
        waitFor("On device · Tiny")
        compose.onNodeWithText("Not connected").assertIsDisplayed()
        compose.onNodeWithText("Stop using").performClick()
        waitFor("OpenRouter")
    }
}
