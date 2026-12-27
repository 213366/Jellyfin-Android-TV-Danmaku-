package org.jellyfin.androidtv.ui.playback.danmaku

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.jellyfin.androidtv.BuildConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * 已保存的弹幕剧集匹配信息
 */
data class SavedDanmakuMatch(
    val episodeId: Long,
    val animeTitle: String,
    val episodeTitle: String,
    /** 同一集在 misaka 中由其他弹幕源提供的 episodeId。 */
    val relatedEpisodeIds: List<Long> = emptyList(),
    /** 是否已经尝试过查找同一集的其他弹幕源。 */
    val multiSourceResolved: Boolean = false,
) {
    val allEpisodeIds: List<Long>
        get() = (listOf(episodeId) + relatedEpisodeIds).distinct()
}

/**
 * 弹幕相关设置与匹配记忆，独立于应用主设置存储。
 */
@Suppress("TooManyFunctions")
class DanmakuPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("${context.packageName}_danmaku", Context.MODE_PRIVATE)

    init {
        migrateLegacyApiBase()
        migrateMatchMemory()
    }

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    var opacity: Float
        get() = prefs.getFloat(KEY_OPACITY, DEFAULT_OPACITY)
        set(value) = prefs.edit { putFloat(KEY_OPACITY, value.coerceIn(MIN_OPACITY, 1f)) }

    var speed: Int
        get() = prefs.getInt(KEY_SPEED, DEFAULT_SPEED)
        set(value) = prefs.edit { putInt(KEY_SPEED, value.coerceIn(MIN_SPEED, MAX_SPEED)) }

    var fontSizeSp: Int
        get() = prefs.getInt(KEY_FONT_SIZE, DEFAULT_FONT_SIZE)
        set(value) = prefs.edit { putInt(KEY_FONT_SIZE, value.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)) }

    var heightRatio: Float
        get() = prefs.getFloat(KEY_HEIGHT_RATIO, DEFAULT_HEIGHT_RATIO)
        set(value) = prefs.edit { putFloat(KEY_HEIGHT_RATIO, value.coerceIn(MIN_HEIGHT_RATIO, 1f)) }

    var sourceFilter: Int
        get() = prefs.getInt(KEY_SOURCE_FILTER, 0)
        set(value) = prefs.edit { putInt(KEY_SOURCE_FILTER, value) }

    var modeFilter: Int
        get() = prefs.getInt(KEY_MODE_FILTER, 0)
        set(value) = prefs.edit { putInt(KEY_MODE_FILTER, value) }

    var densityLimit: Int
        get() = prefs.getInt(KEY_DENSITY_LIMIT, 0)
        set(value) = prefs.edit { putInt(KEY_DENSITY_LIMIT, value.coerceIn(0, MAX_DENSITY_LIMIT)) }

    var chConvert: Int
        get() = prefs.getInt(KEY_CH_CONVERT, 0)
        set(value) = prefs.edit { putInt(KEY_CH_CONVERT, value.coerceIn(0, 2)) }

    var antiOverlap: Boolean
        get() = prefs.getBoolean(KEY_ANTI_OVERLAP, false)
        set(value) = prefs.edit { putBoolean(KEY_ANTI_OVERLAP, value) }

    /** 自定义 misaka API 地址（需包含 /api/v1/{token}），留空使用内置地址 */
    var customApiBaseUrl: String
        get() = prefs.getString(KEY_CUSTOM_API, "").orEmpty()
        set(value) = prefs.edit { putString(KEY_CUSTOM_API, value.trim()) }

    val apiBaseUrl: String
        get() = customApiBaseUrl.trim().trimEnd('/').ifEmpty { DEFAULT_API_BASE_URL }

    // ---- 匹配记忆 ----

    fun getSavedAnime(animeKey: String): Pair<Long, String>? {
        val json = prefs.getString(KEY_PREFIX_ANIME + animeKey, null) ?: return null
        return runCatching {
            val obj = JSONObject(json)
            obj.getLong("animeId") to obj.getString("animeTitle")
        }.getOrNull()
    }

    fun saveAnime(animeKey: String, animeId: Long, animeTitle: String) {
        val json = JSONObject()
            .put("animeId", animeId)
            .put("animeTitle", animeTitle)
            .toString()
        prefs.edit { putString(KEY_PREFIX_ANIME + animeKey, json) }
    }

    fun getSavedEpisode(episodeKey: String): SavedDanmakuMatch? {
        val json = prefs.getString(KEY_PREFIX_EPISODE + episodeKey, null) ?: return null
        return runCatching {
            val obj = JSONObject(json)
            SavedDanmakuMatch(
                episodeId = obj.getLong("episodeId"),
                animeTitle = obj.getString("animeTitle"),
                episodeTitle = obj.getString("episodeTitle"),
                relatedEpisodeIds = obj.optJSONArray("relatedEpisodeIds")?.let { array ->
                    buildList {
                        for (index in 0 until array.length()) {
                            array.optLong(index)
                                .takeIf { id -> id > 0 }
                                ?.let(::add)
                        }
                    }
                }.orEmpty(),
                multiSourceResolved = obj.optBoolean("multiSourceResolved", false),
            )
        }.getOrNull()
    }

    fun saveEpisode(episodeKey: String, match: SavedDanmakuMatch) {
        val relatedEpisodeIds = JSONArray().apply {
            match.relatedEpisodeIds
                .filter { episodeId -> episodeId != match.episodeId }
                .distinct()
                .forEach(::put)
        }
        val json = JSONObject()
            .put("episodeId", match.episodeId)
            .put("animeTitle", match.animeTitle)
            .put("episodeTitle", match.episodeTitle)
            .put("relatedEpisodeIds", relatedEpisodeIds)
            .put("multiSourceResolved", match.multiSourceResolved)
            .toString()
        prefs.edit { putString(KEY_PREFIX_EPISODE + episodeKey, json) }
    }

    /** 清空番剧/剧集匹配记忆。切换弹幕服务后旧 episodeId 不再有效。 */
    fun clearMatchMemory() {
        val keys = prefs.all.keys.filter { key ->
            key.startsWith(KEY_PREFIX_ANIME) || key.startsWith(KEY_PREFIX_EPISODE)
        }
        prefs.edit {
            keys.forEach { key -> remove(key) }
        }
    }

    /** v1.1.x 保存的是 dandanplay 的 episodeId，升级到 misaka 后需要重新匹配。 */
    private fun migrateMatchMemory() {
        if (prefs.getString(KEY_MATCH_SCHEMA, null) == MATCH_SCHEMA_VERSION) return
        clearMatchMemory()
        prefs.edit { putString(KEY_MATCH_SCHEMA, MATCH_SCHEMA_VERSION) }
    }

    /** v1.1.x 若手动保存过弹弹play 代理地址，升级后清空以回落到内置 misaka。 */
    private fun migrateLegacyApiBase() {
        val base = customApiBaseUrl
        if (base.contains("ddplay-api.930524.xyz") || base.contains("api.dandanplay.net")) {
            customApiBaseUrl = ""
        }
    }

    fun getOffset(episodeKey: String): Double =
        prefs.getFloat(KEY_PREFIX_OFFSET + episodeKey, 0f).toDouble()

    fun setOffset(episodeKey: String, value: Double) {
        prefs.edit { putFloat(KEY_PREFIX_OFFSET + episodeKey, value.toFloat()) }
    }

    companion object {
        /**
         * 自建御坂弹幕服务（misaka）地址，路径需包含 `/api/v1/{token}`。
         *
         * 为避免 Token 进入源码，构建时从 local.properties 的
         * `misaka.api.base`（或环境变量 MISAKA_API_BASE）注入。
         */
        val DEFAULT_API_BASE_URL: String = BuildConfig.MISAKA_API_BASE_URL

        const val SOURCE_FILTER_BILIBILI = 1
        const val SOURCE_FILTER_GAMER = 2
        const val SOURCE_FILTER_DANDAN = 4
        const val SOURCE_FILTER_OTHER = 8

        const val MODE_FILTER_BOTTOM = 1
        const val MODE_FILTER_TOP = 2
        const val MODE_FILTER_SCROLL = 4

        const val DEFAULT_OPACITY = 0.7f
        const val MIN_OPACITY = 0.1f
        const val DEFAULT_SPEED = 200
        const val MIN_SPEED = 20
        const val MAX_SPEED = 600
        const val DEFAULT_FONT_SIZE = 18
        const val MIN_FONT_SIZE = 8
        const val MAX_FONT_SIZE = 40
        const val DEFAULT_HEIGHT_RATIO = 0.9f
        const val MIN_HEIGHT_RATIO = 0.1f
        const val MAX_DENSITY_LIMIT = 3

        private const val KEY_ENABLED = "danmaku_enabled"
        private const val KEY_OPACITY = "danmaku_opacity"
        private const val KEY_SPEED = "danmaku_speed"
        private const val KEY_FONT_SIZE = "danmaku_font_size"
        private const val KEY_HEIGHT_RATIO = "danmaku_height_ratio"
        private const val KEY_SOURCE_FILTER = "danmaku_source_filter"
        private const val KEY_MODE_FILTER = "danmaku_mode_filter"
        private const val KEY_DENSITY_LIMIT = "danmaku_density_limit"
        private const val KEY_CH_CONVERT = "danmaku_ch_convert"
        private const val KEY_ANTI_OVERLAP = "danmaku_anti_overlap"
        private const val KEY_CUSTOM_API = "danmaku_custom_api"
        private const val KEY_PREFIX_ANIME = "danmaku_anime_"
        private const val KEY_PREFIX_EPISODE = "danmaku_episode_"
        private const val KEY_PREFIX_OFFSET = "danmaku_offset_"
        private const val KEY_MATCH_SCHEMA = "danmaku_match_schema"
        private const val MATCH_SCHEMA_VERSION = "misaka_v2"
    }
}
