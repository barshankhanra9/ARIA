package app.nocturne.player

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.net.Uri
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.nocturne.player.data.audio.EditableTagPayload
import app.nocturne.player.data.audio.LyricsRepository
import app.nocturne.player.data.audio.TagAndLyricsEngine
import app.nocturne.player.data.db.AriaDatabase
import app.nocturne.player.data.db.DownloadedTrackEntity
import app.nocturne.player.data.downloads.OfflineDownloadManager
import app.nocturne.player.data.model.AnimationIntensity
import app.nocturne.player.data.model.ArtworkShape
import app.nocturne.player.data.model.AudioEngineTelemetry
import app.nocturne.player.data.model.DownloadQuality
import app.nocturne.player.data.model.LrcLine
import app.nocturne.player.data.model.LyricsData
import app.nocturne.player.data.model.LyricsSource
import app.nocturne.player.data.model.NetworkSpeedTier
import app.nocturne.player.data.model.OnlineAlbumPage
import app.nocturne.player.data.model.OnlineArtistPage
import app.nocturne.player.data.model.OnlineAudioStream
import app.nocturne.player.data.model.OnlineProviderType
import app.nocturne.player.data.model.OnlineSearchFilter
import app.nocturne.player.data.model.OnlineSearchPage
import app.nocturne.player.data.model.OnlineStreamResolution
import app.nocturne.player.data.model.OnlineTrack
import app.nocturne.player.data.model.PaperAccent
import app.nocturne.player.data.model.StreamingQuality
import app.nocturne.player.data.model.ThemeMode
import app.nocturne.player.data.model.UserSettings
import app.nocturne.player.data.online.OnlineDependencies
import app.nocturne.player.data.online.OnlineMusicProvider
import app.nocturne.player.data.online.OnlineProviderManager
import app.nocturne.player.data.online.StreamQualitySelector
import app.nocturne.player.playback.PlaybackRuntimeBus
import app.nocturne.player.ui.components.DownloadQualityBottomSheet
import app.nocturne.player.ui.screens.SettingsScreen
import app.nocturne.player.ui.theme.ModernPaperTheme
import app.nocturne.player.widget.NewspaperWidgetRenderer
import app.nocturne.player.widget.NewsprintWidgetKind
import app.nocturne.player.widget.SundayBroadsheetWidgetProvider
import app.nocturne.player.widget.TypewriterLyricEngine
import app.nocturne.player.widget.WidgetPlaybackState
import app.nocturne.player.widget.WidgetStatePrefs
import app.nocturne.player.widget.WidgetUpdater
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadsAndTypewriterWidgetTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun streamQualitySelector_preferDownloadContainer_picksM4aOrMp3AtExactBitrate() {
        val streams = listOf(
            OnlineAudioStream(
                url = "https://cdn.example/96.webm",
                bitrateKbps = 96,
                mimeType = "audio/webm",
                codec = "opus",
                formatLabel = "WEBM · 96k",
                expiresAtMs = 0L
            ),
            OnlineAudioStream(
                url = "https://cdn.example/96.m4a",
                bitrateKbps = 96,
                mimeType = "audio/mp4",
                codec = "mp4a.40.2",
                formatLabel = "M4A · 96k",
                expiresAtMs = 0L
            ),
            OnlineAudioStream(
                url = "https://cdn.example/160.webm",
                bitrateKbps = 160,
                mimeType = "audio/webm",
                codec = "opus",
                formatLabel = "WEBM · 160k",
                expiresAtMs = 0L
            ),
            OnlineAudioStream(
                url = "https://cdn.example/160.mp3",
                bitrateKbps = 160,
                mimeType = "audio/mpeg",
                codec = "mp3",
                formatLabel = "MP3 · 160k",
                expiresAtMs = 0L
            ),
            OnlineAudioStream(
                url = "https://cdn.example/320.webm",
                bitrateKbps = 320,
                mimeType = "audio/webm",
                codec = "opus",
                formatLabel = "WEBM · 320k",
                expiresAtMs = 0L
            ),
            OnlineAudioStream(
                url = "https://cdn.example/320.m4a",
                bitrateKbps = 320,
                mimeType = "audio/mp4",
                codec = "mp4a.40.2",
                formatLabel = "M4A · 320k",
                expiresAtMs = 0L
            )
        )

        val low = StreamQualitySelector.selectBestAudioStream(
            streams = streams,
            speedTier = NetworkSpeedTier.FAST_UNMETERED,
            preferWebmOpus = true,
            preferredQuality = StreamingQuality.LOW_96,
            preferDownloadContainer = true
        )
        val med = StreamQualitySelector.selectBestAudioStream(
            streams = streams,
            speedTier = NetworkSpeedTier.FAST_UNMETERED,
            preferWebmOpus = true,
            preferredQuality = StreamingQuality.MEDIUM_160,
            preferDownloadContainer = true
        )
        val high = StreamQualitySelector.selectBestAudioStream(
            streams = streams,
            speedTier = NetworkSpeedTier.SLOW_OR_METERED,
            preferWebmOpus = true,
            preferredQuality = StreamingQuality.HIGH_320,
            preferDownloadContainer = true
        )

        assertEquals("https://cdn.example/96.m4a", low?.url)
        assertEquals("https://cdn.example/160.mp3", med?.url)
        assertEquals("https://cdn.example/320.m4a", high?.url)

        val estBytes320 = StreamQualitySelector.estimateDownloadBytes(200_000L, StreamingQuality.HIGH_320, 1)
        val estBytes96 = StreamQualitySelector.estimateDownloadBytes(200_000L, StreamingQuality.LOW_96, 1)
        assertTrue(estBytes320 > estBytes96)
        assertTrue(StreamQualitySelector.formatEstimatedSize(estBytes320).startsWith("~"))
    }

    @Test
    fun settingsScreen_downloadQualitySelector_defaultsToAskAndUpdatesSelection() {
        assertEquals(DownloadQuality.ASK_EVERY_TIME, UserSettings().downloadQuality)

        var currentSettings by mutableStateOf(UserSettings())
        composeRule.setContent {
            ModernPaperTheme(
                themeMode = ThemeMode.PAPER_LIGHT,
                accent = PaperAccent.TERRACOTTA,
                paperTextureIntensity = 0.5f,
                artworkShape = ArtworkShape.PHOTO_PRINT,
                animationIntensity = AnimationIntensity.FULL,
                fontScaleMultiplier = 1.0f
            ) {
                SettingsScreen(
                    settings = currentSettings,
                    telemetry = AudioEngineTelemetry(),
                    onUpdateSettings = { reducer -> currentSettings = reducer(currentSettings) },
                    onOpenEqualizer = {},
                    onRescanLibrary = {},
                    onPickMusicFolder = {},
                    onRemoveSafFolder = {},
                    onToggleExcludeFolder = {},
                    onExportBackup = {},
                    onImportBackup = {}
                )
            }
        }

        composeRule.onNodeWithTag("settings_screen_list")
            .performScrollToNode(hasTestTag("download_quality_summary"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("download_quality_MEDIUM_160")
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()
        assertEquals(DownloadQuality.MEDIUM_160, currentSettings.downloadQuality)

        composeRule.onNodeWithTag("download_quality_LOW_96").performClick()
        composeRule.waitForIdle()
        assertEquals(DownloadQuality.LOW_96, currentSettings.downloadQuality)

        composeRule.onNodeWithTag("download_quality_HIGH_320").performClick()
        composeRule.waitForIdle()
        assertEquals(DownloadQuality.HIGH_320, currentSettings.downloadQuality)

        composeRule.onNodeWithTag("settings_screen_list")
            .performScrollToNode(hasTestTag("widget_sharp_corners_switch"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("download_quality_summary")
            .assertIsDisplayed()
            .assertTextContains("High — 320kbps / Best", substring = true)
    }

    @Test
    fun downloadQualityBottomSheet_selectsBitrateAndSaveDefaultOption() {
        var confirmedQuality: StreamingQuality? = null
        var savedAsDefault = false

        composeRule.setContent {
            ModernPaperTheme(
                themeMode = ThemeMode.PAPER_LIGHT,
                accent = PaperAccent.TERRACOTTA,
                paperTextureIntensity = 0.5f,
                artworkShape = ArtworkShape.PHOTO_PRINT,
                animationIntensity = AnimationIntensity.FULL,
                fontScaleMultiplier = 1.0f
            ) {
                DownloadQualityBottomSheet(
                    title = "Paper Moon",
                    subtitle = "Midnight Press",
                    totalDurationMs = 210_000L,
                    trackCount = 1,
                    onDismiss = {},
                    onConfirmDownload = { quality, remember ->
                        confirmedQuality = quality
                        savedAsDefault = remember
                    }
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("download_quality_bottom_sheet").assertIsDisplayed()
        composeRule.onNodeWithText("Low — 96kbps").assertIsDisplayed()
        composeRule.onNodeWithText("Medium — 160kbps").assertIsDisplayed()
        composeRule.onNodeWithText("High — 320kbps / Best").assertIsDisplayed()

        composeRule.onNodeWithTag("download_quality_option_MEDIUM_160")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.onNodeWithTag("download_quality_remember_row")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.onNodeWithTag("download_quality_confirm_btn")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()

        assertEquals(StreamingQuality.MEDIUM_160, confirmedQuality)
        assertTrue(savedAsDefault)
    }

    @Test
    fun tagAndLyricsEngine_embedsId3v23IntoMp3_andMp4IlstWithShiftedStco() {
        val tempDir = ApplicationProvider.getApplicationContext<Application>().cacheDir
        val fakePngArt = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
        val payload = EditableTagPayload(
            title = "Gazette Nocturne",
            artist = "The Quartet",
            album = "Ink & Cotton",
            albumArtist = "The Quartet",
            genre = "JioSaavn",
            year = 2026,
            trackNumber = 1,
            discNumber = 1,
            composer = "",
            lyrics = "[00:02.00]Morning headlines arrive on warm paper",
            artworkBytes = fakePngArt
        )

        // 1. MP3 ID3v2.3 embedding
        val mp3File = File(tempDir, "test_tag_embed.mp3")
        try {
            val mp3AudioPayload = ByteArray(128) { 0xFF.toByte() }
            mp3File.writeBytes(mp3AudioPayload)

            val mp3Ok = TagAndLyricsEngine.embedMetadataTagsIntoLocalFile(mp3File, "audio/mpeg", payload)
            assertTrue(mp3Ok)
            val taggedMp3 = mp3File.readBytes()
            val headerStr = String(taggedMp3, 0, 3, StandardCharsets.ISO_8859_1)
            assertEquals("ID3", headerStr)
            val latinDump = String(taggedMp3, StandardCharsets.ISO_8859_1)
            assertTrue(latinDump.contains("TIT2"))
            assertTrue(latinDump.contains("TPE1"))
            assertTrue(latinDump.contains("TALB"))
            assertTrue(latinDump.contains("USLT"))
            assertTrue(latinDump.contains("APIC"))
            assertTrue(latinDump.contains("image/png"))
            assertTrue(taggedMp3.size > mp3AudioPayload.size + 128)
        } finally {
            mp3File.delete()
        }

        // 2. MP4/M4A moov/udta/meta/ilst embedding with moov before mdat -> verify stco offset shifting
        val m4aFile = File(tempDir, "test_tag_embed.m4a")
        try {
            val ftypBox = makeBox("ftyp", "M4A ".toByteArray(StandardCharsets.ISO_8859_1) + ByteArray(8))
            val mdatPayload = ByteArray(64) { 0x5A }
            val mdatBox = makeBox("mdat", mdatPayload)

            // Placeholder stco offset pointing to mdat payload; recalculate once moov size is known
            fun buildMoov(stcoOffset: Int): ByteArray {
                val stcoBody = ByteArrayOutputStream().apply {
                    write(ByteArray(4)) // version + flags
                    write(beInt(1)) // entry count = 1
                    write(beInt(stcoOffset))
                }.toByteArray()
                val stco = makeBox("stco", stcoBody)
                val stbl = makeBox("stbl", stco)
                val minf = makeBox("minf", stbl)
                val mdia = makeBox("mdia", minf)
                val trak = makeBox("trak", mdia)
                val mvhd = makeBox("mvhd", ByteArray(24))
                return makeBox("moov", mvhd + trak)
            }

            val draftMoov = buildMoov(0)
            val initialStcoOffset = ftypBox.size + draftMoov.size + 8 // start of mdat data
            val originalMoov = buildMoov(initialStcoOffset)
            val originalMp4 = ftypBox + originalMoov + mdatBox

            m4aFile.writeBytes(originalMp4)
            val mp4Ok = TagAndLyricsEngine.embedMetadataTagsIntoLocalFile(m4aFile, "audio/mp4", payload)
            assertTrue(mp4Ok)

            val updatedMp4 = m4aFile.readBytes()
            val delta = updatedMp4.size - originalMp4.size
            assertTrue(delta > 0)

            val updatedText = String(updatedMp4, StandardCharsets.ISO_8859_1)
            assertTrue(updatedText.contains("udta"))
            assertTrue(updatedText.contains("meta"))
            assertTrue(updatedText.contains("hdlr"))
            assertTrue(updatedText.contains("ilst"))
            assertTrue(updatedText.contains("covr"))
            assertTrue(String(updatedMp4, StandardCharsets.UTF_8).contains("Gazette Nocturne"))
            assertTrue(String(updatedMp4, StandardCharsets.UTF_8).contains("Morning headlines arrive"))

            // Verify stco chunk offset was shifted by exact moov growth delta so player seeks remain valid
            val stcoMarker = "stco".toByteArray(StandardCharsets.ISO_8859_1)
            val stcoPos = indexOfBytes(updatedMp4, stcoMarker)
            assertTrue(stcoPos > 0)
            val shiftedOffset = ByteBuffer.wrap(updatedMp4, stcoPos + 12, 4).int
            assertEquals(initialStcoOffset + delta, shiftedOffset)
        } finally {
            m4aFile.delete()
        }
    }

    @Test
    fun offlineDownloadManager_requestsExactQualityUrl_embedsTags_andMapsPublicContentUri() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AriaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val server = MockWebServer()
        try {
            val mp3FramePayload = ByteArray(1024) { 0x44 }
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "audio/mpeg")
                    .setBody(Buffer().write(mp3FramePayload))
            )
            server.start()

            val lowUrl = server.url("/stream_96.mp3").toString()
            val medUrl = server.url("/stream_160.mp3").toString()
            val highUrl = server.url("/stream_320.mp3").toString()

            val fakeProvider = object : OnlineMusicProvider {
                override val providerType = OnlineProviderType.JIOSAAVN
                override val supportsPagination = false
                override suspend fun search(query: String, filter: OnlineSearchFilter, pageToken: String?) =
                    OnlineSearchPage(query = query, providerUsed = OnlineProviderType.JIOSAAVN)
                override suspend fun suggestions(query: String) = emptyList<String>()
                override suspend fun trending() = emptyList<OnlineTrack>()
                override suspend fun fetchArtist(artistIdOrUrl: String) =
                    OnlineArtistPage(artistIdOrUrl, "Artist", "", providerType = OnlineProviderType.JIOSAAVN)
                override suspend fun fetchAlbumOrPlaylist(albumIdOrUrl: String) =
                    OnlineAlbumPage(albumIdOrUrl, "Album", "Artist", "", providerType = OnlineProviderType.JIOSAAVN)

                override suspend fun resolveStream(
                    track: OnlineTrack,
                    speedTier: NetworkSpeedTier
                ): OnlineStreamResolution = resolveStream(track, speedTier, null, false)

                override suspend fun resolveStream(
                    track: OnlineTrack,
                    speedTier: NetworkSpeedTier,
                    preferredQuality: StreamingQuality?,
                    preferDownloadContainer: Boolean
                ): OnlineStreamResolution {
                    val candidates = listOf(
                        OnlineAudioStream(lowUrl, 96, "audio/mpeg", "mp3", "MP3 · 96k", Long.MAX_VALUE),
                        OnlineAudioStream(medUrl, 160, "audio/mpeg", "mp3", "MP3 · 160k", Long.MAX_VALUE),
                        OnlineAudioStream(highUrl, 320, "audio/mpeg", "mp3", "MP3 · 320k", Long.MAX_VALUE)
                    )
                    val chosen = StreamQualitySelector.selectBestAudioStream(
                        streams = candidates,
                        speedTier = speedTier,
                        allowedLoopbackOrigin = server.url("/").toString(),
                        preferredQuality = preferredQuality,
                        preferDownloadContainer = preferDownloadContainer
                    ) ?: candidates.last()
                    return OnlineStreamResolution(
                        track = track,
                        streams = candidates,
                        selectedStream = chosen,
                        resolvedBy = OnlineProviderType.JIOSAAVN
                    )
                }
            }

            val manager = OnlineProviderManager(
                providers = mapOf(OnlineProviderType.JIOSAAVN to fakeProvider),
                httpClient = OkHttpClient(),
                allowLoopbackForTests = true
            )
            val lyricsRepo = LyricsRepository(
                context = app,
                db = db,
                remoteConfigRepository = OnlineDependencies.getRemoteConfigRepository(app)
            )
            val downloadManager = OfflineDownloadManager(
                context = app,
                db = db,
                providerManager = manager,
                lyricsRepository = lyricsRepo,
                httpClient = OkHttpClient()
            )

            val track = OnlineTrack(
                id = "jiosaavn:dl160",
                sourceId = "dl160",
                providerType = OnlineProviderType.JIOSAAVN,
                providerLabel = "JioSaavn",
                sourceUrl = "https://www.jiosaavn.com/song/test/dl160",
                title = "Newsprint Echoes",
                artist = "The Broadsheet Quartet",
                album = "Morning Edition",
                durationMs = 192_000L,
                thumbnailUrl = null
            )

            val ok = downloadManager.downloadTrackInternal(track, preferredQuality = StreamingQuality.MEDIUM_160)
            assertTrue(ok)

            val recorded = server.takeRequest()
            assertEquals("/stream_160.mp3", recorded.path)

            val saved = db.offlineDownloadDao().getCompletedTrackOnce(track.id)
            assertNotNull(saved)
            assertEquals(160, saved?.bitrateKbps)
            assertEquals("audio/mpeg", saved?.mimeType)

            // Verify entityToOfflineTrack maps MediaStore content:// URIs into Music/ARIA folder metadata cleanly
            assertEquals(
                "The Broadsheet Quartet - Newsprint Echoes.m4a",
                OfflineDownloadManager.buildPublicFileName("The Broadsheet Quartet", "Newsprint Echoes", "m4a")
            )
            val publicEntity = DownloadedTrackEntity(
                trackId = "jiosaavn:pub99",
                sourceId = "pub99",
                providerType = OnlineProviderType.JIOSAAVN.name,
                providerId = "jiosaavn",
                providerLabel = "JioSaavn",
                title = "Newsprint Echoes",
                artist = "The Broadsheet Quartet",
                album = "Morning Edition",
                durationMs = 192_000L,
                localAudioPath = "content://media/external/audio/media/42",
                mimeType = "audio/mp4",
                formatLabel = "M4A",
                bitrateKbps = 320,
                fileSizeBytes = 7_680_000L,
                status = DownloadedTrackEntity.STATUS_COMPLETED,
                progressPercent = 100
            )
            val mappedPublic = OfflineDownloadManager.entityToOfflineTrack(publicEntity)
            assertEquals("content://media/external/audio/media/42", mappedPublic.uriString)
            assertEquals("Music/ARIA", mappedPublic.folderPath)
            assertEquals("ARIA", mappedPublic.folderName)
            assertEquals("Music/ARIA/The Broadsheet Quartet - Newsprint Echoes.m4a", mappedPublic.filePath)
            assertFalse(mappedPublic.isOnline)
        } finally {
            server.shutdown()
            db.close()
        }
    }

    @Test
    fun typewriterLyricEngine_revealsLeftToRightPacedToNextTimestamp_andHandlesPauseOrMissing() {
        val lineText = "Ink settles gently on warm newsprint"
        val lyrics = LyricsData(
            syncedLines = listOf(
                LrcLine(timeMs = 10_000L, text = lineText, endTimeMs = 15_000L),
                LrcLine(timeMs = 15_000L, text = "Another headline waits tomorrow", endTimeMs = 20_000L)
            ),
            rawText = "[00:10.00]$lineText\n[00:15.00]Another headline waits tomorrow",
            source = LyricsSource.LRCLIB
        )

        val early = TypewriterLyricEngine.computeFrame(
            lyrics = lyrics,
            positionMs = 11_000L,
            isPlaying = true,
            album = "Ink & Cotton",
            blinkOn = true
        )
        val mid = TypewriterLyricEngine.computeFrame(
            lyrics = lyrics,
            positionMs = 12_500L,
            isPlaying = true,
            album = "Ink & Cotton",
            blinkOn = true
        )
        assertEquals(TypewriterLyricEngine.HEADER_LIVE_DISPATCH, early.headerLabel)
        assertTrue(early.isActivelyTyping)
        assertTrue(early.bodyText.endsWith(TypewriterLyricEngine.CURSOR_BLOCK))
        val earlyTyped = early.bodyText.removeSuffix(TypewriterLyricEngine.CURSOR_BLOCK)
        val midTyped = mid.bodyText.removeSuffix(TypewriterLyricEngine.CURSOR_BLOCK)
        assertTrue(lineText.startsWith(earlyTyped))
        assertTrue(midTyped.length > earlyTyped.length)

        // Just before next timestamp (15_000ms), full sentence finishes typing and keeps blinking cursor
        val doneBlinkOn = TypewriterLyricEngine.computeFrame(
            lyrics = lyrics,
            positionMs = 14_800L,
            isPlaying = true,
            album = "Ink & Cotton",
            blinkOn = true
        )
        val doneBlinkOff = TypewriterLyricEngine.computeFrame(
            lyrics = lyrics,
            positionMs = 14_800L,
            isPlaying = true,
            album = "Ink & Cotton",
            blinkOn = false
        )
        assertFalse(doneBlinkOn.isActivelyTyping)
        assertEquals("$lineText ${TypewriterLyricEngine.CURSOR_BLOCK}", doneBlinkOn.bodyText)
        assertEquals(lineText, doneBlinkOff.bodyText)

        // Paused playback stops typing animation and displays static quoted lyric without cursor
        val paused = TypewriterLyricEngine.computeFrame(
            lyrics = lyrics,
            positionMs = 11_000L,
            isPlaying = false,
            album = "Ink & Cotton",
            blinkOn = true
        )
        assertFalse(paused.isActivelyTyping)
        assertEquals(TypewriterLyricEngine.HEADER_STANDBY, paused.headerLabel)
        assertFalse(paused.bodyText.contains(TypewriterLyricEngine.CURSOR_BLOCK))
        assertTrue(paused.bodyText.contains(lineText))

        // Instrumental / missing lyrics cleanly disable typewriter typing
        val instrumental = TypewriterLyricEngine.computeFrame(
            lyrics = LyricsData(isInstrumental = true, source = LyricsSource.LRCLIB),
            positionMs = 5_000L,
            isPlaying = true,
            album = "Ink & Cotton",
            blinkOn = true
        )
        assertFalse(instrumental.hasSyncedLyrics)
        assertFalse(instrumental.isActivelyTyping)
        assertTrue(instrumental.bodyText.contains("Instrumental"))
    }

    @Test
    fun sundayBroadsheetPartialUpdate_populatesEditorialMonospaceViews_andCanvasSkipsOverlap() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = Shadows.shadowOf(manager)
        val syncedLyrics = LyricsData(
            syncedLines = listOf(LrcLine(timeMs = 0L, text = "Breaking notes from the press room", endTimeMs = 6_000L)),
            rawText = "[00:00.00]Breaking notes from the press room",
            source = LyricsSource.LRCLIB
        )
        PlaybackRuntimeBus.updatePreloadedLyrics("test://track", syncedLyrics)
        WidgetStatePrefs.saveState(
            app,
            WidgetPlaybackState(
                title = "Press Room",
                artist = "Quartet",
                album = "Late Edition",
                isPlaying = true,
                positionMs = 1_500L,
                uriString = "test://track"
            )
        )
        val frame = TypewriterLyricEngine.computeFrame(
            lyrics = syncedLyrics,
            positionMs = 1_500L,
            isPlaying = true,
            album = "Late Edition",
            blinkOn = true
        )
        WidgetUpdater.partiallyUpdateBroadsheetLyrics(app, frame, trackUri = "test://track")

        val widgetId = shadowManager.createWidget(
            SundayBroadsheetWidgetProvider::class.java,
            R.layout.widget_sunday_broadsheet
        )
        assertTrue(WidgetUpdater.hasSundayBroadsheetWidgets(app))
        WidgetUpdater.updateSingleWidgetSync(
            context = app,
            manager = manager,
            kind = NewsprintWidgetKind.SUNDAY_BROADSHEET,
            appWidgetId = widgetId,
            options = null
        )

        val widgetView = shadowManager.getViewFor(widgetId)
        val kickerTv = widgetView.findViewById<TextView>(R.id.widget_lyric_kicker)
        val bodyTv = widgetView.findViewById<TextView>(R.id.widget_lyric_text)
        val albumTv = widgetView.findViewById<TextView>(R.id.widget_lyric_album)

        assertEquals("LIVE DISPATCH", kickerTv.text.toString())
        assertTrue(bodyTv.text.toString().endsWith(TypewriterLyricEngine.CURSOR_BLOCK))
        assertEquals("— LATE EDITION", albumTv.text.toString())

        val bitmapWithoutCanvasLyrics = NewspaperWidgetRenderer.renderWidgetBitmap(
            context = app,
            kind = NewsprintWidgetKind.SUNDAY_BROADSHEET,
            state = WidgetPlaybackState(
                title = "Press Room",
                artist = "Quartet",
                album = "Late Edition",
                isPlaying = true,
                activeLyricLine = "Breaking notes"
            ),
            widthDp = 340,
            heightDp = 280,
            sharpCorners = false,
            artworkBitmap = null,
            renderLyricsInCanvas = false
        )
        assertTrue(bitmapWithoutCanvasLyrics.width > 100)
        assertTrue(bitmapWithoutCanvasLyrics.height > 100)
    }

    private fun beInt(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()

    private fun makeBox(type: String, payload: ByteArray): ByteArray {
        return ByteArrayOutputStream(8 + payload.size).apply {
            write(beInt(8 + payload.size))
            write(type.toByteArray(StandardCharsets.ISO_8859_1))
            write(payload)
        }.toByteArray()
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
