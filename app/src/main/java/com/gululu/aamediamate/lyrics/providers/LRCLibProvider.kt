
package com.gululu.aamediamate.lyrics.providers

import android.content.Context
import com.github.houbb.opencc4j.util.ZhConverterUtil
import com.gululu.aamediamate.diagnostics.DiagnosticLogger
import com.gululu.aamediamate.diagnostics.DiagnosticModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONArray
import java.net.URLEncoder
import java.io.IOException
import java.util.Locale
import kotlin.math.abs

object LRCLibProvider : LyricsProvider {

    private const val BASE_URL =
        "https://lrclib.net/api"

    private const val DURATION_TOLERANCE = 5.0

    private val client = OkHttpClient()

    override suspend fun getLyricsLrc(
        context: Context,
        title: String,
        artist: String,
        duration: String
    ): String? = withContext(Dispatchers.IO) {

        val trackName = encode(title)
        val artistName = encode(artist)

        // CarLyrics 傳入的是毫秒
        val durationSec =
            duration.toDoubleOrNull()
                ?.div(1000.0)
                ?.takeIf { it in 1.0..3600.0 }

        // ----------------------------
        // 第一階段：精確搜尋
        // ----------------------------

        var exactUrl =
            "$BASE_URL/get" +
            "?track_name=$trackName" +
            "&artist_name=$artistName"

        if (durationSec != null) {
            exactUrl +=
                "&duration=${durationSec.toInt()}"
        }

        val exactBody = request(
            context,
            exactUrl
        )

        if (!exactBody.isNullOrBlank()) {

            val json = JSONObject(exactBody)

            val lyrics = getSyncedLyrics(json)

            if (lyrics != null) {
                return@withContext lyrics
            }
        }

        // ----------------------------
        // 第二階段：備援搜尋
        // ----------------------------

        val searchUrl =
            "$BASE_URL/search" +
            "?track_name=$trackName" +
            "&artist_name=$artistName"

        val searchBody = request(
            context,
            searchUrl
        )

        if (searchBody.isNullOrBlank()) {
            return@withContext null
        }

        val results = JSONArray(searchBody)

        var bestLyrics: String? = null
        var bestScore = Double.MAX_VALUE
        var matchingCount = 0

        for (i in 0 until results.length()) {

            val item =
                results.optJSONObject(i) ?: continue

            val lyrics =
                getSyncedLyrics(item) ?: continue

            val resultTitle =
                item.optString("trackName")

            val resultArtist =
                item.optString("artistName")

            // 比對歌名
            if (normalize(resultTitle) !=
                normalize(title)) {
                continue
            }

            // 比對歌手
            if (normalize(resultArtist) !=
                normalize(artist)) {
                continue
            }

            val resultDuration =
                item.optDouble(
                    "duration",
                    Double.NaN
                )

            val difference = if (durationSec != null) {

                if (!resultDuration.isFinite()) {
                    continue
                }

                abs(resultDuration - durationSec)

            } else {

                0.0
            }

            // 避免找到同名但不同版本的歌曲
            if (durationSec != null &&
                difference > DURATION_TOLERANCE) {
                continue
            }

            matchingCount++

            // 優先選擇歌曲長度最接近的結果
            if (difference < bestScore) {

                bestScore = difference
                bestLyrics = lyrics
            }
        }

        // 不知道原曲長度且有多組結果時，
        // 避免任意選擇不正確的版本
        if (durationSec == null &&
            matchingCount > 1) {

            return@withContext null
        }

        return@withContext bestLyrics
    }

    private suspend fun request(
        context: Context,
        url: String
    ): String? {

        val request = Request.Builder()
            .url(url)
            .get()
            .addHeader(
                "User-Agent",
                "CarLyrics/1.0 (https://github.com/SUPERLAA/CarLyrics)"
            )
            .build()

        val response =
            client.fetchLyrics(request)

        DiagnosticLogger.info(
            context,
            DiagnosticModule.NETWORK,
            "LRCLib search response",
            mapOf(
                "url" to url,
                "status" to response.code
            )
        )

        return when (response.code) {

            200 -> response.body

            404 -> null

            else -> throw IOException(
                "LRCLib HTTP ${response.code}"
            )
        }
    }

    private fun getSyncedLyrics(
        json: JSONObject
    ): String? {

        if (json.isNull("syncedLyrics")) {
            return null
        }

        val lyrics =
            json.optString("syncedLyrics", "")

        return lyrics.takeIf {
            it.isNotBlank() && it != "null"
        }
    }

    private fun encode(
        text: String
    ): String {

        return URLEncoder.encode(
            text,
            "UTF-8"
        )
    }

    private fun normalize(
        text: String
    ): String {

        return ZhConverterUtil.toSimple(text)
            .lowercase(Locale.ROOT)
            .replace(
                Regex("""[^\p{L}\p{N}]"""),
                ""
            )
    }
}
