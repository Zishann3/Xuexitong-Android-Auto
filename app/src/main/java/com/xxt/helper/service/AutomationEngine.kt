package com.xxt.helper.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.xxt.helper.config.AppPrefs
import com.xxt.helper.config.SelectorConfig
import com.xxt.helper.util.ColorDetector
import com.xxt.helper.util.HumanGesture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * 核心自动看课协程状态机：
 * - IN_DETAIL     （章节详情页：测验跳过、任务点红绿取色分发）
 * - PLAYING_VIDEO （横屏播放页：读取时长倒计时 + 每 5 秒静默巡检加载失败重试 + 每 25 秒扫描弹窗题 + 播完返回）
 * - IN_CATALOG    （章节目录页：定位橙色未完成圆点进入 / 满屏已完则向上滚动翻页）
 */
class AutomationEngine(
    private val service: AccessibilityService,
    private val scope: CoroutineScope,
    private val gesture: HumanGesture,
    private val colorDetector: ColorDetector,
    private val onStatusUpdate: (String) -> Unit,
    private val onRunningChanged: (Boolean) -> Unit,
    private val onAlertVibrate: () -> Unit
) {

    enum class PageState {
        NOT_TARGET_APP,
        IN_DETAIL,
        PLAYING_VIDEO,
        IN_CATALOG,
        UNKNOWN
    }

    private data class UiNode(
        val className: String,
        val viewId: String,
        val text: String,
        val contentDesc: String,
        val clickable: Boolean,
        val scrollable: Boolean,
        val bounds: Rect
    ) {
        val label: String get() = text.ifEmpty { contentDesc }
    }

    private data class ScreenSnapshot(
        val packageName: String,
        val screenWidth: Int,
        val screenHeight: Int,
        val isLandscape: Boolean,
        val nodes: List<UiNode>
    )

    private data class VideoProgress(
        val currentSec: Int,
        val totalSec: Int
    ) {
        val remainingSec: Int get() = (totalSec - currentSec).coerceAtLeast(0)
    }

    private data class LoadFailDialogMatch(
        val matchedHint: String,
        val retryNode: AccessibilityNodeInfo,
        val retryBounds: Rect,
        val nodesToRecycle: List<AccessibilityNodeInfo>
    )

    private sealed class LoadFailOutcome {
        object NoDialog : LoadFailOutcome()
        data class RetriedAndRecovered(val newWaitSec: Int?) : LoadFailOutcome()
        object ReplayDetected : LoadFailOutcome()
        object AbortPlaybackLoop : LoadFailOutcome()
    }

    companion object {
        private const val TAG = "AutomationEngine"
        private const val MAX_TREE_DEPTH = 55
        private const val RECOVERY_PROGRESS_CHECK_SEC = 15
        private const val MAX_PLAYS_PER_CHAPTER = 1
        private const val REPORT_WAIT_AFTER_FINISH_MS = 3_000L
        private const val NEXT_CHAPTER_VERIFY_DELAY_MS = 3_000L
        private const val UNKNOWN_CHAPTER_TITLE = ""
        private val CHAPTER_TITLE_REGEX = Regex("""^\d+(\.\d+)+\s+.+""")
        private val FALLBACK_TITLE_IGNORE_TEXTS = setOf(
            "任务点", "下一节", "上一节", "下一章", "上一章",
            "返回", "目录", "章节", "讨论", "笔记", "更多"
        )
    }

    private var loopJob: Job? = null
    private var detailNoTaskRetryCount = 0
    private var lastCatalogSignature = ""
    private var catalogSameScreenCount = 0
    private var consecutiveVideoReplays = 0

    // 播放完成状态记忆与单节防重入计数（修复学习通 WebView 缓存不刷新导致的重复观看）
    private var justFinishedVideo: Boolean = false
    private val chapterPlayCounts = mutableMapOf<String, Int>()
    private var consecutiveBackToCatalogCount = 0

    // 单节视频加载失败重试防死循环状态
    private var consecutiveLoadFailRetries = 0
    private var hasReenteredAfterLoadFail = false
    private var reenterVerifyPending = false
    private var pendingDetailReenterWait = false
    private var lastConfirmedPlaySec: Int? = null

    val isRunning: Boolean
        get() = loopJob?.isActive == true

    fun toggle() {
        if (isRunning) {
            stop("待机")
        } else {
            start()
        }
    }

    fun start() {
        if (isRunning) return
        detailNoTaskRetryCount = 0
        lastCatalogSignature = ""
        catalogSameScreenCount = 0
        consecutiveVideoReplays = 0
        justFinishedVideo = false
        chapterPlayCounts.clear()
        consecutiveBackToCatalogCount = 0
        resetSectionLoadFailState()

        onRunningChanged(true)
        onStatusUpdate("已启动，识别页面中...")

        loopJob = scope.launch(Dispatchers.Default) {
            try {
                while (isActive) {
                    val snapshot = captureScreenSnapshot()
                    if (snapshot == null || snapshot.packageName != SelectorConfig.TARGET_PACKAGE) {
                        onStatusUpdate("等待切入学习通...")
                        delay(2_000L)
                        continue
                    }

                    when (detectPageState(snapshot)) {
                        PageState.IN_DETAIL -> handleDetailPage(snapshot)
                        PageState.PLAYING_VIDEO -> handlePlayingVideo()
                        PageState.IN_CATALOG -> handleCatalogPage(snapshot)
                        PageState.UNKNOWN -> {
                            onStatusUpdate("识别页面中...")
                            delay(2_200L)
                        }
                        PageState.NOT_TARGET_APP -> {
                            onStatusUpdate("等待切入学习通...")
                            delay(2_000L)
                        }
                    }
                }
            } catch (_: CancellationException) {
                // 正常停止
            } catch (e: Exception) {
                Log.e(TAG, "Automation loop unexpected error", e)
                justFinishedVideo = false
                onStatusUpdate("运行异常，已暂停")
                onRunningChanged(false)
            }
        }
    }

    fun stop(statusText: String = "待机") {
        justFinishedVideo = false
        loopJob?.cancel()
        loopJob = null
        onRunningChanged(false)
        onStatusUpdate(statusText)
    }

    // ==================== 页面状态识别 ====================

    private fun detectPageState(snapshot: ScreenSnapshot): PageState {
        if (snapshot.packageName != SelectorConfig.TARGET_PACKAGE) {
            return PageState.NOT_TARGET_APP
        }

        val hasTaskPoint = findTaskPointNodes(snapshot).isNotEmpty()
        val hasNextSection = findNextSectionNode(snapshot) != null
        val hasQuiz = hasAnyKeyword(snapshot, SelectorConfig.QUIZ_KEYWORDS)
        val hasPlayerId = findFirstByViewIds(snapshot, SelectorConfig.PLAYER_VIEW_IDS) != null
        val hasReplay = hasAnyKeyword(snapshot, SelectorConfig.REPLAY_KEYWORDS)
        val hasVideoTime = extractVideoProgress(snapshot) != null

        // 1. 横屏全屏播放页优先判定
        if (snapshot.isLandscape) {
            return PageState.PLAYING_VIDEO
        }
        if ((hasPlayerId || hasReplay || hasVideoTime) && !hasTaskPoint && !hasNextSection) {
            return PageState.PLAYING_VIDEO
        }

        // 2. 章节详情页（任务点 / 下一节 / 测验页）
        if (hasTaskPoint || hasNextSection || hasQuiz) {
            return PageState.IN_DETAIL
        }

        // 3. 章节目录页
        val hasCatalogList = findFirstByViewIds(snapshot, SelectorConfig.CATALOG_LIST_VIEW_IDS) != null ||
            snapshot.nodes.any { it.scrollable }
        val hasCatalogHint = hasAnyKeyword(snapshot, SelectorConfig.CATALOG_PAGE_HINT_KEYWORDS)
        if (hasCatalogList && (hasCatalogHint || findCatalogBadgeNodes(snapshot).isNotEmpty())) {
            return PageState.IN_CATALOG
        }
        if (hasCatalogHint) {
            return PageState.IN_CATALOG
        }

        return PageState.UNKNOWN
    }

    // ==================== IN_DETAIL（章节详情页） ====================

    private suspend fun handleDetailPage(snapshot: ScreenSnapshot) {
        if (pendingDetailReenterWait) {
            pendingDetailReenterWait = false
            justFinishedVideo = false
            onStatusUpdate("重试失败已退回，等待5秒重进...")
            delay(SelectorConfig.VIDEO_REENTER_WAIT_MS)
            return
        }

        val currentChapterTitle = extractChapterTitle(snapshot)

        // 优先级 1：刚从 PLAYING_VIDEO 正常播完退回详情页，跳过可能未刷新的旧橙色圆点缓存
        if (justFinishedVideo) {
            justFinishedVideo = false
            if (currentChapterTitle.isNotEmpty()) {
                val updatedCount = chapterPlayCounts.getOrDefault(currentChapterTitle, 0) + 1
                chapterPlayCounts[currentChapterTitle] = updatedCount
                Log.i(TAG, "Chapter finished: \"$currentChapterTitle\" (playCount=$updatedCount)")
            }
            onStatusUpdate("播完等待上报，准备下一节")
            delay(REPORT_WAIT_AFTER_FINISH_MS)
            if (!isRunning) return
            clickNextChapterAndVerify(currentChapterTitle)
            return
        }

        // 优先级 2：单章节已达到本次运行最大完整播放次数上限，直接跳过防原地死循环
        if (currentChapterTitle.isNotEmpty() &&
            chapterPlayCounts.getOrDefault(currentChapterTitle, 0) >= MAX_PLAYS_PER_CHAPTER
        ) {
            onStatusUpdate("本节已播完，跳过重复检测")
            Log.i(TAG, "Skipping already played chapter: \"$currentChapterTitle\"")
            clickNextChapterAndVerify(currentChapterTitle)
            return
        }

        // 优先级 3：常规分发（任务点橙/绿颜色判断 + 测验页跳过）
        val debugMode = AppPrefs.isDebugMode(service)
        val taskNodes = findTaskPointNodes(snapshot)
        val hasQuiz = hasAnyKeyword(snapshot, SelectorConfig.QUIZ_KEYWORDS)

        // 情况 A：检测到「任务点」文本，取其左侧图标颜色分发
        if (taskNodes.isNotEmpty()) {
            detailNoTaskRetryCount = 0
            val colorResults = colorDetector.withScreenshot { bitmap ->
                taskNodes.map { node ->
                    val sampleRect = colorDetector.computeTaskPointIconRect(node.bounds)
                    node to colorDetector.sampleRegionColor(bitmap, sampleRect)
                }
            }

            if (colorResults == null) {
                onStatusUpdate("截屏取色失败，稍后重试")
                delay(2_000L)
                return
            }

            if (debugMode) {
                colorResults.forEach { (node, res) ->
                    Log.d(TAG, "Detail task point [${node.label}]: ${res.toLogString()}")
                }
            }

            val firstOrange = colorResults.firstOrNull {
                it.second.category == ColorDetector.TaskColor.ORANGE_UNFINISHED
            }
            if (firstOrange != null) {
                consecutiveVideoReplays = 0
                consecutiveBackToCatalogCount = 0
                onStatusUpdate(
                    if (debugMode) "详情页[橙色]: 点击播放" else "未完成视频，点击播放"
                )
                clickVideoPlayTarget(snapshot, firstOrange.first)
                gesture.randomActionDelay()
                return
            }

            val allGreen = colorResults.all {
                it.second.category == ColorDetector.TaskColor.GREEN_COMPLETED
            }
            if (allGreen) {
                onStatusUpdate(
                    if (debugMode) "详情页[绿色]: 点击下一节" else "任务点已完成，下一节"
                )
                clickNextChapterAndVerify(currentChapterTitle)
                return
            }

            // 颜色未识别时，若页面包含测验关键词则跳过；否则等待并提示抓包校准
            if (hasQuiz) {
                onStatusUpdate("跳过测验页")
                clickNextChapterAndVerify(currentChapterTitle)
                return
            }

            onStatusUpdate("未识别任务点颜色，请抓包校准")
            delay(3_000L)
            return
        }

        // 情况 B：无未完成视频任务且检测到测验/答题关键词，直接跳过
        if (hasQuiz) {
            detailNoTaskRetryCount = 0
            onStatusUpdate("跳过测验页")
            clickNextChapterAndVerify(currentChapterTitle)
            return
        }

        // 情况 C：存在下一节按钮但暂未看到「任务点」，等待一次确认 WebView 渲染完毕
        if (findNextSectionNode(snapshot) != null) {
            detailNoTaskRetryCount++
            if (detailNoTaskRetryCount < 2) {
                onStatusUpdate("等待章节内容加载...")
                delay(2_500L)
            } else {
                detailNoTaskRetryCount = 0
                onStatusUpdate("无视频任务，切下一节")
                clickNextChapterAndVerify(currentChapterTitle)
            }
            return
        }

        onStatusUpdate("详情页等待中...")
        delay(2_200L)
    }

    /**
     * 提取章节详情页的章节标题作为防重入标识：
     * - 优先匹配形如 `^\d+(\.\d+)+\s+.+` 的标准章节标题（如 `3.7 校园暴力行为的防范与自我修养`）
     * - 若未匹配到，则回退拼接页面前两个主要文本节点作为临时标识
     */
    private fun extractChapterTitle(snapshot: ScreenSnapshot): String {
        val orderedNodes = snapshot.nodes
            .filter { !it.bounds.isEmpty && it.label.isNotEmpty() }
            .sortedWith(compareBy<UiNode> { it.bounds.top }.thenBy { it.bounds.left })

        // 1. 优先匹配标准多级编号章节标题
        for (node in orderedNodes) {
            val textCandidate = node.text.trim()
            if (textCandidate.isNotEmpty() && CHAPTER_TITLE_REGEX.matches(textCandidate)) {
                return textCandidate
            }
            val descCandidate = node.contentDesc.trim()
            if (descCandidate.isNotEmpty() && CHAPTER_TITLE_REGEX.matches(descCandidate)) {
                return descCandidate
            }
        }

        // 2. 回退：拼接页面前两个主要文本节点（优先跳过通用导航/操作词，避免不同章节冲突）
        val primaryTexts = orderedNodes
            .map { it.label.trim() }
            .filter { text ->
                text.length >= 2 &&
                    text !in FALLBACK_TITLE_IGNORE_TEXTS &&
                    !SelectorConfig.NEXT_SECTION_KEYWORDS.any { it.equals(text, ignoreCase = true) }
            }
            .distinct()
            .take(2)

        if (primaryTexts.isNotEmpty()) {
            return primaryTexts.joinToString(" | ")
        }

        val rawFallback = orderedNodes
            .map { it.label.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(2)

        return if (rawFallback.isNotEmpty()) {
            rawFallback.joinToString(" | ")
        } else {
            UNKNOWN_CHAPTER_TITLE
        }
    }

    /**
     * 点击「下一节」并校验章节标题是否成功切换：
     * - 点击后等待 3 秒重新提取标题；若与 oldTitle 相同则重试点击一次「下一节」
     * - 若连续 2 次标题仍未变化，执行返回键退回 IN_CATALOG 目录页重新定位未完成章节
     */
    private suspend fun clickNextChapterAndVerify(oldTitle: String) {
        val maxAttempts = 2
        for (attempt in 1..maxAttempts) {
            if (!isRunning) return

            val currentSnapshot = captureScreenSnapshot()
            if (currentSnapshot == null || currentSnapshot.packageName != SelectorConfig.TARGET_PACKAGE) {
                return
            }
            if (detectPageState(currentSnapshot) != PageState.IN_DETAIL) {
                return
            }

            val clicked = clickNextSection(currentSnapshot)
            if (!clicked) {
                onStatusUpdate("未找到下一节按钮 ($attempt/$maxAttempts)")
            }

            delay(NEXT_CHAPTER_VERIFY_DELAY_MS)
            if (!isRunning) return

            val afterSnapshot = captureScreenSnapshot() ?: return
            if (afterSnapshot.packageName != SelectorConfig.TARGET_PACKAGE) {
                return
            }
            if (detectPageState(afterSnapshot) != PageState.IN_DETAIL) {
                consecutiveBackToCatalogCount = 0
                return
            }

            val newTitle = extractChapterTitle(afterSnapshot)
            Log.d(
                TAG,
                "Next chapter verify ($attempt/$maxAttempts): old=\"$oldTitle\" -> new=\"$newTitle\""
            )

            if (newTitle.isNotEmpty() && newTitle != oldTitle) {
                detailNoTaskRetryCount = 0
                consecutiveBackToCatalogCount = 0
                return
            }

            if (attempt < maxAttempts) {
                onStatusUpdate("章节未切换，重试下一节...")
            }
        }

        // 连续 2 次标题仍未变化：可能已到课程末尾或按钮无响应，退回目录页重新定位
        consecutiveBackToCatalogCount++
        if (consecutiveBackToCatalogCount >= 3) {
            onAlertVibrate()
            stop("无法切换下一节，疑似课程末尾")
            return
        }

        onStatusUpdate("标题未变化，返回目录页定位")
        Log.w(
            TAG,
            "Chapter title stayed \"$oldTitle\" after $maxAttempts clicks, backing out to catalog"
        )
        resetSectionLoadFailState()
        val backOk = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        if (!backOk) {
            val snapshot = captureScreenSnapshot()
            val backNode = snapshot?.let { findPlayerBackNode(it) }
            if (backNode != null && !backNode.bounds.isEmpty) {
                gesture.clickRect(backNode.bounds)
            }
        }
        gesture.randomActionDelay()
    }

    private suspend fun clickVideoPlayTarget(snapshot: ScreenSnapshot, taskNode: UiNode) {
        // 1. 优先匹配配置的播放按钮 viewId
        val byId = findFirstByViewIds(snapshot, SelectorConfig.VIDEO_PLAY_VIEW_IDS)
        if (byId != null && !byId.bounds.isEmpty) {
            gesture.clickRect(byId.bounds)
            return
        }

        // 2. 匹配「任务点」下方的播放文本/描述按钮
        val byDesc = snapshot.nodes
            .filter { node ->
                !node.bounds.isEmpty &&
                    node.bounds.top >= taskNode.bounds.top - 40 &&
                    SelectorConfig.VIDEO_PLAY_DESC_KEYWORDS.any { kw ->
                        node.text.contains(kw, ignoreCase = true) ||
                            node.contentDesc.contains(kw, ignoreCase = true)
                    }
            }
            .minByOrNull { abs(it.bounds.top - taskNode.bounds.bottom) }

        if (byDesc != null) {
            gesture.clickRect(byDesc.bounds)
            return
        }

        // 3. 相对「任务点」文本下方固定偏移点击视频封面中央
        val density = service.resources.displayMetrics.density
        val offsetY = SelectorConfig.VIDEO_COVER_OFFSET_BELOW_TASK_DP * density
        val targetX = snapshot.screenWidth * SelectorConfig.VIDEO_COVER_FALLBACK_X_RATIO
        val targetY = (taskNode.bounds.bottom + offsetY)
            .coerceIn(snapshot.screenHeight * 0.18f, snapshot.screenHeight * 0.78f)
        gesture.click(targetX, targetY)
    }

    private suspend fun clickNextSection(snapshot: ScreenSnapshot): Boolean {
        val nextNode = findNextSectionNode(snapshot) ?: return false
        val clicked = gesture.clickRect(nextNode.bounds)
        if (clicked) {
            resetSectionLoadFailState()
        }
        return clicked
    }

    // ==================== PLAYING_VIDEO（横屏全屏播放页） ====================

    private suspend fun handlePlayingVideo() {
        onStatusUpdate("播放页: 读取视频时长...")

        var progress: VideoProgress? = null
        var recoveredWaitSec: Int? = null
        var replayDetected = false

        for (attempt in 1..3) {
            when (val failOutcome = tryHandleVideoLoadFailDialog()) {
                LoadFailOutcome.AbortPlaybackLoop -> return
                LoadFailOutcome.ReplayDetected -> {
                    replayDetected = true
                    break
                }
                is LoadFailOutcome.RetriedAndRecovered -> {
                    if (failOutcome.newWaitSec != null) {
                        recoveredWaitSec = failOutcome.newWaitSec
                        break
                    }
                    continue
                }
                LoadFailOutcome.NoDialog -> Unit
            }

            val preSnapshot = captureScreenSnapshot()
            if (preSnapshot == null || preSnapshot.packageName != SelectorConfig.TARGET_PACKAGE) {
                return
            }
            if (hasAnyKeyword(preSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
                handlePopupQuizDetected()
                return
            }
            if (hasAnyKeyword(preSnapshot, SelectorConfig.REPLAY_KEYWORDS)) {
                replayDetected = true
                break
            }

            // 轻点屏幕中央唤出隐藏的进度控制栏
            gesture.clickRatio(
                SelectorConfig.PLAYER_CENTER_X_RATIO,
                SelectorConfig.PLAYER_CENTER_Y_RATIO
            )
            delay(750L)

            when (val failAfterTap = tryHandleVideoLoadFailDialog()) {
                LoadFailOutcome.AbortPlaybackLoop -> return
                LoadFailOutcome.ReplayDetected -> {
                    replayDetected = true
                    break
                }
                is LoadFailOutcome.RetriedAndRecovered -> {
                    if (failAfterTap.newWaitSec != null) {
                        recoveredWaitSec = failAfterTap.newWaitSec
                        break
                    }
                    continue
                }
                LoadFailOutcome.NoDialog -> Unit
            }

            val controlSnapshot = captureScreenSnapshot() ?: return
            if (hasAnyKeyword(controlSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
                handlePopupQuizDetected()
                return
            }
            if (hasAnyKeyword(controlSnapshot, SelectorConfig.REPLAY_KEYWORDS)) {
                replayDetected = true
                break
            }

            progress = extractVideoProgress(controlSnapshot)
            if (progress != null && progress.totalSec > 0) {
                onVideoProgressObserved(progress)
                break
            }

            if (attempt < 3) {
                delay(2_200L)
            }
        }

        if (replayDetected) {
            justFinishedVideo = true
            resetSectionLoadFailState()
            exitVideoPlayer("检测到重播，返回详情页")
            return
        }

        val bufferSec = AppPrefs.getVideoExtraBufferSec(service)
        val initialWaitSec: Int? = when {
            recoveredWaitSec != null -> recoveredWaitSec
            progress != null && progress.totalSec > 0 -> {
                if (progress.remainingSec <= 1) {
                    justFinishedVideo = true
                    resetSectionLoadFailState()
                    exitVideoPlayer("播放完毕，返回详情页")
                    return
                }
                progress.remainingSec + bufferSec
            }
            else -> null
        }

        if (initialWaitSec != null) {
            runCountdownAndFinishPlayback(initialWaitSec)
            return
        }

        // 未能解析出进度条时长（例如第一阶段尚未适配时间节点 ID），静默监控并每 5 秒巡检加载失败弹窗
        val loadFailScanSec = (SelectorConfig.LOAD_FAIL_SCAN_INTERVAL_MS / 1_000L).toInt().coerceAtLeast(3)
        val monitorTotalSec = (SelectorConfig.POPUP_SCAN_INTERVAL_MS / 1_000L).toInt().coerceAtLeast(10)
        var sinceLoadFailScan = 0

        for (secLeft in monitorTotalSec downTo 1) {
            if (!isRunning) return
            onStatusUpdate("播放中(待校准时长) ${secLeft}s")
            delay(1_000L)
            sinceLoadFailScan++

            if (sinceLoadFailScan >= loadFailScanSec) {
                sinceLoadFailScan = 0
                when (val outcome = tryHandleVideoLoadFailDialog()) {
                    LoadFailOutcome.AbortPlaybackLoop -> return
                    LoadFailOutcome.ReplayDetected -> {
                        justFinishedVideo = true
                        resetSectionLoadFailState()
                        exitVideoPlayer("检测到重播，返回详情页")
                        return
                    }
                    is LoadFailOutcome.RetriedAndRecovered -> {
                        if (outcome.newWaitSec != null) {
                            runCountdownAndFinishPlayback(outcome.newWaitSec)
                            return
                        }
                    }
                    LoadFailOutcome.NoDialog -> Unit
                }
            }
        }

        val checkSnapshot = captureScreenSnapshot() ?: return
        if (hasAnyKeyword(checkSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
            handlePopupQuizDetected()
        } else if (hasAnyKeyword(checkSnapshot, SelectorConfig.REPLAY_KEYWORDS)) {
            justFinishedVideo = true
            resetSectionLoadFailState()
            exitVideoPlayer("检测到重播，返回详情页")
        }
    }

    /**
     * 执行视频倒计时等待，结束后二次确认播放完毕并退出全屏。
     */
    private suspend fun runCountdownAndFinishPlayback(initialWaitSec: Int) {
        val finishedCountdown = runVideoCountdownWithPopupScan(initialWaitSec)
        if (!finishedCountdown) {
            return
        }

        // 倒计时结束后先检查是否正好弹出加载失败弹窗
        when (val endFail = tryHandleVideoLoadFailDialog()) {
            LoadFailOutcome.AbortPlaybackLoop -> return
            LoadFailOutcome.ReplayDetected -> {
                consecutiveVideoReplays = 0
                justFinishedVideo = true
                resetSectionLoadFailState()
                exitVideoPlayer("播放完毕，返回详情页")
                return
            }
            is LoadFailOutcome.RetriedAndRecovered -> {
                if (endFail.newWaitSec != null && endFail.newWaitSec > 5) {
                    runCountdownAndFinishPlayback(endFail.newWaitSec)
                    return
                }
            }
            LoadFailOutcome.NoDialog -> Unit
        }

        // 倒计时结束后轻点屏幕确认是否播放完毕
        onStatusUpdate("确认视频播放完毕...")
        gesture.clickRatio(
            SelectorConfig.PLAYER_CENTER_X_RATIO,
            SelectorConfig.PLAYER_CENTER_Y_RATIO
        )
        delay(750L)

        val endSnapshot = captureScreenSnapshot() ?: return
        if (hasAnyKeyword(endSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
            handlePopupQuizDetected()
            return
        }

        val endReplay = hasAnyKeyword(endSnapshot, SelectorConfig.REPLAY_KEYWORDS)
        val endProgress = extractVideoProgress(endSnapshot)
        if (endProgress != null && endProgress.totalSec > 0) {
            onVideoProgressObserved(endProgress)
        }
        if (!endReplay &&
            endProgress != null &&
            endProgress.remainingSec > 5 &&
            consecutiveVideoReplays < 2
        ) {
            // 缓冲或卡顿导致尚未播完，继续下一轮等待
            consecutiveVideoReplays++
            onStatusUpdate("仍有剩余 ${formatDuration(endProgress.remainingSec)}，继续等待")
            delay(1_500L)
            return
        }

        consecutiveVideoReplays = 0
        justFinishedVideo = true
        resetSectionLoadFailState()
        exitVideoPlayer("播放完毕，返回详情页")
    }

    /**
     * 播放倒计时循环：
     * - 每 5 秒静默扫描一次视频加载失败弹窗（跨多窗口检测 AlertDialog）
     * - 触发自动重试时立即暂停倒计时、点击重试、缓冲 4~5 秒并重新解析时间覆盖剩余倒计时
     * - 每 25 秒静默扫描一次是否出现视频内弹窗题目
     * 返回 true 表示正常走完倒计时（或提前检测到重播）；返回 false 表示因弹窗暂停、退回详情页或切出页面中断。
     */
    private suspend fun runVideoCountdownWithPopupScan(initialWaitSec: Int): Boolean {
        val loadFailScanEverySec = (SelectorConfig.LOAD_FAIL_SCAN_INTERVAL_MS / 1_000L)
            .toInt()
            .coerceAtLeast(3)
        val popupScanEverySec = (SelectorConfig.POPUP_SCAN_INTERVAL_MS / 1_000L)
            .toInt()
            .coerceAtLeast(loadFailScanEverySec)

        var remaining = initialWaitSec
        var sinceLoadFailScan = 0
        var sincePopupScan = 0
        var sinceRecoveryProgressCheck = 0

        while (remaining > 0 && isRunning) {
            onStatusUpdate("播放中 剩余${formatDuration(remaining)}")
            delay(1_000L)
            remaining--
            sinceLoadFailScan++
            sincePopupScan++
            if (consecutiveLoadFailRetries > 0 || reenterVerifyPending) {
                sinceRecoveryProgressCheck++
            } else {
                sinceRecoveryProgressCheck = 0
            }

            // 1. 每 5 秒静默扫描一次视频加载失败弹窗（支持独立窗口 AlertDialog）
            if (sinceLoadFailScan >= loadFailScanEverySec && isRunning) {
                sinceLoadFailScan = 0
                when (val outcome = tryHandleVideoLoadFailDialog()) {
                    LoadFailOutcome.AbortPlaybackLoop -> return false
                    LoadFailOutcome.ReplayDetected -> return true
                    is LoadFailOutcome.RetriedAndRecovered -> {
                        if (outcome.newWaitSec != null) {
                            remaining = outcome.newWaitSec
                        }
                        sinceLoadFailScan = 0
                        sincePopupScan = 0
                        sinceRecoveryProgressCheck = 0
                        if (remaining <= 0) {
                            return isRunning
                        }
                        continue
                    }
                    LoadFailOutcome.NoDialog -> Unit
                }
            }

            // 2. 重试或重进恢复后，若连续稳定播放一段时间无报错，抽检一次进度确认前进并清零重试计数
            if ((consecutiveLoadFailRetries > 0 || reenterVerifyPending) &&
                sinceRecoveryProgressCheck >= RECOVERY_PROGRESS_CHECK_SEC &&
                remaining > 5 &&
                isRunning
            ) {
                sinceRecoveryProgressCheck = 0
                val refreshedWait = verifyProgressAdvancedAfterRecovery()
                if (refreshedWait != null) {
                    remaining = refreshedWait
                }
            }

            // 3. 每 25 秒静默扫描一次视频内弹窗题目与页面状态
            if (sincePopupScan >= popupScanEverySec && remaining > 0 && isRunning) {
                sincePopupScan = 0
                val silentSnapshot = captureScreenSnapshot() ?: return false
                if (silentSnapshot.packageName != SelectorConfig.TARGET_PACKAGE) {
                    return false
                }
                if (hasAnyKeyword(silentSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
                    handlePopupQuizDetected()
                    return false
                }
                if (hasAnyKeyword(silentSnapshot, SelectorConfig.REPLAY_KEYWORDS)) {
                    return true
                }
                // 如果已经退出全屏回到竖屏详情页，提前结束倒计时
                if (!silentSnapshot.isLandscape &&
                    (findTaskPointNodes(silentSnapshot).isNotEmpty() || findNextSectionNode(silentSnapshot) != null)
                ) {
                    return false
                }
            }
        }
        return isRunning
    }

    // ==================== 视频加载失败多窗口检测与自动重试 ====================

    /**
     * 检测多窗口中是否同时出现「视频加载失败提示」与「重试按钮」，并按防死循环策略处理重试。
     */
    private suspend fun tryHandleVideoLoadFailDialog(): LoadFailOutcome {
        val match = findVideoLoadFailDialog() ?: return LoadFailOutcome.NoDialog

        // 兜底 1：此前已经因连续 5 次重试失败退回详情页重进，若重进后依然报错则立即暂停并震动提醒
        if (reenterVerifyPending) {
            recycleNodes(match.nodesToRecycle)
            onAlertVibrate()
            stop("重进视频仍加载失败，已暂停")
            return LoadFailOutcome.AbortPlaybackLoop
        }

        // 兜底 2：单节连续重试已达上限（5 次）仍报错 -> 先退出全屏回详情页等 5 秒重进，若已重进过则暂停震动
        if (consecutiveLoadFailRetries >= SelectorConfig.VIDEO_MAX_CONSECUTIVE_RETRIES) {
            recycleNodes(match.nodesToRecycle)
            return handleLoadFailExhausted()
        }

        // 触发自动重试：暂停当前倒计时，更新悬浮窗为「加载失败，正在重试 (x/5)」
        consecutiveLoadFailRetries++
        val retryIndex = consecutiveLoadFailRetries
        val maxRetries = SelectorConfig.VIDEO_MAX_CONSECUTIVE_RETRIES
        onStatusUpdate("加载失败，正在重试 ($retryIndex/$maxRetries)")
        Log.w(TAG, "Detected video load failure dialog (${match.matchedHint}), auto retry $retryIndex/$maxRetries")

        clickRetryDialogNode(match)

        // 延迟 4~5 秒等待切换线路并重新缓冲
        val bufferWaitMs = Random.nextLong(
            SelectorConfig.VIDEO_RETRY_BUFFER_MIN_MS,
            SelectorConfig.VIDEO_RETRY_BUFFER_MAX_MS + 1L
        )
        delay(bufferWaitMs)
        if (!isRunning) {
            return LoadFailOutcome.AbortPlaybackLoop
        }

        // 若缓冲结束后报错弹窗仍未消失，第 5 次重试后立即进入退回重进/暂停兜底
        if (hasVideoLoadFailDialogOpen()) {
            if (consecutiveLoadFailRetries >= SelectorConfig.VIDEO_MAX_CONSECUTIVE_RETRIES) {
                return handleLoadFailExhausted()
            }
            return LoadFailOutcome.RetriedAndRecovered(newWaitSec = null)
        }

        // 缓冲结束后轻点屏幕中央唤出控制栏，重新解析时间并检查左下角是否处于暂停态
        gesture.clickRatio(
            SelectorConfig.PLAYER_CENTER_X_RATIO,
            SelectorConfig.PLAYER_CENTER_Y_RATIO
        )
        delay(750L)

        var controlSnapshot = captureScreenSnapshot() ?: return LoadFailOutcome.RetriedAndRecovered(null)
        if (hasAnyKeyword(controlSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
            handlePopupQuizDetected()
            return LoadFailOutcome.AbortPlaybackLoop
        }
        if (hasAnyKeyword(controlSnapshot, SelectorConfig.REPLAY_KEYWORDS)) {
            return LoadFailOutcome.ReplayDetected
        }

        // 若检测到左下角仍处于暂停状态，顺便点一下播放/重试恢复播放
        val pausedButton = findPausedResumeButton(controlSnapshot)
        if (pausedButton != null) {
            onStatusUpdate("恢复播放中 ($retryIndex/$maxRetries)...")
            gesture.clickRect(pausedButton.bounds)
            delay(650L)
            controlSnapshot = captureScreenSnapshot() ?: controlSnapshot
        }

        val newProgress = extractVideoProgress(controlSnapshot)
        if (newProgress != null && newProgress.totalSec > 0) {
            onVideoProgressObserved(newProgress)
            val newWaitSec = newProgress.remainingSec + AppPrefs.getVideoExtraBufferSec(service)
            Log.i(
                TAG,
                "Retry recovered: current=${newProgress.currentSec}s, total=${newProgress.totalSec}s, newWait=${newWaitSec}s"
            )
            return LoadFailOutcome.RetriedAndRecovered(newWaitSec)
        }

        return LoadFailOutcome.RetriedAndRecovered(newWaitSec = null)
    }

    private suspend fun handleLoadFailExhausted(): LoadFailOutcome {
        justFinishedVideo = false
        if (!hasReenteredAfterLoadFail) {
            hasReenteredAfterLoadFail = true
            reenterVerifyPending = true
            pendingDetailReenterWait = true
            lastConfirmedPlaySec = null
            exitVideoPlayer("连续重试5次失败，退回详情页重进")
        } else {
            onAlertVibrate()
            stop("重进视频仍加载失败，已暂停")
        }
        return LoadFailOutcome.AbortPlaybackLoop
    }

    /**
     * 优先对「重试」节点执行 ACTION_CLICK；若不可点击或点击无效，则通过 HumanGesture 点击其 bounds 中心点。
     */
    private suspend fun clickRetryDialogNode(match: LoadFailDialogMatch) {
        val bounds = Rect(match.retryBounds)
        var actionClicked = false
        try {
            if (match.retryNode.isClickable) {
                actionClicked = try {
                    match.retryNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } catch (e: Exception) {
                    Log.w(TAG, "performAction(ACTION_CLICK) on retry button threw exception", e)
                    false
                }
            }
        } finally {
            recycleNodes(match.nodesToRecycle)
        }

        if (!actionClicked) {
            gesture.clickRect(bounds)
            return
        }

        // 短暂确认 ACTION_CLICK 是否真实生效，若弹窗仍滞留则兜底执行带随机偏移的坐标点击
        delay(350L)
        if (hasVideoLoadFailDialogOpen()) {
            Log.w(TAG, "ACTION_CLICK returned true but dialog still visible, falling back to HumanGesture")
            gesture.clickRect(bounds)
        }
    }

    private fun hasVideoLoadFailDialogOpen(): Boolean {
        val check = findVideoLoadFailDialog() ?: return false
        recycleNodes(check.nodesToRecycle)
        return true
    }

    /**
     * 遍历 service.windows 与 rootInActiveWindow，检测是否存在「视频加载失败」类弹窗（含独立窗口 AlertDialog）。
     * 调用方必须在使用完返回的 LoadFailDialogMatch 后调用 recycleNodes(match.nodesToRecycle)。
     */
    private fun findVideoLoadFailDialog(): LoadFailDialogMatch? {
        val selfPkg = service.packageName
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val seenWindowIds = mutableSetOf<Int>()

        val activeRoot = service.rootInActiveWindow
        if (activeRoot != null) {
            val pkg = activeRoot.packageName?.toString().orEmpty()
            if (pkg != selfPkg && pkg != "com.android.systemui") {
                seenWindowIds.add(activeRoot.windowId)
                roots.add(activeRoot)
            } else {
                safeRecycle(activeRoot)
            }
        }

        val allWindows = try {
            service.windows
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read service.windows for load-fail scan", e)
            emptyList()
        }

        for (window in allWindows) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            ) {
                continue
            }
            val root = window.root ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg == selfPkg || pkg == "com.android.systemui") {
                safeRecycle(root)
                continue
            }
            if (seenWindowIds.add(root.windowId)) {
                roots.add(root)
            } else {
                safeRecycle(root)
            }
        }

        if (roots.isEmpty()) return null

        val allOwnedNodes = mutableListOf<AccessibilityNodeInfo>()
        var globalHint: String? = null
        var globalBestRetry: Pair<Int, AccessibilityNodeInfo>? = null

        for (rootIndex in roots.indices) {
            val root = roots[rootIndex]
            val windowNodes = mutableListOf<AccessibilityNodeInfo>()
            collectLiveNodesRecursive(root, 0, windowNodes)
            allOwnedNodes.addAll(windowNodes)

            var windowHint: String? = null
            var windowBestRetry: Pair<Int, AccessibilityNodeInfo>? = null

            for (node in windowNodes) {
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                if (text.isEmpty() && desc.isEmpty()) continue

                val matchedFailKw = SelectorConfig.VIDEO_LOAD_FAIL_KEYWORDS.firstOrNull { kw ->
                    text.contains(kw, ignoreCase = true) || desc.contains(kw, ignoreCase = true)
                }
                if (matchedFailKw != null) {
                    if (windowHint == null) windowHint = matchedFailKw
                    if (globalHint == null) globalHint = matchedFailKw
                    // 同时包含失败提示正文的节点属于提示语而非重试按钮，避免误点正文
                    continue
                }

                val score = scoreRetryButtonNode(node, text, desc)
                if (score > 0) {
                    if (windowBestRetry == null || score > windowBestRetry.first) {
                        windowBestRetry = score to node
                    }
                    if (globalBestRetry == null || score > globalBestRetry.first) {
                        globalBestRetry = score to node
                    }
                }
            }

            // 优先匹配同一窗口（如独立 AlertDialog 窗口）内同时出现提示词与重试按钮
            if (windowHint != null && windowBestRetry != null) {
                val bounds = Rect()
                windowBestRetry.second.getBoundsInScreen(bounds)
                if (!bounds.isEmpty) {
                    // 清理未遍历的剩余 root（如果有的话）
                    for (j in (rootIndex + 1) until roots.size) {
                        safeRecycle(roots[j])
                    }
                    return LoadFailDialogMatch(
                        matchedHint = windowHint,
                        retryNode = windowBestRetry.second,
                        retryBounds = bounds,
                        nodesToRecycle = allOwnedNodes
                    )
                }
            }
        }

        // 兜底：若提示语与重试按钮跨窗口分布，仍匹配并点击
        if (globalHint != null && globalBestRetry != null) {
            val bounds = Rect()
            globalBestRetry.second.getBoundsInScreen(bounds)
            if (!bounds.isEmpty) {
                return LoadFailDialogMatch(
                    matchedHint = globalHint,
                    retryNode = globalBestRetry.second,
                    retryBounds = bounds,
                    nodesToRecycle = allOwnedNodes
                )
            }
        }

        recycleNodes(allOwnedNodes)
        return null
    }

    private fun scoreRetryButtonNode(
        node: AccessibilityNodeInfo,
        text: String,
        desc: String
    ): Int {
        val matchedKw = SelectorConfig.VIDEO_RETRY_BUTTON_KEYWORDS.firstOrNull { kw ->
            text.equals(kw, ignoreCase = true) ||
                desc.equals(kw, ignoreCase = true) ||
                (text.length <= kw.length + 4 && text.contains(kw, ignoreCase = true)) ||
                (desc.length <= kw.length + 4 && desc.contains(kw, ignoreCase = true))
        } ?: return 0

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.isEmpty) return 0

        var score = 10
        if (text.equals(matchedKw, ignoreCase = true) || desc.equals(matchedKw, ignoreCase = true)) {
            score += 40
        }
        if (node.isClickable) {
            score += 25
        }
        val cls = node.className?.toString().orEmpty()
        if (cls.contains("Button", ignoreCase = true)) {
            score += 15
        }
        return score
    }

    private fun collectLiveNodesRecursive(
        node: AccessibilityNodeInfo,
        depth: Int,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        out.add(node)
        if (depth >= MAX_TREE_DEPTH) return
        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            collectLiveNodesRecursive(child, depth + 1, out)
        }
    }

    /**
     * 检测播放页左下角是否处于暂停状态（需点击恢复播放/重试）。
     */
    private fun findPausedResumeButton(snapshot: ScreenSnapshot): UiNode? {
        val byId = findFirstByViewIds(snapshot, SelectorConfig.PLAYER_RESUME_PLAY_VIEW_IDS)
        if (byId != null && !byId.bounds.isEmpty) {
            val label = byId.label
            if (!label.contains("暂停")) {
                return byId
            }
        }

        val maxLeftX = (snapshot.screenWidth * 0.28f).roundToInt()
        val minBottomY = (snapshot.screenHeight * 0.62f).roundToInt()
        return snapshot.nodes.firstOrNull { node ->
            !node.bounds.isEmpty &&
                node.bounds.centerX() <= maxLeftX &&
                node.bounds.centerY() >= minBottomY &&
                !node.text.contains("暂停") &&
                !node.contentDesc.contains("暂停") &&
                SelectorConfig.PLAYER_RESUME_PLAY_KEYWORDS.any { kw ->
                    node.text.contains(kw, ignoreCase = true) ||
                        node.contentDesc.contains(kw, ignoreCase = true)
                }
        }
    }

    /**
     * 重试/重进恢复后抽检一次当前时间，确认视频进度正常前进则清零单节重试计数。
     */
    private suspend fun verifyProgressAdvancedAfterRecovery(): Int? {
        gesture.clickRatio(
            SelectorConfig.PLAYER_CENTER_X_RATIO,
            SelectorConfig.PLAYER_CENTER_Y_RATIO
        )
        delay(700L)
        val snapshot = captureScreenSnapshot() ?: return null
        if (hasAnyKeyword(snapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
            handlePopupQuizDetected()
            return null
        }
        val progress = extractVideoProgress(snapshot) ?: return null
        if (progress.totalSec <= 0) return null
        onVideoProgressObserved(progress)
        return progress.remainingSec + AppPrefs.getVideoExtraBufferSec(service)
    }

    private fun onVideoProgressObserved(progress: VideoProgress) {
        val prevMax = lastConfirmedPlaySec
        if (prevMax == null) {
            lastConfirmedPlaySec = progress.currentSec
            return
        }
        if (progress.currentSec > prevMax) {
            if (consecutiveLoadFailRetries > 0 || hasReenteredAfterLoadFail || reenterVerifyPending) {
                Log.i(
                    TAG,
                    "Video progress advanced (${prevMax}s -> ${progress.currentSec}s), clearing retry counters"
                )
            }
            consecutiveLoadFailRetries = 0
            hasReenteredAfterLoadFail = false
            reenterVerifyPending = false
            lastConfirmedPlaySec = progress.currentSec
        }
    }

    private fun resetSectionLoadFailState() {
        consecutiveLoadFailRetries = 0
        hasReenteredAfterLoadFail = false
        reenterVerifyPending = false
        pendingDetailReenterWait = false
        lastConfirmedPlaySec = null
    }

    private fun recycleNodes(nodes: List<AccessibilityNodeInfo>) {
        for (node in nodes) {
            safeRecycle(node)
        }
    }

    private fun handlePopupQuizDetected() {
        onAlertVibrate()
        stop("发现视频弹窗题！已暂停")
    }

    private suspend fun exitVideoPlayer(statusMsg: String) {
        onStatusUpdate(statusMsg)
        val snapshot = captureScreenSnapshot()
        val backNode = snapshot?.let { findPlayerBackNode(it) }
        if (backNode != null && !backNode.bounds.isEmpty) {
            gesture.clickRect(backNode.bounds)
        } else {
            val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            if (!ok) {
                gesture.clickRatio(
                    SelectorConfig.PLAYER_BACK_FALLBACK_X_RATIO,
                    SelectorConfig.PLAYER_BACK_FALLBACK_Y_RATIO
                )
            }
        }
        gesture.randomActionDelay()
    }

    // ==================== IN_CATALOG（章节目录页） ====================

    private suspend fun handleCatalogPage(snapshot: ScreenSnapshot) {
        onStatusUpdate("目录页: 扫描未完成章节...")

        val unfinishedTarget: Rect? = colorDetector.withScreenshot { bitmap ->
            // 策略 1：扫描数字角标或配置的任务角标 ID，验证是否为橙色圆点（跳过本次运行已播完的缓存章节）
            val badgeCandidates = findCatalogBadgeNodes(snapshot)
            for (badge in badgeCandidates) {
                if (isCatalogRowAlreadyPlayed(snapshot, badge.bounds)) continue
                val padded = Rect(
                    (badge.bounds.left - 4).coerceAtLeast(0),
                    (badge.bounds.top - 4).coerceAtLeast(0),
                    (badge.bounds.right + 4).coerceAtMost(snapshot.screenWidth),
                    (badge.bounds.bottom + 4).coerceAtMost(snapshot.screenHeight)
                )
                val sample = colorDetector.sampleRegionColor(bitmap, padded)
                if (sample.category == ColorDetector.TaskColor.ORANGE_UNFINISHED) {
                    return@withScreenshot badge.bounds
                }
            }

            // 策略 2：扫描可见章节行的左右侧角标区域，寻找橙色未完成圆点（跳过本次运行已播完的缓存章节）
            val rowCandidates = findCatalogRowNodes(snapshot)
            for (row in rowCandidates) {
                if (isCatalogRowAlreadyPlayed(snapshot, row.bounds)) continue
                val leftStrip = Rect(
                    (row.bounds.left + row.bounds.width() * SelectorConfig.CATALOG_ROW_BADGE_LEFT_RATIO_START).roundToInt(),
                    row.bounds.top,
                    (row.bounds.left + row.bounds.width() * SelectorConfig.CATALOG_ROW_BADGE_LEFT_RATIO_END).roundToInt(),
                    row.bounds.bottom
                )
                if (colorDetector.sampleRegionColor(bitmap, leftStrip).category ==
                    ColorDetector.TaskColor.ORANGE_UNFINISHED
                ) {
                    return@withScreenshot row.bounds
                }

                val rightStrip = Rect(
                    (row.bounds.left + row.bounds.width() * SelectorConfig.CATALOG_ROW_BADGE_RIGHT_RATIO_START).roundToInt(),
                    row.bounds.top,
                    (row.bounds.left + row.bounds.width() * SelectorConfig.CATALOG_ROW_BADGE_RIGHT_RATIO_END).roundToInt(),
                    row.bounds.bottom
                )
                if (colorDetector.sampleRegionColor(bitmap, rightStrip).category ==
                    ColorDetector.TaskColor.ORANGE_UNFINISHED
                ) {
                    return@withScreenshot row.bounds
                }
            }
            null
        }

        if (unfinishedTarget != null && !unfinishedTarget.isEmpty) {
            catalogSameScreenCount = 0
            resetSectionLoadFailState()
            onStatusUpdate("目录页: 进入未完成章节")
            gesture.clickRect(unfinishedTarget)
            gesture.randomActionDelay()
            return
        }

        // 当前屏全部为已完成，检测是否已滑到底部
        val currentSignature = snapshot.nodes
            .mapNotNull { it.label.takeIf { s -> s.isNotEmpty() } }
            .take(25)
            .joinToString("|")

        if (currentSignature.isNotEmpty() && currentSignature == lastCatalogSignature) {
            catalogSameScreenCount++
            if (catalogSameScreenCount >= 3) {
                onAlertVibrate()
                stop("目录已到底，未发现未完成项")
                return
            }
        } else {
            lastCatalogSignature = currentSignature
            catalogSameScreenCount = 0
        }

        onStatusUpdate("目录页: 上滑查找未完成")
        gesture.swipeRatio(
            startXRatio = SelectorConfig.CATALOG_SCROLL_X_RATIO,
            startYRatio = SelectorConfig.CATALOG_SCROLL_START_Y_RATIO,
            endXRatio = SelectorConfig.CATALOG_SCROLL_X_RATIO,
            endYRatio = SelectorConfig.CATALOG_SCROLL_END_Y_RATIO
        )
        gesture.randomActionDelay()
    }

    /**
     * 判断目录页中某一章节行是否已在本次运行中达到播放上限（防止退回目录页后再次点进缓存未刷新的旧章节）。
     */
    private fun isCatalogRowAlreadyPlayed(snapshot: ScreenSnapshot, targetBounds: Rect): Boolean {
        if (chapterPlayCounts.isEmpty()) return false
        val playedTitles = chapterPlayCounts
            .filterValues { it >= MAX_PLAYS_PER_CHAPTER }
            .keys
        if (playedTitles.isEmpty()) return false

        val rowTolerancePx = (targetBounds.height() / 2 + (24 * service.resources.displayMetrics.density).roundToInt())
            .coerceAtLeast(48)
        val centerY = targetBounds.centerY()

        return snapshot.nodes.any { node ->
            !node.bounds.isEmpty &&
                abs(node.bounds.centerY() - centerY) <= rowTolerancePx &&
                node.label.isNotEmpty() &&
                playedTitles.any { played ->
                    node.label.equals(played, ignoreCase = true) ||
                        node.label.contains(played, ignoreCase = true) ||
                        played.contains(node.label, ignoreCase = true) && node.label.length >= 4
                }
        }
    }

    // ==================== 节点查询与工具方法 ====================

    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private fun captureScreenSnapshot(): ScreenSnapshot? {
        val displayBounds = windowManager.maximumWindowMetrics.bounds
        val screenW = displayBounds.width().coerceAtLeast(100)
        val screenH = displayBounds.height().coerceAtLeast(100)
        val isLandscape = screenW > screenH
        val selfPkg = service.packageName

        val roots = mutableListOf<AccessibilityNodeInfo>()
        val seenWindowIds = mutableSetOf<Int>()

        val activeRoot = service.rootInActiveWindow
        if (activeRoot != null) {
            if (activeRoot.packageName?.toString() != selfPkg) {
                seenWindowIds.add(activeRoot.windowId)
                roots.add(activeRoot)
            } else {
                safeRecycle(activeRoot)
            }
        }

        val windows = try {
            service.windows
        } catch (_: Exception) {
            emptyList()
        }
        for (window in windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = window.root ?: continue
            if (root.packageName?.toString() == selfPkg) {
                safeRecycle(root)
                continue
            }
            if (seenWindowIds.add(root.windowId)) {
                roots.add(root)
            } else {
                safeRecycle(root)
            }
        }

        if (roots.isEmpty()) return null

        val primaryPkg = roots.firstOrNull { it.packageName?.toString() == SelectorConfig.TARGET_PACKAGE }
            ?.packageName?.toString()
            ?: roots.first().packageName?.toString()
            ?: ""

        val collected = mutableListOf<UiNode>()
        for (root in roots) {
            try {
                if (root.packageName?.toString() == primaryPkg) {
                    collectNodesRecursive(root, 0, collected)
                }
            } finally {
                safeRecycle(root)
            }
        }

        return ScreenSnapshot(
            packageName = primaryPkg,
            screenWidth = screenW,
            screenHeight = screenH,
            isLandscape = isLandscape,
            nodes = collected
        )
    }

    private fun collectNodesRecursive(
        node: AccessibilityNodeInfo,
        depth: Int,
        out: MutableList<UiNode>
    ) {
        if (depth > MAX_TREE_DEPTH) return

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val viewId = node.viewIdResourceName.orEmpty()
        val className = node.className?.toString().orEmpty()
        val clickable = node.isClickable
        val scrollable = node.isScrollable

        if (text.isNotEmpty() || desc.isNotEmpty() || viewId.isNotEmpty() || clickable || scrollable) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            out.add(
                UiNode(
                    className = className,
                    viewId = viewId,
                    text = text,
                    contentDesc = desc,
                    clickable = clickable,
                    scrollable = scrollable,
                    bounds = bounds
                )
            )
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectNodesRecursive(child, depth + 1, out)
            } finally {
                safeRecycle(child)
            }
        }
    }

    private fun findTaskPointNodes(snapshot: ScreenSnapshot): List<UiNode> {
        return snapshot.nodes.filter { node ->
            !node.bounds.isEmpty &&
                (node.text.contains(SelectorConfig.TASK_POINT_KEYWORD) ||
                    node.contentDesc.contains(SelectorConfig.TASK_POINT_KEYWORD))
        }.sortedBy { it.bounds.top }
    }

    private fun findNextSectionNode(snapshot: ScreenSnapshot): UiNode? {
        val byId = findFirstByViewIds(snapshot, SelectorConfig.NEXT_SECTION_VIEW_IDS)
        if (byId != null && !byId.bounds.isEmpty) return byId

        return snapshot.nodes.firstOrNull { node ->
            !node.bounds.isEmpty && SelectorConfig.NEXT_SECTION_KEYWORDS.any { kw ->
                node.text.equals(kw, ignoreCase = true) ||
                    node.contentDesc.equals(kw, ignoreCase = true) ||
                    node.text.contains(kw) ||
                    node.contentDesc.contains(kw)
            }
        }
    }

    private fun findPlayerBackNode(snapshot: ScreenSnapshot): UiNode? {
        val byId = findFirstByViewIds(snapshot, SelectorConfig.PLAYER_BACK_VIEW_IDS)
        if (byId != null && !byId.bounds.isEmpty) return byId

        val maxTopLeftX = (snapshot.screenWidth * 0.25f).roundToInt()
        val maxTopLeftY = (snapshot.screenHeight * 0.25f).roundToInt()
        return snapshot.nodes.firstOrNull { node ->
            !node.bounds.isEmpty &&
                node.bounds.left <= maxTopLeftX &&
                node.bounds.top <= maxTopLeftY &&
                SelectorConfig.PLAYER_BACK_DESC_KEYWORDS.any { kw ->
                    node.contentDesc.contains(kw, ignoreCase = true) ||
                        node.text.contains(kw, ignoreCase = true)
                }
        }
    }

    private fun findCatalogBadgeNodes(snapshot: ScreenSnapshot): List<UiNode> {
        val byId = if (SelectorConfig.CATALOG_TASK_BADGE_VIEW_IDS.isNotEmpty()) {
            snapshot.nodes.filter {
                !it.bounds.isEmpty && it.viewId in SelectorConfig.CATALOG_TASK_BADGE_VIEW_IDS
            }
        } else {
            emptyList()
        }
        if (byId.isNotEmpty()) return byId.sortedBy { it.bounds.top }

        val minY = (snapshot.screenHeight * 0.10f).roundToInt()
        val maxY = (snapshot.screenHeight * 0.92f).roundToInt()
        val maxBadgePx = (48 * service.resources.displayMetrics.density).roundToInt()
        return snapshot.nodes.filter { node ->
            !node.bounds.isEmpty &&
                node.bounds.top >= minY &&
                node.bounds.bottom <= maxY &&
                node.bounds.width() <= maxBadgePx &&
                node.bounds.height() <= maxBadgePx &&
                SelectorConfig.CATALOG_UNFINISHED_COUNT_REGEX.matches(node.text)
        }.sortedBy { it.bounds.top }
    }

    private fun findCatalogRowNodes(snapshot: ScreenSnapshot): List<UiNode> {
        val byId = if (SelectorConfig.CATALOG_ITEM_VIEW_IDS.isNotEmpty()) {
            snapshot.nodes.filter {
                !it.bounds.isEmpty && it.viewId in SelectorConfig.CATALOG_ITEM_VIEW_IDS
            }
        } else {
            emptyList()
        }
        if (byId.isNotEmpty()) return byId.sortedBy { it.bounds.top }

        val density = service.resources.displayMetrics.density
        val minHeight = (36 * density).roundToInt()
        val maxHeight = (120 * density).roundToInt()
        val minWidth = (snapshot.screenWidth * 0.55f).roundToInt()
        val minY = (snapshot.screenHeight * 0.12f).roundToInt()
        val maxY = (snapshot.screenHeight * 0.90f).roundToInt()

        return snapshot.nodes.filter { node ->
            node.clickable &&
                !node.bounds.isEmpty &&
                node.bounds.width() >= minWidth &&
                node.bounds.height() in minHeight..maxHeight &&
                node.bounds.top >= minY &&
                node.bounds.bottom <= maxY
        }.sortedBy { it.bounds.top }
    }

    private fun findFirstByViewIds(snapshot: ScreenSnapshot, ids: List<String>): UiNode? {
        if (ids.isEmpty()) return null
        return snapshot.nodes.firstOrNull { it.viewId in ids }
    }

    private fun hasAnyKeyword(snapshot: ScreenSnapshot, keywords: List<String>): Boolean {
        return snapshot.nodes.any { node ->
            keywords.any { kw ->
                node.text.contains(kw, ignoreCase = true) ||
                    node.contentDesc.contains(kw, ignoreCase = true)
            }
        }
    }

    /**
     * 解析屏幕中的播放时间（支持单个 "03:12 / 15:40" 节点或左右两个独立时间节点）。
     */
    private fun extractVideoProgress(snapshot: ScreenSnapshot): VideoProgress? {
        val parsedTimes = mutableListOf<Int>()

        for (node in snapshot.nodes) {
            val candidate = node.label
            if (candidate.isEmpty() || !candidate.contains(':')) continue

            val matches = SelectorConfig.VIDEO_TIME_REGEX.findAll(candidate)
                .mapNotNull { parseDurationToSeconds(it.groupValues[1]) }
                .toList()

            // 如果单个节点里直接包含「当前时间 / 总时长」，直接采用
            if (matches.size == 2 && matches[1] > 0 && matches[0] <= matches[1]) {
                return VideoProgress(currentSec = matches[0], totalSec = matches[1])
            }
            parsedTimes.addAll(matches)
        }

        val valid = parsedTimes.filter { it in 0..43_200 }
        if (valid.size < 2) return null

        val totalSec = valid.maxOrNull() ?: return null
        val currentSec = valid.minOrNull() ?: return null
        if (totalSec <= 0 || currentSec > totalSec) return null
        return VideoProgress(currentSec = currentSec, totalSec = totalSec)
    }

    private fun parseDurationToSeconds(raw: String): Int? {
        val parts = raw.split(':')
        return when (parts.size) {
            2 -> {
                val m = parts[0].toIntOrNull() ?: return null
                val s = parts[1].toIntOrNull() ?: return null
                if (s !in 0..59 || m < 0) null else m * 60 + s
            }
            3 -> {
                val h = parts[0].toIntOrNull() ?: return null
                val m = parts[1].toIntOrNull() ?: return null
                val s = parts[2].toIntOrNull() ?: return null
                if (h < 0 || m !in 0..59 || s !in 0..59) null else h * 3600 + m * 60 + s
            }
            else -> null
        }
    }

    private fun formatDuration(totalSeconds: Int): String {
        val clamped = totalSeconds.coerceAtLeast(0)
        val hours = clamped / 3600
        val minutes = (clamped % 3600) / 60
        val seconds = clamped % 60
        return if (hours > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    private fun safeRecycle(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                @Suppress("DEPRECATION")
                node.recycle()
            } catch (_: Exception) {
            }
        }
    }
}
