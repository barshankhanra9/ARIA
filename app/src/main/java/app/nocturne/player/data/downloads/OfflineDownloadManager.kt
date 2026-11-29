package app.nocturne.player.data.downloads

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import app.nocturne.player.data.audio.EditableTagPayload
import app.nocturne.player.data.audio.LyricsRepository
import app.nocturne.player.data.audio.TagAndLyricsEngine
import app.nocturne.player.data.db.AriaDatabase
import app.nocturne.player.data.db.DownloadedPlaylistEntity
import app.nocturne.player.data.db.DownloadedTrackEntity
import app.nocturne.player.data.model.OnlineProviderType
import app.nocturne.player.data.model.OnlineTrack
import app.nocturne.player.data.model.StreamingQuality
import app.nocturne.player.data.model.Track
import app.nocturne.player.data.online.OnlineHttpClient
import app.nocturne.player.data.online.OnlineProviderManager
import app.nocturne.player.data.security.InputAndUrlSecurity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

data class DownloadedPlaylistWithTracks(
    val id: String,
    val title: String,
    val subtitle: String,
    val localCoverUri: String?,
    val providerType: OnlineProviderType,
    val providerId: String,
    val tracks: List<DownloadedTrackEntity>,
    val createdAt: Long
)

class OfflineDownloadManager(
    context: Context,
    private val db: AriaDatabase,
    private val providerManager: OnlineProviderManager,
    private val lyricsRepository: LyricsRepository,
    private val httpClient: OkHttpClient = OnlineHttpClient.client
) {
    private val appContext = context.applicationContext
    private val dao = db.offlineDownloadDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadSemaphore = Semaphore(2)
    private val activeTrackJobs = ConcurrentHashMap<String, Boolean>()

    private val rootDir = File(appContext.filesDir, "downloads").apply { mkdirs() }
    private val stagingDir = File(appContext.cacheDir, "aria_download_staging").apply { mkdirs() }
    private val artDir = File(rootDir, "art").apply { mkdirs() }
    private val lyricsDir = File(rootDir, "lyrics").apply { mkdirs() }

    val completedDownloads: Flow<List<DownloadedTrackEntity>> = dao.observeCompletedTracks()
    val allDownloadStates: Flow<Map<String, DownloadedTrackEntity>> =
        dao.observeAllTracks().map { list -> list.associateBy { it.trackId } }

    val totalDownloadBytes: Flow<Long> = dao.observeCompletedTracks().map { list ->
        list.sumOf { it.fileSizeBytes.coerceAtLeast(0L) }
    }

    val downloadedPlaylists: Flow<List<DownloadedPlaylistWithTracks>> = combine(
        dao.observeDownloadedPlaylists(),
        dao.observeAllPlaylistEntries(),
        dao.observeCompletedTracks()
    ) { playlists, entries, completed ->
        val byId = completed.associateBy { it.trackId }
        val entriesByPlaylist = entries.groupBy { it.playlistId }
        playlists.map { pl ->
            val tracks = entriesByPlaylist[pl.id]
                .orEmpty()
                .sortedBy { it.position }
                .mapNotNull { byId[it.trackId] }
            val coverUri = pl.localCoverPath?.let { path ->
                val f = File(path)
                if (f.exists() && f.length() > 0L) Uri.fromFile(f).toString() else null
            } ?: tracks.firstOrNull { !it.localArtworkPath.isNullOrBlank() }?.let { first ->
                first.localArtworkPath?.let { Uri.fromFile(File(it)).toString() }
            } ?: pl.coverUrl
            DownloadedPlaylistWithTracks(
                id = pl.id,
                title = pl.title,
                subtitle = pl.subtitle,
                localCoverUri = coverUri,
                providerType = runCatching { OnlineProviderType.valueOf(pl.providerType) }
                    .getOrDefault(OnlineProviderType.JIOSAAVN),
                providerId = pl.providerId,
                tracks = tracks,
                createdAt = pl.createdAt
            )
        }
    }

    suspend fun getCompletedDownload(trackId: String): DownloadedTrackEntity? = withContext(Dispatchers.IO) {
        val entity = dao.getCompletedTrackOnce(trackId) ?: return@withContext null
        if (isLocalAudioAvailable(entity.localAudioPath)) {
            entity
        } else {
            dao.deleteTrack(trackId)
            null
        }
    }

    internal fun isLocalAudioAvailable(localAudioPath: String): Boolean {
        if (localAudioPath.isBlank()) return false
        return if (isContentUriPath(localAudioPath)) {
            runCatching {
                val uri = Uri.parse(localAudioPath)
                appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    afd.length != 0L
                } ?: false
            }.getOrDefault(false)
        } else {
            val audioFile = File(localAudioPath)
            audioFile.exists() && audioFile.length() > 0L
        }
    }

    suspend fun isDownloaded(trackId: String): Boolean = getCompletedDownload(trackId) != null

    suspend fun getLocalLyricsRaw(trackId: String): String? = withContext(Dispatchers.IO) {
        val entity = dao.getCompletedTrackOnce(trackId) ?: return@withContext null
        val path = entity.localLyricsPath?.takeIf { it.isNotBlank() } ?: return@withContext null
        val file = File(path)
        if (file.exists() && file.canRead()) {
            runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() }
        } else null
    }

    fun downloadTrack(track: OnlineTrack, preferredQuality: StreamingQuality? = null) {
        if (activeTrackJobs.putIfAbsent(track.id, true) != null) return
        scope.launch {
            try {
                downloadTrackInternal(track, preferredQuality)
            } finally {
                activeTrackJobs.remove(track.id)
            }
        }
    }

    fun downloadPlaylist(
        id: String,
        title: String,
        subtitle: String,
        coverUrl: String?,
        providerType: OnlineProviderType,
        providerId: String,
        tracks: List<OnlineTrack>,
        preferredQuality: StreamingQuality? = null
    ) {
        if (tracks.isEmpty()) return
        scope.launch {
            val cleanId = "pl_${sha256Key(id)}"
            val localCover = coverUrl?.let { url ->
                downloadArtworkFile(url, "pl_${sha256Key(id)}")?.first
            }
            val playlistEntity = DownloadedPlaylistEntity(
                id = cleanId,
                title = InputAndUrlSecurity.sanitizeSingleLineText(title, 120).ifBlank { "Offline Playlist" },
                subtitle = InputAndUrlSecurity.sanitizeSingleLineText(subtitle, 120),
                coverUrl = coverUrl,
                localCoverPath = localCover,
                providerType = providerType.name,
                providerId = providerId,
                trackCount = tracks.size,
                createdAt = System.currentTimeMillis()
            )
            dao.replacePlaylist(playlistEntity, tracks.map { it.id })
            tracks.forEach { t ->
                if (getCompletedDownload(t.id) == null) {
                    downloadTrack(t, preferredQuality)
                }
            }
        }
    }

    suspend fun downloadTrackInternal(
        track: OnlineTrack,
        preferredQuality: StreamingQuality? = null
    ): Boolean = withContext(Dispatchers.IO) {
        downloadSemaphore.withPermit {
            val existing = getCompletedDownload(track.id)
            if (existing != null) return@withPermit true

            val safeKey = sha256Key(track.id)
            dao.upsertTrack(
                DownloadedTrackEntity(
                    trackId = track.id,
                    sourceId = track.sourceId,
                    providerType = track.providerType.name,
                    providerId = track.effectiveProviderId(),
                    providerLabel = track.providerLabel,
                    sourceUrl = track.sourceUrl,
                    title = track.title,
                    artist = track.artist,
                    artistId = track.artistId,
                    artistUrl = track.artistUrl,
                    album = track.album,
                    albumUrl = track.albumUrl,
                    durationMs = track.durationMs,
                    thumbnailUrl = track.thumbnailUrl,
                    status = DownloadedTrackEntity.STATUS_DOWNLOADING,
                    progressPercent = 2
                )
            )

            val stagedAudio = File(stagingDir, "$safeKey.staged")
            try {
                // 1. Resolve playable stream honoring selected DownloadQuality & M4A/MP3 container preference
                val resolution = providerManager.resolveStream(
                    track = track,
                    forceRefresh = true,
                    preferredQualityOverride = preferredQuality,
                    preferDownloadContainer = true
                )
                val stream = resolution.selectedStream
                val ext = extensionForStream(stream.mimeType, stream.codec, stream.formatLabel)
                val normalizedMime = normalizedMimeForExtension(ext, stream.mimeType)
                val taggedStaging = File(stagingDir, "$safeKey.$ext")
                if (stagedAudio.exists()) stagedAudio.delete()
                if (taggedStaging.exists()) taggedStaging.delete()

                val request = Request.Builder()
                    .url(stream.url)
                    .apply {
                        val mergedHeaders = OnlineHttpClient.defaultMediaHeaders(stream.url) + stream.headers
                        mergedHeaders.forEach { (k, v) -> header(k, v) }
                    }
                    .get()
                    .build()

                var bytesWritten = 0L
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("Download failed with HTTP ${response.code}")
                    }
                    val body = response.body ?: throw IOException("Empty audio response body")
                    val contentLength = body.contentLength()
                    val buf = ByteArray(16 * 1024)
                    var lastReportedPct = 5
                    body.byteStream().use { input ->
                        stagedAudio.outputStream().use { output ->
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                bytesWritten += read
                                if (contentLength > 0L) {
                                    val pct = ((bytesWritten * 78L) / contentLength).toInt().coerceIn(5, 82)
                                    if (pct - lastReportedPct >= 5) {
                                        lastReportedPct = pct
                                        dao.updateProgress(track.id, pct)
                                    }
                                }
                            }
                        }
                    }
                }

                if (bytesWritten <= 0L || !stagedAudio.exists()) {
                    throw IOException("Downloaded audio file was empty")
                }
                if (!stagedAudio.renameTo(taggedStaging)) {
                    stagedAudio.copyTo(taggedStaging, overwrite = true)
                    stagedAudio.delete()
                }
                dao.updateProgress(track.id, 85)

                // 2. Download artwork (for ARIA card cache AND embedded ID3/MP4 cover art)
                val artUrl = resolution.track.thumbnailUrl ?: track.thumbnailUrl
                val artResult = if (!artUrl.isNullOrBlank()) {
                    downloadArtworkFile(artUrl, safeKey)
                } else null
                val localArtPath = artResult?.first
                val artworkBytes = artResult?.second
                dao.updateProgress(track.id, 90)

                // 3. Save lyrics locally & prepare lyrics payload for embedding
                val uiTrack = resolution.track.toUiTrack(stream.formatLabel)
                val lyrics = runCatching {
                    lyricsRepository.loadLyricsForTrack(uiTrack, forceRemoteRefresh = false)
                }.getOrNull()
                val rawLrc = if (lyrics != null && lyrics.hasContent && !lyrics.isInstrumental) {
                    lyrics.rawText.takeIf { it.isNotBlank() }
                        ?: lyrics.syncedLines.joinToString("\n") { line ->
                            val min = (line.timeMs / 60_000L)
                            val sec = (line.timeMs % 60_000L) / 1000L
                            val cs = (line.timeMs % 1000L) / 10L
                            "[%02d:%02d.%02d]%s".format(min, sec, cs, line.text)
                        }
                } else ""
                val localLyricsPath = if (rawLrc.isNotBlank()) {
                    val lrcFile = File(lyricsDir, "$safeKey.lrc")
                    runCatching {
                        lrcFile.writeText(rawLrc)
                        lrcFile.absolutePath
                    }.getOrNull()
                } else null

                val finalTitle = resolution.track.title.ifBlank { track.title }.ifBlank { "Untitled Track" }
                val finalArtist = resolution.track.artist.ifBlank { track.artist }.ifBlank { "Unknown Artist" }
                val finalAlbum = resolution.track.album.ifBlank { track.album }.ifBlank { "Singles" }
                val finalDurationMs = resolution.track.durationMs.takeIf { it > 0L } ?: track.durationMs

                // 4. Embed audio metadata tags (Title, Artist, Album, Lyrics, Cover Art) inside MP3 / M4A before publishing
                runCatching {
                    TagAndLyricsEngine.embedMetadataTagsIntoLocalFile(
                        audioFile = taggedStaging,
                        mimeType = normalizedMime,
                        payload = EditableTagPayload(
                            title = finalTitle,
                            artist = finalArtist,
                            album = finalAlbum,
                            albumArtist = finalArtist,
                            genre = resolution.track.providerLabel.ifBlank { track.providerLabel },
                            year = 0,
                            trackNumber = 0,
                            discNumber = 0,
                            composer = "",
                            lyrics = rawLrc,
                            artworkBytes = artworkBytes
                        )
                    )
                }
                dao.updateProgress(track.id, 95)

                // 5. Publish tagged audio into public Music/ARIA/ via MediaStore + MediaStore scan
                val publicFileName = buildPublicFileName(finalArtist, finalTitle, ext)
                val publishedLocation = publishAudioToPublicMusic(
                    sourceFile = taggedStaging,
                    displayName = publicFileName,
                    mimeType = normalizedMime,
                    title = finalTitle,
                    artist = finalArtist,
                    album = finalAlbum,
                    durationMs = finalDurationMs,
                    fallbackKey = safeKey,
                    ext = ext
                )
                val finalSizeBytes = taggedStaging.length().coerceAtLeast(bytesWritten)
                runCatching { taggedStaging.delete() }

                dao.upsertTrack(
                    DownloadedTrackEntity(
                        trackId = track.id,
                        sourceId = track.sourceId,
                        providerType = resolution.resolvedBy.name,
                        providerId = track.effectiveProviderId(),
                        providerLabel = resolution.track.providerLabel.ifBlank { track.providerLabel },
                        sourceUrl = resolution.track.sourceUrl.ifBlank { track.sourceUrl },
                        title = finalTitle,
                        artist = finalArtist,
                        artistId = resolution.track.artistId ?: track.artistId,
                        artistUrl = resolution.track.artistUrl ?: track.artistUrl,
                        album = finalAlbum,
                        albumUrl = resolution.track.albumUrl ?: track.albumUrl,
                        durationMs = finalDurationMs,
                        thumbnailUrl = artUrl,
                        localAudioPath = publishedLocation,
                        localArtworkPath = localArtPath,
                        localLyricsPath = localLyricsPath,
                        mimeType = normalizedMime,
                        formatLabel = stream.formatLabel.ifBlank { ext.uppercase() },
                        bitrateKbps = stream.bitrateKbps,
                        fileSizeBytes = finalSizeBytes,
                        status = DownloadedTrackEntity.STATUS_COMPLETED,
                        progressPercent = 100,
                        errorMessage = null,
                        downloadedAt = System.currentTimeMillis()
                    )
                )
                true
            } catch (t: Throwable) {
                runCatching { stagedAudio.delete() }
                dao.upsertTrack(
                    DownloadedTrackEntity(
                        trackId = track.id,
                        sourceId = track.sourceId,
                        providerType = track.providerType.name,
                        providerId = track.effectiveProviderId(),
                        providerLabel = track.providerLabel,
                        sourceUrl = track.sourceUrl,
                        title = track.title,
                        artist = track.artist,
                        artistId = track.artistId,
                        artistUrl = track.artistUrl,
                        album = track.album,
                        albumUrl = track.albumUrl,
                        durationMs = track.durationMs,
                        thumbnailUrl = track.thumbnailUrl,
                        status = DownloadedTrackEntity.STATUS_FAILED,
                        progressPercent = 0,
                        errorMessage = InputAndUrlSecurity.sanitizeErrorForDiagnostics(t.message) ?: "Download failed"
                    )
                )
                false
            }
        }
    }

    private suspend fun publishAudioToPublicMusic(
        sourceFile: File,
        displayName: String,
        mimeType: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        fallbackKey: String,
        ext: String
    ): String {
        val resolver = appContext.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                put(MediaStore.Audio.Media.TITLE, title)
                put(MediaStore.Audio.Media.ARTIST, artist)
                put(MediaStore.Audio.Media.ALBUM, album)
                if (durationMs > 0L) {
                    put(MediaStore.Audio.Media.DURATION, durationMs)
                }
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                put(MediaStore.Audio.Media.RELATIVE_PATH, PUBLIC_MUSIC_RELATIVE_PATH)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val insertedUri = runCatching { resolver.insert(collection, values) }.getOrNull()
            if (insertedUri != null) {
                val copied = runCatching {
                    resolver.openOutputStream(insertedUri, "w")?.use { output ->
                        FileInputStream(sourceFile).use { input ->
                            input.copyTo(output, 16 * 1024)
                            output.flush()
                        }
                        true
                    } ?: false
                }.getOrDefault(false)

                if (copied) {
                    val finalizeValues = ContentValues().apply {
                        put(MediaStore.Audio.Media.IS_PENDING, 0)
                    }
                    runCatching { resolver.update(insertedUri, finalizeValues, null, null) }
                    // Trigger an explicit MediaStore scan on underlying path if exposed so file managers index immediately
                    val scannedPath = runCatching {
                        resolver.query(insertedUri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        }
                    }.getOrNull()
                    if (!scannedPath.isNullOrBlank()) {
                        scanMediaFileAwait(scannedPath, mimeType)
                    }
                    return insertedUri.toString()
                } else {
                    runCatching { resolver.delete(insertedUri, null, null) }
                }
            }
        } else {
            val hasWritePerm = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (hasWritePerm) {
                @Suppress("DEPRECATION")
                val musicRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                val targetDir = File(musicRoot, PUBLIC_SUBFOLDER).apply { mkdirs() }
                if (targetDir.exists() && targetDir.canWrite()) {
                    val outFile = uniqueTargetFile(targetDir, displayName)
                    val copied = runCatching {
                        sourceFile.copyTo(outFile, overwrite = true)
                        true
                    }.getOrDefault(false)
                    if (copied && outFile.exists() && outFile.length() > 0L) {
                        val scannedUri = scanMediaFileAwait(outFile.absolutePath, mimeType)
                        return scannedUri?.toString() ?: outFile.absolutePath
                    }
                }
            }
        }

        // Last-resort fallback only if scoped MediaStore or legacy public write is unavailable (e.g. unit test / denied legacy storage)
        val fallbackDir = File(rootDir, "audio").apply { mkdirs() }
        val fallbackFile = File(fallbackDir, "$fallbackKey.$ext")
        sourceFile.copyTo(fallbackFile, overwrite = true)
        return fallbackFile.absolutePath
    }

    private suspend fun scanMediaFileAwait(path: String, mimeType: String): Uri? =
        withTimeoutOrNull(2_500L) {
            suspendCancellableCoroutine { cont ->
                MediaScannerConnection.scanFile(
                    appContext,
                    arrayOf(path),
                    arrayOf(mimeType)
                ) { _, uri ->
                    if (cont.isActive) cont.resume(uri)
                }
            }
        }

    private fun uniqueTargetFile(dir: File, fileName: String): File {
        val candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val stem = fileName.substringBeforeLast('.')
        val dotExt = fileName.substringAfterLast('.', "")
        var idx = 1
        while (idx < 100) {
            val numbered = if (dotExt.isNotBlank()) File(dir, "$stem ($idx).$dotExt") else File(dir, "$stem ($idx)")
            if (!numbered.exists()) return numbered
            idx++
        }
        return candidate
    }

    suspend fun deleteTrack(trackId: String) = withContext(Dispatchers.IO) {
        val existing = dao.getByTrackId(trackId)
        if (existing != null) {
            val audioPath = existing.localAudioPath
            if (audioPath.isNotBlank()) {
                if (isContentUriPath(audioPath)) {
                    runCatching {
                        appContext.contentResolver.delete(Uri.parse(audioPath), null, null)
                    }
                } else {
                    runCatching { File(audioPath).delete() }
                }
            }
            if (!existing.localArtworkPath.isNullOrBlank()) {
                runCatching { File(existing.localArtworkPath).delete() }
            }
            if (!existing.localLyricsPath.isNullOrBlank()) {
                runCatching { File(existing.localLyricsPath).delete() }
            }
        }
        dao.deleteTrack(trackId)
    }

    suspend fun deletePlaylist(playlistId: String) = withContext(Dispatchers.IO) {
        dao.deletePlaylist(playlistId)
    }

    private fun downloadArtworkFile(url: String, key: String): Pair<String, ByteArray>? {
        val validUrl = InputAndUrlSecurity.validateRemoteHttpsUrl(url) ?: return null
        return runCatching {
            val req = Request.Builder().url(validUrl).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                val ct = body.contentType()?.subtype?.lowercase().orEmpty()
                val ext = when {
                    "png" in ct -> "png"
                    "webp" in ct -> "webp"
                    else -> "jpg"
                }
                val bytes = body.bytes()
                if (bytes.isEmpty() || bytes.size > 10 * 1024 * 1024) return@use null
                val target = File(artDir, "$key.$ext")
                target.writeBytes(bytes)
                target.absolutePath to bytes
            }
        }.getOrNull()
    }

    private fun extensionForStream(mimeType: String, codec: String, formatLabel: String): String {
        val m = mimeType.lowercase()
        val c = codec.lowercase()
        val f = formatLabel.lowercase()
        return when {
            "mpeg" in m || "mp3" in c || "mp3" in f -> "mp3"
            "flac" in m || "flac" in c -> "flac"
            "ogg" in m || "vorbis" in c -> "ogg"
            "webm" in m || "opus" in c -> "webm"
            else -> "m4a"
        }
    }

    private fun normalizedMimeForExtension(ext: String, fallbackMime: String): String {
        return when (ext.lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a", "mp4" -> "audio/mp4"
            "flac" -> "audio/flac"
            "ogg" -> "audio/ogg"
            "webm" -> "audio/webm"
            else -> fallbackMime.ifBlank { "audio/mp4" }
        }
    }

    private fun sha256Key(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val PUBLIC_SUBFOLDER = "ARIA"
        val PUBLIC_MUSIC_RELATIVE_PATH: String = "${Environment.DIRECTORY_MUSIC}/$PUBLIC_SUBFOLDER"

        fun isContentUriPath(path: String): Boolean =
            path.startsWith("content://", ignoreCase = true)

        fun buildPublicFileName(artist: String, title: String, extension: String): String {
            val cleanArtist = sanitizePathPart(artist)
            val cleanTitle = sanitizePathPart(title).ifBlank { "ARIA Track" }
            val stem = if (cleanArtist.isNotBlank() && !cleanArtist.equals("Unknown Artist", ignoreCase = true)) {
                "$cleanArtist - $cleanTitle"
            } else {
                cleanTitle
            }.take(96).trim().trimEnd('.', ' ')
            val cleanExt = extension.lowercase().trimStart('.').ifBlank { "m4a" }
            return "$stem.$cleanExt"
        }

        private fun sanitizePathPart(raw: String): String {
            return raw
                .replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
        }

        private fun extFromMimeOrFormat(mimeType: String, formatLabel: String): String {
            val m = mimeType.lowercase()
            val f = formatLabel.lowercase()
            return when {
                "mpeg" in m || "mp3" in f -> "mp3"
                "flac" in m || "flac" in f -> "flac"
                "webm" in m || "opus" in f -> "webm"
                "ogg" in m -> "ogg"
                else -> "m4a"
            }
        }

        fun entityToOnlineTrack(entity: DownloadedTrackEntity): OnlineTrack {
            val pType = runCatching { OnlineProviderType.valueOf(entity.providerType) }
                .getOrDefault(OnlineProviderType.JIOSAAVN)
            val artUri = entity.localArtworkPath?.let { path ->
                val f = File(path)
                if (f.exists() && f.length() > 0L) Uri.fromFile(f).toString() else null
            } ?: entity.thumbnailUrl
            return OnlineTrack(
                id = entity.trackId,
                sourceId = entity.sourceId,
                providerType = pType,
                providerLabel = entity.providerLabel,
                sourceUrl = entity.sourceUrl,
                title = entity.title,
                artist = entity.artist,
                artistId = entity.artistId,
                artistUrl = entity.artistUrl,
                album = entity.album,
                albumUrl = entity.albumUrl,
                durationMs = entity.durationMs,
                thumbnailUrl = artUri,
                providerId = entity.providerId
            )
        }

        fun entityToOfflineTrack(entity: DownloadedTrackEntity): Track {
            val isContentUri = isContentUriPath(entity.localAudioPath)
            val audioUri = if (isContentUri) {
                entity.localAudioPath
            } else {
                Uri.fromFile(File(entity.localAudioPath)).toString()
            }
            val displayFileName = if (isContentUri) {
                buildPublicFileName(
                    entity.artist,
                    entity.title,
                    extFromMimeOrFormat(entity.mimeType, entity.formatLabel)
                )
            } else {
                File(entity.localAudioPath).name
            }
            val artUri = entity.localArtworkPath?.let { path ->
                val f = File(path)
                if (f.exists() && f.length() > 0L) Uri.fromFile(f).toString() else null
            } ?: entity.thumbnailUrl
            val lyricsRaw = entity.localLyricsPath?.let { path ->
                val f = File(path)
                if (f.exists() && f.canRead()) runCatching { f.readText() }.getOrNull() else null
            }
            return Track(
                id = entity.trackId.hashCode().toLong(),
                uriString = audioUri,
                filePath = if (isContentUri) "$PUBLIC_MUSIC_RELATIVE_PATH/$displayFileName" else entity.localAudioPath,
                displayName = displayFileName,
                title = entity.title,
                artist = entity.artist,
                album = entity.album,
                albumArtist = entity.artist,
                genre = entity.providerLabel,
                year = 0,
                trackNumber = 0,
                discNumber = 0,
                composer = "",
                durationMs = entity.durationMs,
                sizeBytes = entity.fileSizeBytes,
                dateAddedSec = entity.downloadedAt / 1000L,
                dateModifiedSec = entity.downloadedAt / 1000L,
                mimeType = entity.mimeType,
                formatLabel = "OFFLINE · ${entity.formatLabel}".trimEnd(' ', '·'),
                bitrateKbps = entity.bitrateKbps,
                sampleRateHz = 44100,
                channelCount = 2,
                folderPath = if (isContentUri) PUBLIC_MUSIC_RELATIVE_PATH else File(entity.localAudioPath).parent.orEmpty(),
                folderName = if (isContentUri) PUBLIC_SUBFOLDER else "Downloads",
                customCoverUri = artUri,
                embeddedLyrics = lyricsRaw,
                isOnline = false,
                onlineTrackId = entity.trackId,
                onlineSourceId = entity.sourceId,
                onlineProvider = entity.providerLabel,
                artworkUrl = artUri
            )
        }
    }
}
