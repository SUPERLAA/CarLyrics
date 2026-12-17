package com.gululu.aamediamate

import android.content.Context
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import androidx.annotation.MainThread
import com.gululu.aamediamate.diagnostics.DiagnosticLogger
import com.gululu.aamediamate.diagnostics.DiagnosticModule
import com.gululu.aamediamate.lyrics.LyricCache
import com.gululu.aamediamate.lyrics.LyricSyncEngine
import com.gululu.aamediamate.lyrics.LyricsCleanupManager
import com.gululu.aamediamate.lyrics.LyricsRepository
import kotlinx.coroutines.*
import com.gululu.aamediamate.models.MediaInfo

/** Owns lyric work for one service; all state and metadata writes stay on the main thread. */
class LyricDisplayManager(
    private val context: Context,
    private val lyricsScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) {
    private var currentLyricsJob: Job? = null
    private var lyricsUpdateJob: Job? = null
    private var generation = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    @MainThread
    fun start(mediaSession: MediaSessionCompat, info: MediaInfo) {
        stop()
        if (!SettingsManager.getLyricsEnabled(context) ||
            !SettingsManager.isAppLyricsEnabled(context, info.appPackageName) ||
            !info.isPlaying || info.playbackSpeed <= 0f || info.title.isBlank()
        ) return
        if (info.artist.isBlank()) {
            val (_, cleanedArtist) = LyricsCleanupManager.applyRules(
                title = info.title,
                artist = info.artist,
                rules = SettingsManager.getLyricsCleanupRules(context),
                packageName = info.appPackageName
            )
            if (cleanedArtist.isBlank()) return
        }
        val requestGeneration = generation
        val key = LyricsRepository.keyFor(info.title, info.artist)
        lyricsUpdateJob = lyricsScope.launch {
            LyricsRepository.lyricsUpdatedFlow.collect { updatedKey ->
                if (updatedKey == key || updatedKey == LyricsRepository.ALL_LYRICS) {
                    MediaBridgeSessionManager.refreshCurrentSession(forceLyricsResync = true)
                }
            }
        }
        currentLyricsJob = lyricsScope.launch {
            try {
                val lyrics = LyricCache.getOrFetchLyrics(
                    context,
                    info.title,
                    info.artist,
                    info.duration.toString(),
                    info.appPackageName
                )
                ensureActive()
                if (requestGeneration != generation) return@launch
                if (lyrics.isEmpty()) {
                    updateLyricLine(mediaSession, info, "", null)
                    return@launch
                }
                val position = MediaInformationRetriever.getEstimatedPositionMs(info)
                DiagnosticLogger.info(
                    context,
                    DiagnosticModule.LYRICS,
                    "Lyrics synchronization started",
                    mapOf(
                        "title" to info.title,
                        "artist" to info.artist,
                        "key" to key,
                        "lyricCount" to lyrics.size,
                        "positionMs" to position,
                        "durationMs" to info.duration,
                        "firstLyricTime" to lyrics.first().timeSec,
                        "playbackSpeed" to info.playbackSpeed
                    )
                )
                val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AAMediaMate:LyricSync")?.apply {
                    setReferenceCounted(false)
                    val remaining = ((lyrics.last().timeSec * 1000 - position).coerceAtLeast(0f) / info.playbackSpeed).toLong()
                    acquire((remaining + 60_000).coerceIn(60_000, 6 * 60 * 60_000))
                }
                LyricSyncEngine.sync(
                    lyrics, position, SettingsManager.getLyricsTimingOffset(context).toLong(), info.playbackSpeed
                ) { line, nextLine ->
                    if (requestGeneration == generation) updateLyricLine(mediaSession, info, line, nextLine)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagnosticLogger.error(context, DiagnosticModule.LYRICS, "Lyric display failed", throwable = e)
                if (requestGeneration == generation) updateLyricLine(mediaSession, info, "", null)
            } finally {
                if (requestGeneration == generation) releaseWakeLock()
            }
        }
    }

    @MainThread
    fun stop() {
        generation++
        currentLyricsJob?.cancel()
        currentLyricsJob = null
        lyricsUpdateJob?.cancel()
        lyricsUpdateJob = null
        releaseWakeLock()
    }

    /** Releases all work owned by the destroyed service. */
    @MainThread
    fun close() {
        stop()
        lyricsScope.cancel()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun updateLyricLine(
        mediaSession: MediaSessionCompat,
        originalInfo: MediaInfo,
        lyricLine: String,
        nextLyricLine: String?
    ) {
        val metadataBuilder = MediaMetadataCompat.Builder()
            .putLong(
                MediaMetadataCompat.METADATA_KEY_DURATION,
                originalInfo.duration
            )
    
        val lyricsOnlyMode =
            SettingsManager.getLyricsOnlyMode(context)
    
        val showAlbumName =
            SettingsManager.getShowAlbumName(context)
    
        val showNextLyricLine =
            SettingsManager.getShowNextLyricLine(context)
    
        // ==========================================
        // 純歌詞模式
        // ==========================================
        if (lyricsOnlyMode && lyricLine.isNotBlank()) {
    
            // 第一行：目前歌詞
            metadataBuilder.putString(
                MediaMetadataCompat.METADATA_KEY_TITLE,
                lyricLine
            )
    
            // 第二行：下一句歌詞
            metadataBuilder.putString(
                MediaMetadataCompat.METADATA_KEY_ARTIST,
                if (showNextLyricLine) {
                    nextLyricLine.orEmpty()
                } else {
                    ""
                }
            )
    
            // 不提供專輯名稱
            metadataBuilder.putString(
                MediaMetadataCompat.METADATA_KEY_ALBUM,
                ""
            )
    
            // 不加入專輯封面
    
            mediaSession.setMetadata(
                metadataBuilder.build()
            )
    
            return
        }
    
        // ==========================================
        // 原本顯示模式
        // ==========================================
        if (SettingsManager.getShowSourceApp(context)) {
            metadataBuilder.putString(
                MediaMetadataCompat.METADATA_KEY_ALBUM,
                "From ${originalInfo.appName}"
            )
        }
    
        if (lyricLine.isNotBlank()) {
    
            metadataBuilder.putString(
                MediaMetadataCompat.METADATA_KEY_TITLE,
                lyricLine
            )
    
            val artistText = if (showNextLyricLine) {
    
                nextLyricLine
                    ?.takeIf { it.isNotBlank() }
                    ?: buildSongInfoText(
                        originalInfo,
                        showAlbumName
                    )
    
            } else {
    
                buildSongInfoText(
                    originalInfo,
                    showAlbumName
                )
            }
    
            if (artistText.isNotBlank()) {
                metadataBuilder.putString(
                    MediaMetadataCompat.METADATA_KEY_ARTIST,
                    artistText
                )
            }
    
        } else {
    
            // 沒有歌詞時，恢復歌曲資訊
            metadataBuilder.putString(
                MediaMetadataCompat.METADATA_KEY_TITLE,
                originalInfo.title
            )
    
            val artist = originalInfo.artist
                .takeIf { it.isNotBlank() }
    
            val album = originalInfo.album
                .takeIf { it.isNotBlank() }
    
            val artistText = if (showAlbumName) {
    
                listOfNotNull(artist, album)
                    .joinToString(" - ")
    
            } else {
    
                artist ?: ""
            }
    
            if (artistText.isNotBlank()) {
                metadataBuilder.putString(
                    MediaMetadataCompat.METADATA_KEY_ARTIST,
                    artistText
                )
            }
        }
    
        // 一般模式保留專輯封面
        originalInfo.albumArt?.let {
    
            metadataBuilder.putBitmap(
                MediaMetadataCompat.METADATA_KEY_ART,
                it
            )
    
            metadataBuilder.putBitmap(
                MediaMetadataCompat.METADATA_KEY_ALBUM_ART,
                it
            )
        }
    
        mediaSession.setMetadata(
            metadataBuilder.build()
        )
    }

    private fun buildSongInfoText(originalInfo: MediaInfo, showAlbumName: Boolean): String {
        val songInfoParts = mutableListOf<String>()
        originalInfo.title.takeIf { it.isNotBlank() }?.let { songInfoParts.add(it) }
        originalInfo.artist.takeIf { it.isNotBlank() }?.let { songInfoParts.add(it) }
        if (showAlbumName) {
            originalInfo.album.takeIf { it.isNotBlank() }?.let { songInfoParts.add(it) }
        }
        return songInfoParts.joinToString(" - ")
    }
}
