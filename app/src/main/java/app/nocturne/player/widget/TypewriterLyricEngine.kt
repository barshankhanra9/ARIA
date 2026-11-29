package app.nocturne.player.widget

import app.nocturne.player.data.model.LyricsData
import java.util.Locale

data class TypewriterFrame(
    val headerLabel: String,
    val bodyText: String,
    val albumLabel: String,
    val isActivelyTyping: Boolean,
    val hasSyncedLyrics: Boolean
)

object TypewriterLyricEngine {
    const val CURSOR_BLOCK = "▍"
    const val HEADER_LIVE_DISPATCH = "LIVE DISPATCH"
    const val HEADER_ON_THE_WIRE = "ON THE WIRE"
    const val HEADER_STANDBY = "LYRIC DISPATCH"
    const val TICK_INTERVAL_MS = 260L

    fun computeFrame(
        lyrics: LyricsData?,
        positionMs: Long,
        isPlaying: Boolean,
        album: String,
        fallbackLyricLine: String? = null,
        blinkOn: Boolean = true
    ): TypewriterFrame {
        val albumFootnote = formatAlbumFootnote(album)

        val validSynced = lyrics != null &&
            lyrics.hasContent &&
            !lyrics.isInstrumental &&
            lyrics.syncedLines.isNotEmpty()

        if (isPlaying && validSynced) {
            val lines = lyrics!!.syncedLines
            val activeIdx = lines.indexOfLast { it.timeMs <= positionMs }
            if (activeIdx < 0) {
                val introCursor = if (blinkOn) CURSOR_BLOCK else ""
                return TypewriterFrame(
                    headerLabel = HEADER_ON_THE_WIRE,
                    bodyText = "♪ Listening on the wire… $introCursor".trimEnd(),
                    albumLabel = albumFootnote,
                    isActivelyTyping = false,
                    hasSyncedLyrics = true
                )
            }

            val line = lines[activeIdx]
            val text = line.text.trim()
            if (text.isEmpty()) {
                val cursor = if (blinkOn) CURSOR_BLOCK else ""
                return TypewriterFrame(
                    headerLabel = HEADER_ON_THE_WIRE,
                    bodyText = "♪ … $cursor".trimEnd(),
                    albumLabel = albumFootnote,
                    isActivelyTyping = false,
                    hasSyncedLyrics = true
                )
            }

            val nextTimeMs = if (activeIdx + 1 < lines.size) {
                lines[activeIdx + 1].timeMs
            } else {
                line.endTimeMs.takeIf { it > line.timeMs } ?: (line.timeMs + 5_000L)
            }

            val lineDurationMs = (nextTimeMs - line.timeMs).coerceAtLeast(450L)
            // Finish writing right before the next lyric timestamp arrives
            val maxTypingBudget = (lineDurationMs * 0.86).toLong().coerceAtLeast(280L)
            val typingBudgetMs = (lineDurationMs - 260L).coerceIn(280L, maxTypingBudget)
            val elapsedMs = (positionMs - line.timeMs).coerceAtLeast(0L)

            return if (elapsedMs < typingBudgetMs) {
                val fraction = (elapsedMs.toDouble() / typingBudgetMs.toDouble()).coerceIn(0.0, 1.0)
                val visibleChars = (text.length * fraction).toInt().coerceIn(1, text.length)
                if (visibleChars < text.length) {
                    TypewriterFrame(
                        headerLabel = HEADER_LIVE_DISPATCH,
                        bodyText = text.take(visibleChars) + CURSOR_BLOCK,
                        albumLabel = albumFootnote,
                        isActivelyTyping = true,
                        hasSyncedLyrics = true
                    )
                } else {
                    val blinkCursor = if (blinkOn) " $CURSOR_BLOCK" else ""
                    TypewriterFrame(
                        headerLabel = HEADER_LIVE_DISPATCH,
                        bodyText = "$text$blinkCursor",
                        albumLabel = albumFootnote,
                        isActivelyTyping = false,
                        hasSyncedLyrics = true
                    )
                }
            } else {
                val blinkCursor = if (blinkOn) " $CURSOR_BLOCK" else ""
                TypewriterFrame(
                    headerLabel = HEADER_LIVE_DISPATCH,
                    bodyText = "$text$blinkCursor",
                    albumLabel = albumFootnote,
                    isActivelyTyping = false,
                    hasSyncedLyrics = true
                )
            }
        }

        // Paused, unsynced, instrumental, or no lyrics available -> clean paused/standby state
        val staticLine = when {
            lyrics != null && lyrics.hasContent && !lyrics.isInstrumental && lyrics.syncedLines.isNotEmpty() -> {
                val active = lyrics.syncedLines.lastOrNull { it.timeMs <= positionMs }
                    ?: lyrics.syncedLines.firstOrNull()
                active?.text?.takeIf { it.isNotBlank() }
            }
            lyrics != null && lyrics.hasContent && !lyrics.isInstrumental -> {
                lyrics.rawText.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }
            }
            else -> null
        } ?: fallbackLyricLine?.takeIf { it.isNotBlank() }

        val header = if (isPlaying && !staticLine.isNullOrBlank()) HEADER_ON_THE_WIRE else HEADER_STANDBY
        val body = staticLine?.let { "“$it”" }
            ?: if (lyrics?.isInstrumental == true) {
                "♪ Instrumental recording — no spoken dispatch."
            } else if (isPlaying) {
                "Notes drifting in warm mono from ${album.ifBlank { "the studio archive" }}."
            } else {
                "Press play to set the needle down and follow synced verses live."
            }

        return TypewriterFrame(
            headerLabel = header,
            bodyText = body,
            albumLabel = albumFootnote,
            isActivelyTyping = false,
            hasSyncedLyrics = false
        )
    }

    fun formatAlbumFootnote(album: String): String =
        "— ${album.ifBlank { "STUDIO ARCHIVE" }.uppercase(Locale.US)}"
}
