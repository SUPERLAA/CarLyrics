package com.gululu.aamediamate.lyrics

import android.content.Context
import com.github.houbb.opencc4j.util.ZhConverterUtil
import com.gululu.aamediamate.LyricsChineseConversion
import com.gululu.aamediamate.SettingsManager
import com.gululu.aamediamate.diagnostics.DiagnosticLogger
import com.gululu.aamediamate.diagnostics.DiagnosticModule
import com.gululu.aamediamate.lyrics.providers.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException

data class LyricLine(val timeSec: Float, val text: String)

object LyricsManager {
    suspend fun getLyricsLrt(
    context: Context,
    title: String,
    artist: String,
    duration: String,
    appPackageName: String? = null
): String? = withContext(Dispatchers.IO) {

    val cleanupRules =
        SettingsManager.getLyricsCleanupRules(context)

    val (cleanedTitle, cleanedArtist) =
        LyricsCleanupManager.applyRules(
            title = title,
            artist = artist,
            rules = cleanupRules,
            packageName = appPackageName
        )

    val enabledProviders =
        SettingsManager.getEnabledProvidersInOrder(context)

    // 建立多組搜尋關鍵字
    val queries = buildSearchQueries(
        cleanedTitle,
        cleanedArtist
    )

    var lastFailure: Exception? = null

    for (providerConfig in enabledProviders) {

        // Spotify RapidAPI 維持單次搜尋，
        // 避免快速消耗付費 API 額度。
        val providerQueries =
            if (providerConfig.id == "Spotify")
                queries.take(1)
            else
                queries

        try {

            for ((searchTitle, searchArtist) in providerQueries) {

                DiagnosticLogger.info(
                    context,
                    DiagnosticModule.LYRICS,
                    "Searching lyrics",
                    mapOf(
                        "provider" to providerConfig.id,
                        "title" to searchTitle,
                        "artist" to searchArtist
                    )
                )

                val lrc =
                    providerConfig.provider.getLyricsLrc(
                        context,
                        searchTitle,
                        searchArtist,
                        duration
                    )

                if (!lrc.isNullOrBlank()) {

                    val parsedLyrics =
                        parseLrc(context, lrc)

                    if (parsedLyrics.any {
                            it.text.isNotBlank()
                        }) {

                        DiagnosticLogger.info(
                            context,
                            DiagnosticModule.LYRICS,
                            "Lyrics search succeeded",
                            mapOf(
                                "provider" to providerConfig.id,
                                "title" to searchTitle,
                                "artist" to searchArtist,
                                "lines" to parsedLyrics.size
                            )
                        )

                        return@withContext lrc
                    }
                }
            }

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {

            lastFailure = e

            DiagnosticLogger.error(
                context,
                DiagnosticModule.LYRICS,
                "Lyrics provider failed",
                mapOf(
                    "provider" to providerConfig.id
                ),
                e
            )
        }
    }

    DiagnosticLogger.warn(
        context,
        DiagnosticModule.LYRICS,
        "All lyric providers returned no lyrics",
        mapOf(
            "title" to cleanedTitle,
            "artist" to cleanedArtist
        )
    )

    if (lastFailure != null) {
        throw java.io.IOException(
            "Lyrics providers unavailable",
            lastFailure
        )
    }

    return@withContext null
}

    private fun buildSearchQueries(
    title: String,
    artist: String
): List<Pair<String, String>> {

    val results =
        linkedSetOf<Pair<String, String>>()

    val originalTitle = title.trim()
    val originalArtist = artist.trim()

    fun addQuery(t: String, a: String) {

        if (t.isNotBlank() && a.isNotBlank()) {
            results.add(t.trim() to a.trim())
        }
    }

    // 第一組：原始搜尋條件
    addQuery(originalTitle, originalArtist)

    // 第二組：轉換簡體中文
    addQuery(
        ZhConverterUtil.toSimple(originalTitle),
        ZhConverterUtil.toSimple(originalArtist)
    )

    // 第三組：轉換繁體中文
    addQuery(
        ZhConverterUtil.toTraditional(originalTitle),
        ZhConverterUtil.toTraditional(originalArtist)
    )

    // 移除常見的 Remastered 版本後綴
    val cleanedTitle = originalTitle.replace(
        Regex(
            """(?i)\s*(?:[-–—]\s*|\(|（)(?:\d{4}\s+)?remaster(?:ed)?(?:\s+version)?(?:\s+\d{4})?\s*[\)）]?\s*$"""
        ),
        ""
    ).trim()

    // 第四組：清理後的歌曲名稱
    addQuery(cleanedTitle, originalArtist)

    // 第五組：清理後 + 簡體中文
    addQuery(
        ZhConverterUtil.toSimple(cleanedTitle),
        ZhConverterUtil.toSimple(originalArtist)
    )

    // 限制搜尋次數
    return results.take(5)
}
    
    fun parseLrc(context: Context, lrc: String): List<LyricLine> {
        val conversion = SettingsManager.getLyricsChineseConversion(context)
        return lrc.lineSequence().flatMap { line ->
            val tags = LrcFormat.timestamp.findAll(line).toList()
            if (tags.isEmpty() || tags.first().range.first != 0) return@flatMap emptySequence()
            // Only consecutive leading timestamps belong to this line.
            val leading = tags.takeLeadingTimestamps()
            val text = line.substring(leading.last().range.last + 1).trim()
            val converted = convertChineseScript(text, conversion)
            leading.asSequence().mapNotNull { tag ->
                LrcFormat.timeMs(tag)?.let { LyricLine(it / 1000f, converted) }
            }
        }.sortedBy { it.timeSec }.toList()
    }

    private fun convertChineseScript(text: String, conversion: LyricsChineseConversion): String {
        if (text.isEmpty() || conversion == LyricsChineseConversion.NONE) return text
        return try {
            when (conversion) {
                LyricsChineseConversion.TO_SIMPLIFIED -> ZhConverterUtil.toSimple(text)
                LyricsChineseConversion.TO_TRADITIONAL -> ZhConverterUtil.toTraditional(text)
                LyricsChineseConversion.NONE -> text
            }
        } catch (_: Throwable) {
            text
        }
    }

    private fun List<MatchResult>.takeLeadingTimestamps(): List<MatchResult> {
        var end = 0
        return takeWhile { match ->
            (match.range.first == end).also { if (it) end = match.range.last + 1 }
        }
    }
}
