package dev.trainchat.ui.chat

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Drag-start/end transitions of the chat autoscroll follower. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class ChatAutoscrollCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `drag away stops following and drag at bottom resumes following`() {
        val listState = LazyListState()
        var followBottom: MutableState<Boolean>? = null
        compose.setContent {
            val follow = rememberChatAutoscroll(listState)
            SideEffect { followBottom = follow }
            LazyColumn(state = listState, modifier = Modifier.fillMaxWidth()) {
                items((1..80).map { "Сообщение $it" }) { message ->
                    Text(text = message, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        compose.waitForIdle()
        assertTrue(followBottom!!.value)

        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        compose.waitForIdle()
        assertFalse("dragging away from the end must stop following", followBottom!!.value)

        runBlocking { listState.scrollToItem(79) }
        compose.waitForIdle()
        compose.onNode(hasScrollAction()).performTouchInput { swipeUp() }
        compose.waitForIdle()
        assertTrue("reaching the bottom must resume following", followBottom!!.value)
    }
}
