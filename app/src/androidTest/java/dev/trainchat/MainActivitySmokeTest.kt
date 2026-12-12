package dev.trainchat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Инструментированный smoke на настоящем устройстве/эмуляторе.
 *
 * Robolectric-тесты (`UiSmokeTest`) проверяют композицию на подменённой
 * платформе; здесь важно, что Activity реально создаётся, `AppGraph`
 * инициализируется, а Compose-дерево строится на настоящем Android.
 */
@RunWith(AndroidJUnit4::class)
class MainActivitySmokeTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun homeScreenOpens() {
        compose.onNodeWithText("TrainChat").assertIsDisplayed()
        compose.onNodeWithText("Смотреть вместе").assertIsDisplayed()
    }

    @Test
    fun bottomNavigationIsReachable() {
        compose.onNodeWithText("Начать").assertIsDisplayed()
        compose.onNodeWithText("Главная").assertIsDisplayed()
        compose.onNodeWithText("Комнаты").assertIsDisplayed()
        compose.onNodeWithText("Настройки").assertIsDisplayed()
    }
}
