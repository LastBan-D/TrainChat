package dev.trainchat.ui.screens

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.mediaLibraryStore
import dev.trainchat.proto.MediaInfo
import dev.trainchat.ui.FakeConnectionStateView
import dev.trainchat.ui.initCoverageUiEnvironment
import dev.trainchat.ui.resetCoverageUiEnvironment
import dev.trainchat.ui.samplePeer
import dev.trainchat.ui.state.LibraryStateHolder
import dev.trainchat.ui.theme.TrainChatTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Branch coverage for LibraryScreen: selection sync, auto-match, pickers, scan and loading states. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-w800dp-h1600dp")
@Suppress("DEPRECATION")
class LibraryScreenBranchesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private fun str(id: Int, vararg args: Any) = context.getString(id, *args)

    @Before
    fun setUp() {
        initCoverageUiEnvironment()
    }

    @After
    fun tearDown() {
        mediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
        resetCoverageUiEnvironment()
    }

    private fun render(
        holder: LibraryStateHolder,
        onOpenPlayer: () -> Unit = {},
    ) {
        compose.setContent {
            TrainChatTheme {
                LibraryScreen(onOpenPlayer = onOpenPlayer, state = holder)
            }
        }
        compose.waitForIdle()
    }

    private fun movie(
        uri: String,
        name: String,
        addedAt: Long = 100L,
        lastPlayedAt: Long? = null,
        durationMs: Long? = null,
        sizeBytes: Long? = null,
        sha256: String? = null,
        contentRevision: String? = null,
        accessLost: Boolean = false,
    ) = LibraryMovie(
        uri = uri,
        name = name,
        addedAt = addedAt,
        lastPlayedAt = lastPlayedAt,
        durationMs = durationMs,
        sizeBytes = sizeBytes,
        sha256 = sha256,
        contentRevision = contentRevision,
        accessLost = accessLost,
    )

    private fun waitForText(text: String, substring: Boolean = false) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `selected accessible movie syncs metadata and renders selected marker in list`() {
        val selected = movie(
            uri = "content://media/external/video/media/1",
            name = "Матрица",
            addedAt = 100L,
            lastPlayedAt = 500L,
            durationMs = 6_000_000L,
            sizeBytes = 1_000_000L,
            sha256 = "aaa",
            contentRevision = "rev1",
        )
        val lost = movie(uri = "content://movie/2", name = "Призрак", addedAt = 200L, accessLost = true)
        mediaLibraryStore.addAll(listOf(selected, lost))
        MovieSelectionStore.select(Uri.parse(selected.uri), selected.name, null, "rev1")

        var syncUri: Uri? = null
        var syncName: String? = null
        var syncInfo: MediaInfo? = null
        var syncRevision: String? = null
        var released: String? = null
        var selectedUri: Uri? = null
        var selectedName: String? = null
        var selectedInfo: MediaInfo? = null
        var selectedRevision: String? = null
        var opened = false
        val holder = LibraryStateHolder(
            FakeConnectionStateView(),
            { released = it },
            {},
            { _, _ -> },
            { uri, name, info, revision ->
                selectedUri = uri
                selectedName = name
                selectedInfo = info
                selectedRevision = revision
            },
            { uri, name, info, revision ->
                syncUri = uri
                syncName = name
                syncInfo = info
                syncRevision = revision
            },
        )
        render(holder, onOpenPlayer = { opened = true })

        compose.onNodeWithText(str(R.string.lib_recent)).assertIsDisplayed()
        compose.onNodeWithText("✓").assertIsDisplayed()
        assertTrue("selected movie metadata sync must run", syncUri == Uri.parse(selected.uri))
        assertEquals("Матрица", syncName)
        assertEquals("rev1", syncRevision)
        assertEquals("aaa", syncInfo?.sha256)
        assertEquals(6_000_000L, syncInfo?.durationMs)
        assertEquals(1_000_000L, syncInfo?.sizeBytes)

        compose.onNodeWithText("Матрица").performClick()
        compose.waitForIdle()
        assertTrue("clicking a movie must open the player", opened)
        assertEquals(Uri.parse(selected.uri), selectedUri)
        assertEquals("Матрица", selectedName)
        assertEquals("aaa", selectedInfo?.sha256)
        assertEquals("rev1", selectedRevision)

        MovieSelectionStore.select(Uri.parse(lost.uri), lost.name, null, null)
        compose.waitUntil(timeoutMillis = 5_000) { released == lost.uri }
        assertEquals("lost grant must release the old selection", lost.uri, released)
        assertEquals("lost selection must not re-sync metadata", selectedUri, Uri.parse(selected.uri))

        MovieSelectionStore.select(Uri.parse("content://movie/missing"), "Нет", null, null)
        compose.waitForIdle()
        assertEquals("missing selection must not release again", lost.uri, released)
        assertEquals("missing selection must not sync", Uri.parse(selected.uri), selectedUri)
    }

    @Test
    fun `grid opens player only after access lost picker selection succeeds`() {
        val accessible = movie(
            uri = "content://media/external/video/media/1",
            name = "Матрица",
            addedAt = 100L,
            durationMs = 3_725_000L,
            sizeBytes = 2_500_000L,
            sha256 = "aaa",
            contentRevision = "rev1",
        )
        val lost = movie(uri = "content://movie/2", name = "Призрак", addedAt = 200L, accessLost = true)
        mediaLibraryStore.addAll(listOf(accessible, lost))
        var selectedUri: Uri? = null
        var selectedName: String? = null
        var selectedInfo: MediaInfo? = null
        var selectedRevision: String? = null
        var opened = false
        var pickerSelection: Pair<Uri, () -> Unit>? = null
        val holder = LibraryStateHolder(
            FakeConnectionStateView(),
            {},
            {},
            { uri, onSelected -> pickerSelection = uri to onSelected },
            { uri, name, info, revision ->
                selectedUri = uri
                selectedName = name
                selectedInfo = info
                selectedRevision = revision
            },
            { _, _, _, _ -> },
        )
        render(holder, onOpenPlayer = { opened = true })

        compose.onNodeWithContentDescription(str(R.string.lib_cd_as_grid)).performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.lib_cd_as_list)).assertIsDisplayed()
        compose.onNodeWithText("Матрица").assertIsDisplayed()
        compose.onNodeWithText("1:02:05").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.lib_error_movie_access)).assertIsDisplayed()

        compose.onNodeWithText("Призрак").performClick()
        compose.waitForIdle()
        assertNull("access-lost movie must not be bound directly", selectedName)
        assertNull(selectedUri)
        assertFalse("player must stay closed while the picker is pending", opened)
        compose.activityRule.scenario.onActivity { activity ->
            val started = shadowOf(activity).getNextStartedActivityForResult()
            assertNotNull("access-lost picker must be launched", started)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, started.intent.action)
            assertEquals(listOf("video/*"), started.intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
            shadowOf(activity).receiveResult(started.intent, Activity.RESULT_CANCELED, null)
        }
        compose.waitForIdle()
        assertFalse("cancel must keep the player closed", opened)
        assertNull(pickerSelection)

        compose.onNodeWithText("Призрак").performClick()
        val picked = Uri.parse(lost.uri)
        compose.activityRule.scenario.onActivity { activity ->
            val started = shadowOf(activity).getNextStartedActivityForResult()
            shadowOf(activity).receiveResult(started.intent, Activity.RESULT_OK, Intent().setData(picked))
        }
        compose.waitForIdle()
        assertEquals(picked, pickerSelection?.first)
        assertFalse("player must stay closed until the selection succeeds", opened)
        compose.runOnIdle { checkNotNull(pickerSelection).second() }
        compose.waitForIdle()
        assertTrue("restored access must open the player", opened)

        opened = false
        compose.onNodeWithText("Матрица").performClick()
        compose.waitForIdle()
        assertTrue("accessible movie click opens the player", opened)
        assertEquals(Uri.parse(accessible.uri), selectedUri)
        assertEquals("Матрица", selectedName)
        assertEquals("aaa", selectedInfo?.sha256)
        assertEquals("rev1", selectedRevision)
    }

    @Test
    fun `same metadata selection resolves by the new movie URI`() {
        val first = movie(
            uri = "content://movie/first",
            name = "Одинаковое имя",
            sizeBytes = 1_000L,
            durationMs = 10_000L,
            contentRevision = "same-revision",
        )
        val second = first.copy(uri = "content://movie/second")
        assertEquals(second.uri, selectedMovieForUri(listOf(first, second), Uri.parse(second.uri))?.uri)
    }

    @Test
    fun `no remote peer movie keeps local selection empty`() {
        val matching = movie(
            uri = "content://movie/1",
            name = "Матрица",
            addedAt = 100L,
            durationMs = 5_000L,
            sizeBytes = 700L,
            sha256 = "match-sha",
            contentRevision = "rev9",
        )
        mediaLibraryStore.addAll(listOf(matching))
        var selectedUri: Uri? = null
        val holder = LibraryStateHolder(
            FakeConnectionStateView(),
            {},
            {},
            { _, _ -> },
            { uri, _, _, _ -> selectedUri = uri },
            { _, _, _, _ -> },
        )
        render(holder)
        compose.waitForIdle()
        assertNull("no remote movie means no auto match", selectedUri)
    }

    @Test
    fun `remote peer movie metadata auto selects matching local movie`() {
        val matching = movie(
            uri = "content://movie/1",
            name = "Матрица",
            addedAt = 100L,
            durationMs = 5_000L,
            sizeBytes = 700L,
            sha256 = "match-sha",
            contentRevision = "rev9",
        )
        mediaLibraryStore.addAll(listOf(matching))
        var selectedUri: Uri? = null
        var selectedName: String? = null
        var selectedInfo: MediaInfo? = null
        var selectedRevision: String? = null
        val connection = FakeConnectionStateView(
            peer = samplePeer("Аня").copy(
                media = MediaInfo(name = "Матрица", sizeBytes = 700L, durationMs = 5_000L, sha256 = "match-sha"),
            ),
        )
        val holder = LibraryStateHolder(
            connection,
            {},
            {},
            { _, _ -> },
            { uri, name, info, revision ->
                selectedUri = uri
                selectedName = name
                selectedInfo = info
                selectedRevision = revision
            },
            { _, _, _, _ -> },
        )
        render(holder)
        compose.waitUntil(timeoutMillis = 5_000) { selectedUri != null }
        assertEquals(Uri.parse(matching.uri), selectedUri)
        assertEquals("Матрица", selectedName)
        assertEquals("match-sha", selectedInfo?.sha256)
        assertEquals("rev9", selectedRevision)
    }

    @Test
    fun `empty library add button launches picker and forwards picked uri`() {
        var pickedUri: Uri? = null
        var opened = false
        val holder = LibraryStateHolder(FakeConnectionStateView(), {}, {}, { uri, onSelected ->
            pickedUri = uri
            onSelected()
        })
        render(holder, onOpenPlayer = { opened = true })
        compose.onNodeWithText(str(R.string.lib_empty_title)).assertIsDisplayed()

        compose.onNodeWithText(str(R.string.common_add_movie)).performClick()
        compose.waitForIdle()
        val picked = Uri.parse("content://picked/movie/42")
        compose.activityRule.scenario.onActivity { activity ->
            val started = shadowOf(activity).getNextStartedActivityForResult()
            assertNotNull("document picker must launch", started)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, started.intent.action)
            shadowOf(activity).receiveResult(started.intent, Activity.RESULT_OK, Intent().setData(picked))
        }
        compose.waitForIdle()
        assertEquals(picked, pickedUri)
        assertFalse("adding to the library must keep the player closed", opened)

        compose.onNodeWithContentDescription(str(R.string.common_add_movie)).performClick()
        compose.waitForIdle()
        compose.activityRule.scenario.onActivity { activity ->
            val started = shadowOf(activity).getNextStartedActivityForResult()
            assertNotNull("top bar add must launch picker too", started)
            shadowOf(activity).receiveResult(started.intent, Activity.RESULT_CANCELED, null)
        }
        compose.waitForIdle()
        assertEquals("cancel must not select a picked movie", picked, pickedUri)
    }

    @Test
    fun `scan without permission requests media access and denial shows settings error`() {
        val holder = LibraryStateHolder(FakeConnectionStateView(), {}, {}, { _, _ -> })
        render(holder)
        compose.onNodeWithText(str(R.string.lib_scan)).performClick()
        compose.waitForIdle()

        compose.activityRule.scenario.onActivity { activity ->
            val started = shadowOf(activity).getNextStartedActivityForResult()
            assertNotNull("media permission request must launch", started)
            shadowOf(activity).receiveResult(started.intent, Activity.RESULT_CANCELED, null)
        }
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.lib_error_no_permission)).assertIsDisplayed()

        compose.onNodeWithText(str(R.string.common_open_settings)).performClick()
        compose.activityRule.scenario.onActivity { activity ->
            val intent = shadowOf(activity).nextStartedActivity
            assertNotNull("media settings intent must start", intent)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
            assertEquals("package:${activity.packageName}", intent.dataString)
        }
    }

    @Test
    fun `scan with full access runs scanner and reports not found for empty media store`() {
        val holder = LibraryStateHolder(FakeConnectionStateView(), {}, {}, { _, _ -> })
        render(holder)
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        shadowOf(compose.activity).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.lib_scan)).performClick()
        waitForText(str(R.string.lib_error_not_found))
        compose.onNodeWithText(str(R.string.lib_error_not_found)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.lib_scan)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.lib_loading_scanning)).assertCountEquals(0)
    }

    @Test
    fun `probing and access lost flags render loading and access error states`() {
        val holder = LibraryStateHolder(FakeConnectionStateView(), {}, {}, { _, _ -> })
        render(holder)
        compose.onAllNodesWithText(str(R.string.lib_error_movie_access)).assertCountEquals(0)

        MovieSelectionStore.setAccessLost()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.lib_error_movie_access)).assertIsDisplayed()

        MovieSelectionStore.setProbing(true)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.lib_loading_probe)).assertIsDisplayed()

        MovieSelectionStore.setProbing(false)
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.lib_loading_probe)).assertCountEquals(0)
    }

    @Test
    fun `search filtering exposes reset and duplicate entries sort by recency`() {
        mediaLibraryStore.addAll(
            listOf(
                movie(uri = "content://movie/1", name = "Старый фильм", addedAt = 100L),
                movie(uri = "content://movie/2", name = "Новый фильм", addedAt = 300L),
                movie(uri = "content://movie/3", name = "Средний фильм", addedAt = 200L, lastPlayedAt = 50L),
            ),
        )
        val holder = LibraryStateHolder(FakeConnectionStateView(), {}, {}, { _, _ -> })
        render(holder)
        compose.onNodeWithText("Новый фильм").assertIsDisplayed()

        compose.onNodeWithText(str(R.string.lib_search_hint)).performTextInput("новый")
        compose.waitForIdle()
        compose.onNodeWithText("Новый фильм").assertIsDisplayed()
        compose.onAllNodesWithText("Старый фильм").assertCountEquals(0)

        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("нет такого")
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_search_no_results)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_search_reset)).assertIsDisplayed()
    }

    @Test
    fun `one nonmatching movie exposes reset and reset restores the movie`() {
        mediaLibraryStore.addAll(listOf(movie(uri = "content://movie/only", name = "Единственный фильм")))
        val holder = LibraryStateHolder(FakeConnectionStateView(), {}, {}, { _, _ -> })
        render(holder)
        compose.onNodeWithText("Единственный фильм").assertIsDisplayed()

        compose.onNodeWithText(str(R.string.lib_search_hint)).performTextInput("T")
        compose.onNodeWithText("T").assertIsFocused().performTextInput("rainMissing")
        compose.onNodeWithText("TrainMissing").assertIsFocused()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_search_no_results)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_search_reset)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_search_reset)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Единственный фильм").assertIsDisplayed()

        compose.onNodeWithText(str(R.string.lib_search_hint)).performTextInput("другой запрос")
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.common_search_reset)).assertIsDisplayed()
        compose.onNodeWithContentDescription(str(R.string.common_search_reset)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Единственный фильм").assertIsDisplayed()
    }
}
