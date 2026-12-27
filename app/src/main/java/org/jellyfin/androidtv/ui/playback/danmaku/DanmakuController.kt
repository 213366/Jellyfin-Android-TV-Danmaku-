package org.jellyfin.androidtv.ui.playback.danmaku

import android.annotation.SuppressLint
import android.content.Context
import android.text.InputType
import android.view.LayoutInflater
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import android.app.Dialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.databinding.DialogDanmakuApiSetupBinding
import org.jellyfin.androidtv.databinding.DialogDanmakuSettingsBinding
import org.jellyfin.androidtv.util.toast
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject
import timber.log.Timber
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 弹幕功能编排：匹配、拉取、过滤处理、设置菜单。
 */
@Suppress("TooManyFunctions", "TooGenericExceptionCaught")
class DanmakuController(
    private val context: Context,
    private val danmakuView: DanmakuView,
    private val scope: CoroutineScope,
) : KoinComponent {

    private val preferences: DanmakuPreferences by inject()
    private val client: MisakaClient by inject()
    private val apiClient: ApiClient = get()

    private var currentItemId: UUID? = null
    private var currentItem: BaseItemDto? = null
    private var currentFileName: String? = null
    private var animeKey: String? = null
    private var episodeKey: String? = null
    private var episodeIndex: Int = 1
    private var rawComments: List<DanmakuComment> = emptyList()
    private var currentMatch: SavedDanmakuMatch? = null
    private var loadJob: Job? = null
    private var settingsDialog: Dialog? = null
    private var apiSetupDialog: AlertDialog? = null
    private var manualMatchDialog: AlertDialog? = null
    private val loadedCommentIds = mutableSetOf<Long>()

    init {
        applyViewConfig()
        danmakuView.danmakuVisible = preferences.enabled
    }

    // ---- 生命周期入口 ----

    /**
     * Android TV 版使用 [BaseItemDto] 作为当前播放项
     */
    fun onMediaItemChanged(item: BaseItemDto?) {
        if (item == null) return
        val newItemId = item.id
        if (newItemId == currentItemId) return

        loadJob?.cancel()
        currentItemId = newItemId
        currentItem = item
        currentFileName = resolveFileName(item)
        rawComments = emptyList()
        loadedCommentIds.clear()
        currentMatch = null
        danmakuView.clear()

        animeKey = (item.seasonId ?: item.id).toString()
        episodeIndex = item.indexNumber ?: 1
        episodeKey = "${animeKey}_$episodeIndex"

        applyViewConfig()
        danmakuView.danmakuVisible = preferences.enabled

        if (preferences.enabled) {
            reload(showToast = false)
        }
    }

    fun destroy() {
        loadJob?.cancel()
        settingsDialog?.dismiss()
        settingsDialog = null
        apiSetupDialog?.dismiss()
        apiSetupDialog = null
        manualMatchDialog?.dismiss()
        manualMatchDialog = null
    }

    // ---- 加载流程 ----

    private fun reload(showToast: Boolean = true) {
        if (currentItemId == null) return
        if (preferences.apiBaseUrl.isBlank()) {
            showApiSetupDialog()
            return
        }
        loadJob?.cancel()
        rawComments = emptyList()
        loadedCommentIds.clear()
        danmakuView.clear()
        loadJob = scope.launch {
            try {
                val match = autoMatch { partialMatch ->
                    streamComments(partialMatch)
                }
                if (match == null) {
                    if (showToast) context.toast(R.string.danmaku_no_match)
                    return@launch
                }
                currentMatch = match
                streamComments(match)
                notifyLoaded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to load danmaku")
                if (showToast) context.toast(R.string.danmaku_load_failed)
            }
        }
    }

    /**
     * 某个 episodeId 一旦有结果就先显示出来，其余关联源继续并发拉取并逐批合并。
     */
    private suspend fun streamComments(match: SavedDanmakuMatch) {
        currentMatch = match
        val missingIds = match.allEpisodeIds.filterNot(loadedCommentIds::contains)
        if (missingIds.isEmpty()) return

        val requestedMatch = match.copy(
            episodeId = missingIds.first(),
            relatedEpisodeIds = missingIds.drop(1),
        )
        rawComments = loadComments(
            match = requestedMatch,
            initialComments = rawComments,
        ) { partialComments ->
            rawComments = partialComments
            applyProcessedComments()
        }
        loadedCommentIds += missingIds
    }

    @Suppress("ReturnCount")
    private suspend fun autoMatch(onMatchAvailable: suspend (SavedDanmakuMatch) -> Unit): SavedDanmakuMatch? {
        val episodeKey = episodeKey ?: return null
        val animeKey = animeKey ?: return null
        val item = currentItem ?: return null

        // 已完成多源解析的记忆可以直接复用。
        val savedMatch = preferences.getSavedEpisode(episodeKey)
        if (savedMatch != null) {
            onMatchAvailable(savedMatch)
            if (savedMatch.multiSourceResolved) return savedMatch
        }

        val animeName = buildAnimeName(item)
        if (animeName == null) {
            matchByFileName()?.let { match ->
                if (savedMatch == null) onMatchAvailable(match)
                preferences.saveEpisode(episodeKey, match)
                return match
            }
            return null
        }
        // 回退0：手动匹配过本番后，用记忆的番剧标题再搜一次。
        // 某些标题带季号/别名时按原名搜不到（如"正相反的你和我2"需搜"相反的你"），
        // 手动匹配保存的标题是已验证可搜到的关键词，之后本季剧集都能自动匹配。
        val savedAnime = preferences.getSavedAnime(animeKey)
        // 先用作品名中的核心词检索，避免 misaka 把「第一季/带副标题的续季」模糊成同一部作品。
        val searchKeyword = buildSearchKeyword(item.seriesName ?: animeName)
        var results = client.searchEpisodes(preferences.apiBaseUrl, searchKeyword)
        if (results.isEmpty() && savedAnime != null && savedAnime.second != animeName) {
            results = client.searchEpisodes(preferences.apiBaseUrl, savedAnime.second)
        }

        if (results.isEmpty()) {
            val originalTitle = fetchOriginalTitle(item.seriesId ?: item.id)
            if (!originalTitle.isNullOrBlank() && originalTitle != animeName) {
                results = client.searchEpisodes(preferences.apiBaseUrl, originalTitle)
            }
        }

        val season = item.parentIndexNumber ?: 1
        if (results.isEmpty() || (results.size > 1 && season > 1 && !results.any { anime ->
            matchesSeason(anime.animeTitle, season)
        })) {
            val seriesOnly = item.seriesName ?: item.name
            if (!seriesOnly.isNullOrBlank() && seriesOnly != animeName) {
                val fallbackResults = client.searchEpisodes(preferences.apiBaseUrl, seriesOnly)
                if (fallbackResults.isNotEmpty()) {
                    results = (results.toList() + fallbackResults.toList())
                        .distinctBy { anime -> anime.animeId }
                }
            }
        }

        if (results.isEmpty()) {
            matchByFileName()?.let { match ->
                if (savedMatch == null) onMatchAvailable(match)
                preferences.saveEpisode(episodeKey, match)
                return match
            }
            return savedMatch
        }

        val animeIdx = savedAnime
            ?.let { (animeId, _) -> results.indexOfFirst { anime -> anime.animeId == animeId } }
            ?.takeIf { idx -> idx >= 0 }
            ?: selectBestAnime(results, item, animeName)
        if (animeIdx == null) return savedMatch ?: matchByFileName()
        val anime = results[animeIdx]
        if (anime.episodes.isEmpty()) return savedMatch ?: matchByFileName()

        val standardEps = filterStandardEpisodes(anime.episodes)
        val mainEpisodes = if (standardEps.isNotEmpty()) standardEps else anime.episodes

        val searchKey = item.seriesName ?: animeName
        val relatedEpisodeIds = collectRelatedEpisodeIds(results, item, searchKey)

        // 手动/已有记忆优先；misaka 的文件名模糊匹配不能越过经过季号校验的搜索结果。
        val primaryMatch = savedMatch
        if (primaryMatch != null) {
            val mergedMatch = primaryMatch.copy(
                relatedEpisodeIds = (primaryMatch.relatedEpisodeIds + relatedEpisodeIds)
                    .filter { id -> id != primaryMatch.episodeId }
                    .distinct()
                    .take(MAX_RELATED_DANMAKU_SOURCES - 1),
                multiSourceResolved = true,
            )
            preferences.saveEpisode(episodeKey, mergedMatch)
            return mergedMatch
        }

        // 精确匹配优先：按剧集标题里的集号（第N话）直接匹配当前集号，
        // 避免弹幕库缺集/编号不连续时位置换算偏移（与 Jellyfin 的 SxxExx 集号对齐）
        val exactEpisode = mainEpisodes.firstOrNull { ep ->
            extractEpisodeNumber(ep.episodeTitle) == episodeIndex
        }
        if (exactEpisode != null) {
            val exactMatch = SavedDanmakuMatch(
                episodeId = exactEpisode.episodeId,
                animeTitle = anime.animeTitle,
                episodeTitle = exactEpisode.episodeTitle,
                relatedEpisodeIds = relatedEpisodeIds
                    .filter { id -> id != exactEpisode.episodeId }
                    .take(MAX_RELATED_DANMAKU_SOURCES - 1),
                multiSourceResolved = true,
            )
            preferences.saveEpisode(episodeKey, exactMatch)
            return exactMatch
        }

        // 位置换算回退：弹幕库不从第 1 话开始等情况（与 ede.js 一致）
        val firstStandard = findFirstStandardEpisode(mainEpisodes)
        val initialEp = firstStandard
            ?.let { EPISODE_NUMBER_REGEX.find(it.episodeTitle)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            ?: 1
        val epIdx = if (episodeIndex < initialEp) episodeIndex - 1 else episodeIndex - initialEp
        val episode = mainEpisodes.getOrNull(epIdx) ?: return null

        val match = SavedDanmakuMatch(
            episodeId = episode.episodeId,
            animeTitle = anime.animeTitle,
            episodeTitle = episode.episodeTitle,
            relatedEpisodeIds = relatedEpisodeIds
                .filter { id -> id != episode.episodeId }
                .take(MAX_RELATED_DANMAKU_SOURCES - 1),
            multiSourceResolved = true,
        )
        preferences.saveEpisode(episodeKey, match)
        return match
    }

    private suspend fun loadComments(
        match: SavedDanmakuMatch,
        initialComments: List<DanmakuComment> = emptyList(),
        onProgress: (List<DanmakuComment>) -> Unit = {},
    ): List<DanmakuComment> = coroutineScope {
        val episodeIds = match.allEpisodeIds
        val outcomes = Channel<LoadOutcome>(Channel.UNLIMITED)

        episodeIds.forEach { episodeId ->
            launch {
                val outcome = try {
                    LoadOutcome(
                        comments = client.getComments(preferences.apiBaseUrl, episodeId, preferences.chConvert),
                        error = null,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Failed to load danmaku source $episodeId")
                    LoadOutcome(comments = emptyList(), error = e)
                }
                outcomes.send(outcome)
            }
        }

        val collected = initialComments.toMutableList()
        var successCount = 0
        var firstError: Exception? = null
        repeat(episodeIds.size) {
            val outcome = outcomes.receive()
            if (outcome.error != null) {
                if (firstError == null) firstError = outcome.error
            } else {
                successCount++
                collected += outcome.comments
                onProgress(collected.toList())
            }
        }

        if (successCount == 0) {
            throw firstError ?: IllegalStateException("No danmaku source returned data")
        }
        collected
    }

    /**
     * 查找同季、同集在不同弹幕源中的 episodeId。
     * misaka 会为不同源建立独立条目，仅请求主 episodeId 会漏掉其他源的弹幕。
     */
    private fun collectRelatedEpisodeIds(
        results: List<MisakaClient.AnimeResult>,
        item: BaseItemDto,
        searchKey: String,
    ): List<Long> {
        val season = item.parentIndexNumber ?: 1
        val episodeIndex = item.indexNumber ?: return emptyList()

        return results.asSequence()
            .filter { anime -> isSameSeasonCandidate(anime, item) && isRelatedAnimeTitle(anime.animeTitle, searchKey) }
            .flatMap { anime -> anime.episodes.asSequence() }
            .filter { episode -> extractEpisodeNumber(episode.episodeTitle) == episodeIndex }
            .map(MisakaClient.EpisodeResult::episodeId)
            .distinct()
            .take(MAX_RELATED_DANMAKU_SOURCES)
            .toList()
    }

    /** misaka 的并行聚合条目带有 parallelYear，可据此区分只有副标题、没有数字季号的续季。 */
    private fun isSameSeasonCandidate(anime: MisakaClient.AnimeResult, item: BaseItemDto): Boolean {
        val taggedSeason = parseSeasonNumber(anime.animeTitle)
        if (taggedSeason != null) return taggedSeason == (item.parentIndexNumber ?: 1)
        if (anime.isParallelResult) {
            val parallelYear = anime.parallelYear ?: return false
            val itemYear = item.premiereDate?.year ?: item.productionYear
            return itemYear == null || parallelYear == itemYear
        }
        val itemTitle = normalizeAnimeTitle(item.seriesName.orEmpty())
        val animeTitle = normalizeAnimeTitle(anime.animeTitle)
        if (itemTitle.isNotEmpty() && animeTitle == itemTitle) return true
        // 第一季标题通常没有季号；带更长续季副标题的候选不能混进第一季。
        return (item.parentIndexNumber ?: 1) == 1 && itemTitle.isNotEmpty() && animeTitle.length <= itemTitle.length + 2
    }

    private fun isRelatedAnimeTitle(animeTitle: String, searchKey: String): Boolean {
        val anime = normalizeAnimeTitle(animeTitle)
        val search = normalizeAnimeTitle(searchKey)
        if (anime.isBlank() || search.isBlank()) return false
        if (anime == search || anime.contains(search) || search.contains(anime)) return true

        val length = max(anime.length, search.length)
        return length > 0 && longestCommonSubsequenceLength(anime, search).toDouble() / length >= MIN_TITLE_SIMILARITY
    }

    private fun normalizeAnimeTitle(title: String): String {
        return title
            .replace(MISAKA_TITLE_META_REGEX, "")
            .replace(SEASON_INDICATOR_REGEX, "")
            .replace("與", "与")
            .replace("話", "话")
            .filter { character -> character.isLetterOrDigit() }
            .lowercase()
    }

    private fun longestCommonSubsequenceLength(left: String, right: String): Int {
        var previous = IntArray(right.length + 1)
        var current = IntArray(right.length + 1)
        for (leftChar in left) {
            for (rightIndex in right.indices) {
                current[rightIndex + 1] = if (leftChar == right[rightIndex]) {
                    previous[rightIndex] + 1
                } else {
                    max(previous[rightIndex + 1], current[rightIndex])
                }
            }
            val swap = previous
            previous = current
            current = swap
            current.fill(0)
        }
        return previous[right.length]
    }

    private fun extractEpisodeNumber(title: String): Int? {
        return EPISODE_NUMBER_REGEX.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: EPISODE_CODE_REGEX.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: BARE_EPISODE_REGEX.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private data class LoadOutcome(
        val comments: List<DanmakuComment>,
        val error: Exception?,
    )

    private fun buildAnimeName(item: BaseItemDto): String? {
        var name = item.seriesName ?: item.name ?: return null
        val season = item.parentIndexNumber
        if (season != null && season > 1) {
            name += " $season"
        }
        return name
    }

    /** 取「…的下克上：…」这类标题中的稳定核心词，供同系列多季统一检索。 */
    private fun buildSearchKeyword(title: String): String {
        val base = title
            .substringBefore('〜')
            .substringBefore('～')
            .substringBefore('~')
            .substringBefore('：')
            .substringBefore(':')
            .substringBefore('！')
            .substringBefore('!')
            .trim()
        return base.substringAfterLast('的', missingDelimiterValue = "").takeIf { it.length >= 2 } ?: base
    }

    /**
     * 依次尝试真实文件名和「剧名 - 集号」构造名。
     * misaka 的 match 对罗马音/英文文件名最敏感，构造名用于拿不到媒体路径时兜底。
     */
    private suspend fun matchByFileName(): SavedDanmakuMatch? {
        val item = currentItem ?: return null
        val candidates = buildList {
            currentFileName?.takeIf(String::isNotBlank)?.let(::add)
            buildMatchFileName(item)?.let { name -> if (name !in this) add(name) }
        }

        for (fileName in candidates) {
            val match = client.match(preferences.apiBaseUrl, fileName) ?: continue
            return SavedDanmakuMatch(
                episodeId = match.episodeId,
                animeTitle = match.animeTitle,
                episodeTitle = match.episodeTitle,
            )
        }
        return null
    }

    private fun buildMatchFileName(item: BaseItemDto): String? {
        val title = item.seriesName ?: item.name ?: return null
        val episodeIndex = item.indexNumber
        return if (episodeIndex != null) {
            "$title - ${episodeIndex.toString().padStart(2, '0')}.mkv"
        } else {
            "$title.mkv"
        }
    }

    private fun resolveFileName(item: BaseItemDto): String? {
        val candidates = sequenceOf(
            item.path,
            item.mediaSources?.firstOrNull()?.path,
        )
        return candidates
            .mapNotNull(::toFileName)
            .firstOrNull { name -> name !in GENERIC_STREAM_NAMES }
    }

    private fun toFileName(path: String?): String? {
        if (path.isNullOrBlank()) return null
        val cleanPath = path.substringBefore('?').substringBefore('#').trimEnd('/')
        val name = cleanPath.substringAfterLast('/').substringAfterLast('\\')
        if (name.isBlank() || !name.contains('.')) return null
        return name
    }

    /** public 版没有内置 misaka 地址时，在首次播放前要求配置。 */
    private fun showApiSetupDialog() {
        if (apiSetupDialog?.isShowing == true) return

        val binding = DialogDanmakuApiSetupBinding.inflate(LayoutInflater.from(context))
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.danmaku_api_setup_title)
            .setView(binding.root)
            .setPositiveButton(R.string.danmaku_api_save, null)
            .setNeutralButton(R.string.danmaku_api_test, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        apiSetupDialog = dialog

        dialog.setOnDismissListener {
            apiSetupDialog = null
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val base = resolveApiBase(binding) ?: return@setOnClickListener
                preferences.customApiBaseUrl = base
                preferences.clearMatchMemory()
                dialog.dismiss()
                reload()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val base = resolveApiBase(binding) ?: return@setOnClickListener
                val testButton = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                binding.danmakuApiSetupStatus.setText(R.string.danmaku_api_testing)
                testButton.isEnabled = false
                scope.launch {
                    val version = client.getVersion(base)
                    withContext(Dispatchers.Main) {
                        if (!dialog.isShowing) return@withContext
                        binding.danmakuApiSetupStatus.text = if (version != null) {
                            context.getString(R.string.danmaku_api_test_ok, version)
                        } else {
                            context.getString(R.string.danmaku_api_test_failed)
                        }
                        testButton.isEnabled = true
                    }
                }
            }
        }
        dialog.show()
    }

    private fun resolveApiBase(binding: DialogDanmakuApiSetupBinding): String? {
        val server = binding.danmakuApiServerInput.text.toString().trim().trimEnd('/')
        val token = binding.danmakuApiTokenInput.text.toString().trim()
        val base = when {
            server.isBlank() -> null
            server.contains("/api/v1/") -> server
            token.isNotBlank() -> "$server/api/v1/$token"
            else -> null
        }
        if (base == null) {
            binding.danmakuApiSetupStatus.setText(
                if (server.isNotBlank() && token.isBlank()) {
                    R.string.danmaku_api_token_required
                } else {
                    R.string.danmaku_api_invalid
                },
            )
            return null
        }
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            binding.danmakuApiSetupStatus.setText(R.string.danmaku_api_invalid)
            return null
        }
        return base
    }

    @Suppress("ReturnCount")
    private fun selectBestAnime(
        results: List<MisakaClient.AnimeResult>,
        item: BaseItemDto,
        searchKey: String,
    ): Int? {
        if (results.size == 1) return 0

        val season = item.parentIndexNumber ?: 1
        val episodeIndex = item.indexNumber ?: 1

        val scores = results.mapIndexed { idx, anime ->
            val standardEps = filterStandardEpisodes(anime.episodes)
            val allEps = if (standardEps.isNotEmpty()) standardEps else anime.episodes
            val firstEp = findFirstStandardEpisode(allEps)
            val initialEp = firstEp
                ?.let { EPISODE_NUMBER_REGEX.find(it.episodeTitle)?.groupValues?.getOrNull(1)?.toIntOrNull() }
                ?: 1
            val maxEp = initialEp + allEps.size - 1
            val coversEpisode = episodeIndex in initialEp..maxEp

            var score = 100000
            val taggedSeason = parseSeasonNumber(anime.animeTitle)
            val itemYear = item.premiereDate?.year ?: item.productionYear
            val normalizedItemTitle = normalizeAnimeTitle(item.seriesName ?: searchKey)
            val normalizedAnimeTitle = normalizeAnimeTitle(anime.animeTitle)
            when {
                taggedSeason != null && taggedSeason == season -> score -= 120000
                taggedSeason != null -> score += 100000
                anime.isParallelResult && anime.parallelYear != null -> {
                    score += if (anime.parallelYear == itemYear) -120000 else 100000
                }
                normalizedAnimeTitle.isNotEmpty() && normalizedAnimeTitle == normalizedItemTitle -> score -= 120000
                season == 1 -> score -= 30000
                else -> score += 20000
            }
            if (coversEpisode) score -= 50000
            if (anime.type == "tvseries") score -= 10000
            if (season == 1 && !hasSeasonIndicator(anime.animeTitle)) score -= 5000

            if (anime.animeTitle.contains(searchKey, ignoreCase = true) ||
                searchKey.contains(anime.animeTitle, ignoreCase = true)) {
                score -= 20000
            }

            score += anime.animeTitle.length
            idx to score
        }

        return scores.minByOrNull { it.second }?.first
    }

    private fun matchesSeason(title: String, season: Int): Boolean {
        return parseSeasonNumber(title) == season
    }

    private fun hasSeasonIndicator(title: String): Boolean {
        return parseSeasonNumber(title) != null
    }

    private fun parseSeasonNumber(title: String): Int? {
        ARABIC_SEASON_REGEX.find(title)?.let { match ->
            return (match.groupValues.getOrNull(1)?.takeIf(String::isNotEmpty)
                ?: match.groupValues.getOrNull(2))?.toIntOrNull()
        }
        val numeral = CHINESE_SEASON_REGEX.find(title)?.groupValues?.getOrNull(1) ?: return null
        val digits = mapOf('一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        if ('十' !in numeral) return digits[numeral.singleOrNull() ?: return null]
        val parts = numeral.split('十', limit = 2)
        val tens = if (parts[0].isEmpty()) 1 else digits[parts[0].singleOrNull() ?: return null] ?: return null
        val ones = if (parts[1].isEmpty()) 0 else digits[parts[1].singleOrNull() ?: return null] ?: return null
        return tens * 10 + ones
    }

    private suspend fun fetchOriginalTitle(seriesId: UUID?): String? {
        if (seriesId == null) return null
        return runCatching {
            withContext(Dispatchers.IO) {
                apiClient.userLibraryApi.getItem(itemId = seriesId).content.originalTitle
            }
        }.getOrNull()
    }

    private fun notifyLoaded() {
        val match = currentMatch ?: return
        val title = listOf(match.animeTitle, match.episodeTitle)
            .filter(String::isNotBlank)
            .joinToString(" - ")
        context.toast(context.getString(R.string.danmaku_loaded_toast, rawComments.size, title))
    }

    // ---- 弹幕预处理 ----

    private fun applyProcessedComments() {
        danmakuView.setComments(processComments())
    }

    private fun processComments(): List<DanmakuComment> {
        val sourceFilter = preferences.sourceFilter
        val modeFilter = preferences.modeFilter
        val offset = episodeKey?.let(preferences::getOffset) ?: 0.0

        val seen = HashSet<String>(rawComments.size)
        val filtered = rawComments
            .filter { comment ->
                seen.add("${comment.timeSeconds},${comment.mode},${comment.colorRgb}|${comment.text}") &&
                    !isSourceBlocked(comment.source, sourceFilter) &&
                    !isModeBlocked(comment.mode, modeFilter)
            }
            .sortedBy(DanmakuComment::timeSeconds)

        val densityLimited = when {
            preferences.densityLimit > 0 -> applyDensityLimit(filtered, preferences.densityLimit)
            else -> filtered
        }

        return when {
            offset != 0.0 -> densityLimited.map { comment ->
                comment.copy(timeSeconds = comment.timeSeconds + offset)
            }
            else -> densityLimited
        }
    }

    private fun isSourceBlocked(source: DanmakuSource, filter: Int): Boolean = when (source) {
        DanmakuSource.BILIBILI -> filter and DanmakuPreferences.SOURCE_FILTER_BILIBILI != 0
        DanmakuSource.GAMER -> filter and DanmakuPreferences.SOURCE_FILTER_GAMER != 0
        DanmakuSource.DANDAN -> filter and DanmakuPreferences.SOURCE_FILTER_DANDAN != 0
        DanmakuSource.OTHER -> filter and DanmakuPreferences.SOURCE_FILTER_OTHER != 0
    }

    private fun isModeBlocked(mode: DanmakuMode, filter: Int): Boolean = when (mode) {
        DanmakuMode.BOTTOM -> filter and DanmakuPreferences.MODE_FILTER_BOTTOM != 0
        DanmakuMode.TOP -> filter and DanmakuPreferences.MODE_FILTER_TOP != 0
        DanmakuMode.SCROLL -> filter and DanmakuPreferences.MODE_FILTER_SCROLL != 0
    }

    @Suppress("MagicNumber")
    private fun applyDensityLimit(comments: List<DanmakuComment>, level: Int): List<DanmakuComment> {
        val metrics = context.resources.displayMetrics
        val width = danmakuView.width.takeIf { it > 0 } ?: metrics.widthPixels
        val height = danmakuView.height.takeIf { it > 0 } ?: metrics.heightPixels
        val fontPx = preferences.fontSizeSp * metrics.scaledDensity
        val speedPx = preferences.speed * metrics.density

        val durationSec = max(1.0, ceil(width / speedPx.toDouble()))
        val lines = max(1, (height * preferences.heightRatio / (fontPx * 1.35f)).toInt() - 1)
        val scrollLimit = (9 - level * 2) * lines
        val verticalLimit = max(lines - 1, 1)

        val scrollBuckets = HashMap<Long, Int>()
        val verticalBuckets = HashMap<Long, Int>()

        return comments.filter { comment ->
            val bucket = ceil(comment.timeSeconds / durationSec).toLong()
            when (comment.mode) {
                DanmakuMode.SCROLL -> {
                    val count = (scrollBuckets[bucket] ?: 0) + 1
                    scrollBuckets[bucket] = count
                    count <= scrollLimit
                }
                else -> {
                    val count = (verticalBuckets[bucket] ?: 0) + 1
                    verticalBuckets[bucket] = count
                    count <= verticalLimit
                }
            }
        }
    }

    private fun applyViewConfig() {
        danmakuView.applyConfig(
            DanmakuView.Config(
                opacity = preferences.opacity,
                fontSizeSp = preferences.fontSizeSp,
                speedDpPerSecond = preferences.speed,
                heightRatio = preferences.heightRatio,
                antiOverlap = preferences.antiOverlap,
            ),
        )
    }

    // ---- 手动匹配 ----

    private fun showManualMatchDialog() {
        manualMatchDialog?.dismiss()

        val density = context.resources.displayMetrics.density
        val editText = object : EditText(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_MENU ||
                    event.keyCode == KeyEvent.KEYCODE_TV ||
                    event.keyCode == KeyEvent.KEYCODE_GRAVE
                ) {
                    if (event.action == KeyEvent.ACTION_DOWN) deleteBeforeCursor(this)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setText(currentItem?.let(::buildAnimeName).orEmpty())
            setSelection(text.length)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            hint = context.getString(R.string.danmaku_search_title)
        }
        val hintView = TextView(context).apply {
            setText(R.string.danmaku_search_remote_hint)
            textSize = 13f
            alpha = 0.68f
            setPadding(0, (8 * density).toInt(), 0, 0)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22 * density).toInt(), (8 * density).toInt(), (22 * density).toInt(), 0)
            addView(editText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(hintView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.danmaku_search_title)
            .setView(content)
            .setPositiveButton(R.string.danmaku_search_action, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        manualMatchDialog = dialog

        dialog.setOnShowListener {
            val searchButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val cancelButton = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            val submitSearch = {
                val name = editText.text.toString().trim()
                if (name.isNotEmpty()) {
                    dialog.dismiss()
                    searchAndSelect(name)
                }
            }

            searchButton.setOnClickListener { submitSearch() }
            editText.setOnEditorActionListener { _, actionId, event ->
                when {
                    actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE -> {
                        submitSearch()
                        true
                    }
                    event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN -> {
                        submitSearch()
                        true
                    }
                    else -> false
                }
            }

            editText.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when {
                    keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_TAB -> {
                        searchButton.requestFocus()
                        true
                    }
                    keyCode == KeyEvent.KEYCODE_DPAD_RIGHT &&
                        editText.selectionStart == editText.text.length -> {
                        searchButton.requestFocus()
                        true
                    }
                    else -> false
                }
            }

            val returnToEditor = View.OnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_LEFT)
                ) {
                    editText.requestFocus()
                    true
                } else {
                    false
                }
            }
            searchButton.setOnKeyListener(returnToEditor)
            cancelButton.setOnKeyListener(returnToEditor)

            editText.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) showSoftKeyboard(editText) else hideSoftKeyboard(editText)
            }
            searchButton.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) hideSoftKeyboard(editText)
            }
            cancelButton.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) hideSoftKeyboard(editText)
            }

            editText.requestFocus()
            editText.postDelayed({
                if (dialog.isShowing) {
                    editText.setSelection(editText.text.length)
                    showSoftKeyboard(editText)
                }
            }, KEYBOARD_SHOW_DELAY_MS)
        }
        dialog.setOnDismissListener {
            hideSoftKeyboard(editText)
            if (manualMatchDialog === dialog) manualMatchDialog = null
        }
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE,
        )
        dialog.show()
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE,
        )
    }

    private fun deleteBeforeCursor(editText: EditText) {
        val editable = editText.text ?: return
        val selectionStart = editText.selectionStart
        val selectionEnd = editText.selectionEnd
        val start = min(selectionStart, selectionEnd).coerceAtLeast(0)
        val end = max(selectionStart, selectionEnd).coerceAtLeast(0)
        if (start != end) {
            editable.delete(start, end)
            editText.setSelection(start)
        } else if (start > 0) {
            editable.delete(start - 1, start)
            editText.setSelection(start - 1)
        }
    }

    private fun showSoftKeyboard(editText: EditText) {
        val inputMethodManager = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        editText.requestFocus()
        inputMethodManager.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideSoftKeyboard(editText: EditText) {
        val inputMethodManager = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        inputMethodManager.hideSoftInputFromWindow(editText.windowToken, 0)
    }

    private fun searchAndSelect(name: String) {
        scope.launch {
            try {
                val results = client.searchEpisodes(preferences.apiBaseUrl, name)
                if (results.isEmpty()) {
                    context.toast(R.string.danmaku_no_match)
                    return@launch
                }
                showAnimeSelectDialog(results)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Danmaku search failed")
                context.toast(R.string.danmaku_load_failed)
            }
        }
    }

    private fun showAnimeSelectDialog(results: List<MisakaClient.AnimeResult>) {
        val titles = results
            .map { anime -> "${anime.animeTitle}（${anime.typeDescription}）" }
            .toTypedArray()
        AlertDialog.Builder(context)
            .setTitle(R.string.danmaku_select_anime)
            .setItems(titles) { _, which -> showEpisodeSelectDialog(results[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showEpisodeSelectDialog(anime: MisakaClient.AnimeResult) {
        if (anime.episodes.isEmpty()) {
            context.toast(R.string.danmaku_no_match)
            return
        }
        val titles = anime.episodes.map(MisakaClient.EpisodeResult::episodeTitle).toTypedArray()
        AlertDialog.Builder(context)
            .setTitle(R.string.danmaku_select_episode)
            .setItems(titles) { _, which -> onManualMatchSelected(anime, anime.episodes[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun onManualMatchSelected(anime: MisakaClient.AnimeResult, episode: MisakaClient.EpisodeResult) {
        val animeKey = animeKey ?: return
        val episodeKey = episodeKey ?: return
        preferences.saveAnime(animeKey, anime.animeId, anime.animeTitle)
        val match = SavedDanmakuMatch(
            episodeId = episode.episodeId,
            animeTitle = anime.animeTitle,
            episodeTitle = episode.episodeTitle,
            multiSourceResolved = true,
        )
        preferences.saveEpisode(episodeKey, match)
        currentMatch = match

        loadJob?.cancel()
        rawComments = emptyList()
        loadedCommentIds.clear()
        danmakuView.clear()
        loadJob = scope.launch {
            try {
                streamComments(match)
                notifyLoaded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to load danmaku")
                context.toast(R.string.danmaku_load_failed)
            }
        }
    }

    // ---- 设置菜单 ----

    @SuppressLint("SetTextI18n")
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    fun showSettings(onDismissed: (() -> Unit)? = null) {
        settingsDialog?.dismiss()

        val binding = DialogDanmakuSettingsBinding.inflate(LayoutInflater.from(context))
        val dialog = Dialog(context)
        dialog.setContentView(binding.root)
        settingsDialog = dialog

        val initialChConvert = preferences.chConvert
        val initialCustomApi = preferences.customApiBaseUrl
        val initialSourceFilter = preferences.sourceFilter
        val initialModeFilter = preferences.modeFilter
        val initialDensity = preferences.densityLimit
        val initialOffset = episodeKey?.let(preferences::getOffset) ?: 0.0

        with(binding) {
            danmakuEnabledSwitch.isChecked = preferences.enabled
            danmakuEnabledSwitch.setOnCheckedChangeListener { _, checked ->
                preferences.enabled = checked
                danmakuView.danmakuVisible = checked
                if (checked && rawComments.isEmpty() && currentItemId != null) {
                    reload()
                }
            }

            val match = currentMatch
            danmakuMatchInfo.text = when {
                match != null -> context.getString(
                    R.string.danmaku_match_info,
                    listOf(match.animeTitle, match.episodeTitle).filter(String::isNotBlank).joinToString(" - "),
                )
                else -> context.getString(R.string.danmaku_match_none)
            }
            danmakuMatchButton.setOnClickListener {
                dialog.dismiss()
                showManualMatchDialog()
            }
            danmakuReloadButton.setOnClickListener {
                dialog.dismiss()
                reload()
            }

            danmakuOffsetValue.setText(initialOffset.toString())
            danmakuOffsetMinus.setOnClickListener {
                val value = danmakuOffsetValue.text.toString().toDoubleOrNull() ?: 0.0
                danmakuOffsetValue.setText((value - OFFSET_STEP_SECONDS).toString())
            }
            danmakuOffsetPlus.setOnClickListener {
                val value = danmakuOffsetValue.text.toString().toDoubleOrNull() ?: 0.0
                danmakuOffsetValue.setText((value + OFFSET_STEP_SECONDS).toString())
            }

            setupSeekBar(
                seekBar = danmakuOpacitySeekbar,
                min = MIN_OPACITY_PERCENT,
                max = MAX_PERCENT,
                value = (preferences.opacity * MAX_PERCENT).toInt(),
                updateLabel = { value ->
                    danmakuOpacityLabel.text = context.getString(R.string.danmaku_opacity_label, value)
                },
            ) { value ->
                preferences.opacity = value / MAX_PERCENT.toFloat()
                applyViewConfig()
            }
            setupSeekBar(
                seekBar = danmakuFontSizeSeekbar,
                min = DanmakuPreferences.MIN_FONT_SIZE,
                max = DanmakuPreferences.MAX_FONT_SIZE,
                value = preferences.fontSizeSp,
                updateLabel = { value ->
                    danmakuFontSizeLabel.text = context.getString(R.string.danmaku_font_size_label, value)
                },
            ) { value ->
                preferences.fontSizeSp = value
                applyViewConfig()
            }
            setupSeekBar(
                seekBar = danmakuSpeedSeekbar,
                min = DanmakuPreferences.MIN_SPEED,
                max = DanmakuPreferences.MAX_SPEED,
                value = preferences.speed,
                updateLabel = { value ->
                    danmakuSpeedLabel.text = context.getString(R.string.danmaku_speed_label, value)
                },
            ) { value ->
                preferences.speed = value
                applyViewConfig()
            }
            setupSeekBar(
                seekBar = danmakuHeightSeekbar,
                min = MIN_HEIGHT_PERCENT,
                max = MAX_PERCENT,
                value = (preferences.heightRatio * MAX_PERCENT).toInt(),
                updateLabel = { value ->
                    danmakuHeightLabel.text = context.getString(R.string.danmaku_display_area_label, value)
                },
            ) { value ->
                preferences.heightRatio = value / MAX_PERCENT.toFloat()
                applyViewConfig()
            }

            danmakuModeScroll.isChecked = preferences.modeFilter and DanmakuPreferences.MODE_FILTER_SCROLL == 0
            danmakuModeTop.isChecked = preferences.modeFilter and DanmakuPreferences.MODE_FILTER_TOP == 0
            danmakuModeBottom.isChecked = preferences.modeFilter and DanmakuPreferences.MODE_FILTER_BOTTOM == 0

            danmakuSourceBilibili.isChecked = preferences.sourceFilter and DanmakuPreferences.SOURCE_FILTER_BILIBILI == 0
            danmakuSourceGamer.isChecked = preferences.sourceFilter and DanmakuPreferences.SOURCE_FILTER_GAMER == 0
            danmakuSourceDandan.isChecked = preferences.sourceFilter and DanmakuPreferences.SOURCE_FILTER_DANDAN == 0
            danmakuSourceOther.isChecked = preferences.sourceFilter and DanmakuPreferences.SOURCE_FILTER_OTHER == 0

            val densityButtons = listOf(danmakuDensity0, danmakuDensity1, danmakuDensity2, danmakuDensity3)
            densityButtons.getOrNull(preferences.densityLimit)?.isChecked = true

            val chButtons = listOf(danmakuCh0, danmakuCh1, danmakuCh2)
            chButtons.getOrNull(preferences.chConvert)?.isChecked = true

            danmakuAntiOverlapSwitch.isChecked = preferences.antiOverlap
            danmakuCustomApiInput.setText(preferences.customApiBaseUrl)

            dialog.setOnDismissListener {
                settingsDialog = null

                var modeFilter = 0
                if (!danmakuModeBottom.isChecked) modeFilter = modeFilter or DanmakuPreferences.MODE_FILTER_BOTTOM
                if (!danmakuModeTop.isChecked) modeFilter = modeFilter or DanmakuPreferences.MODE_FILTER_TOP
                if (!danmakuModeScroll.isChecked) modeFilter = modeFilter or DanmakuPreferences.MODE_FILTER_SCROLL
                preferences.modeFilter = modeFilter

                var sourceFilter = 0
                if (!danmakuSourceBilibili.isChecked) {
                    sourceFilter = sourceFilter or DanmakuPreferences.SOURCE_FILTER_BILIBILI
                }
                if (!danmakuSourceGamer.isChecked) sourceFilter = sourceFilter or DanmakuPreferences.SOURCE_FILTER_GAMER
                if (!danmakuSourceDandan.isChecked) {
                    sourceFilter = sourceFilter or DanmakuPreferences.SOURCE_FILTER_DANDAN
                }
                if (!danmakuSourceOther.isChecked) sourceFilter = sourceFilter or DanmakuPreferences.SOURCE_FILTER_OTHER
                preferences.sourceFilter = sourceFilter

                preferences.densityLimit = densityButtons.indexOfFirst { button -> button.isChecked }.coerceAtLeast(0)
                preferences.chConvert = chButtons.indexOfFirst { button -> button.isChecked }.coerceAtLeast(0)
                preferences.antiOverlap = danmakuAntiOverlapSwitch.isChecked
                preferences.customApiBaseUrl = danmakuCustomApiInput.text.toString()

                val offset = danmakuOffsetValue.text.toString().toDoubleOrNull() ?: initialOffset
                episodeKey?.let { key -> preferences.setOffset(key, offset) }

                applyViewConfig()

                if (preferences.customApiBaseUrl != initialCustomApi) {
                    preferences.clearMatchMemory()
                }

                val needsRefetch = preferences.chConvert != initialChConvert ||
                    preferences.customApiBaseUrl != initialCustomApi
                val needsReprocess = preferences.sourceFilter != initialSourceFilter ||
                    preferences.modeFilter != initialModeFilter ||
                    preferences.densityLimit != initialDensity ||
                    offset != initialOffset

                when {
                    needsRefetch && preferences.enabled -> reload()
                    needsReprocess && rawComments.isNotEmpty() -> applyProcessedComments()
                }

                onDismissed?.invoke()
            }
        }

        dialog.show()
    }

    private fun setupSeekBar(
        seekBar: SeekBar,
        min: Int,
        max: Int,
        value: Int,
        updateLabel: (Int) -> Unit,
        onValueChanged: (Int) -> Unit,
    ) {
        seekBar.max = max - min
        seekBar.progress = (value - min).coerceIn(0, max - min)
        updateLabel(value)
        seekBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    updateLabel(progress + min)
                    if (fromUser) onValueChanged(progress + min)
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            },
        )
    }

    companion object {
        private val EPISODE_NUMBER_REGEX = Regex("""第\s*(\d+)\s*[话話集]""")
        private val EPISODE_CODE_REGEX = Regex("""(?:S\d+\s*)?E(?:P)?\s*0*(\d+)(?:\D|$)""", RegexOption.IGNORE_CASE)
        private val BARE_EPISODE_REGEX = Regex("""^\s*0*(\d{1,4})(?:\s|$|[.、,:：-])""")
        private val ARABIC_SEASON_REGEX = Regex("""第\s*(\d+)\s*[季期部]|\bSeason\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val CHINESE_SEASON_REGEX = Regex("""第\s*([一二三四五六七八九十]+)\s*[季期部]""")
        private val SEASON_INDICATOR_REGEX = Regex("""第\s*[0-9一二三四五六七八九十]+\s*[季期部]|Season\s*\d+""", RegexOption.IGNORE_CASE)
        private val MISAKA_TITLE_META_REGEX = Regex("""[（(][^（）()]*(?:库内|搜索|别名)[^（）()]*[）)]""")
        private val GENERIC_STREAM_NAMES = setOf("stream.mp4", "stream.mkv", "video.mp4", "playlist.m3u8")
        private const val OFFSET_STEP_SECONDS = 0.5
        private const val MAX_PERCENT = 100
        private const val MIN_OPACITY_PERCENT = 10
        private const val MIN_HEIGHT_PERCENT = 10
        private const val MAX_RELATED_DANMAKU_SOURCES = 4
        private const val MIN_TITLE_SIMILARITY = 0.72
        private const val KEYBOARD_SHOW_DELAY_MS = 200L
    }

    private fun findFirstStandardEpisode(episodes: List<MisakaClient.EpisodeResult>): MisakaClient.EpisodeResult? {
        return episodes.firstOrNull { ep ->
            EPISODE_NUMBER_REGEX.containsMatchIn(ep.episodeTitle)
        }
    }

    private fun filterStandardEpisodes(episodes: List<MisakaClient.EpisodeResult>): List<MisakaClient.EpisodeResult> {
        return episodes.filter { ep ->
            EPISODE_NUMBER_REGEX.containsMatchIn(ep.episodeTitle)
        }
    }
}
