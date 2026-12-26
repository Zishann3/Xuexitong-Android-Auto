package com.xxt.helper.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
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
 * - 前台包名白名单保护（切离学习通自动挂起与暂停倒计时，切回自动恢复）
 * - IN_DETAIL     （章节详情页：播完记忆/防重入优先分发、测验跳过、任务点红绿取色）
 * - PLAYING_VIDEO （横屏播放页：每 5 秒静默扫失败弹窗与弹题 + 45~75 秒随机进度校准 + 停滞自救 + 结尾二次确认）
 * - IN_CATALOG    （章节目录页：定位橙色未完成圆点进入 / 满屏已完则向上滚动翻页）
 */
class AutomationEngine(
    private val service: AccessibilityService,
    private val scope: CoroutineScope,
    private val gesture: HumanGesture,
    private val colorDetector: ColorDetector,
    private val isTargetForeground: () -> Boolean,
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

    private data class UnfinishedTaskDialogMatch(
        val matchedHint: String,
        val allowNode: AccessibilityNodeInfo,
        val allowBounds: Rect,
        val nodesToRecycle: List<AccessibilityNodeInfo>
    )

    private sealed class LoadFailOutcome {
        object NoDialog : LoadFailOutcome()
        data class RetriedAndRecovered(val newWaitSec: Int?) : LoadFailOutcome()
        object ReplayDetected : LoadFailOutcome()
        object AbortPlaybackLoop : LoadFailOutcome()
    }

    private sealed class StallCheckOutcome {
        data class ContinueWithWait(val newWaitSec: Int) : StallCheckOutcome()
        object FinishedThresholdReached : StallCheckOutcome()
        object ReplayDetected : StallCheckOutcome()
        object AbortPlaybackLoop : StallCheckOutcome()
    }

    companion object {
        private const val TAG = "AutomationEngine"
        private const val MAX_TREE_DEPTH = 55
        private const val MAX_PLAYS_PER_CHAPTER = 1
        private const val REPORT_WAIT_AFTER_FINISH_MS = 3_000L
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

    // 点播无响应熔断状态（防嵌套 iframe 测验/文档页反复空点卡死）
    private var playLaunchFailCount = 0
    private var lastDetailChapterTitle = ""

    // 单节视频加载失败重试防死循环状态
    private var consecutiveLoadFailRetries = 0
    private var hasReenteredAfterLoadFail = false
    private var reenterVerifyPending = false
    private var pendingDetailReenterWait = false
    private var lastConfirmedPlaySec: Int? = null

    // 播放进度校验、防双击冷却与停滞自救状态
    private var lastWakeTapTime: Long = 0L
    private var lastVerifiedSec: Int = -1
    private var stallCount: Int = 0
    private var stallReentryCount: Int = 0
    private var pendingStallReenterWait: Boolean = false

    val isRunning: Boolean
        get() = loopJob?.isActive == true

    fun isXuexitongInForeground(): Boolean = isTargetForeground()

    fun toggle() {
        if (isRunning) {
            stop("待机")
        } else {
            start()
        }
    }

    fun start() {
        if (isRunning) return
        resetAllRuntimeState()

        onRunningChanged(true)
        onStatusUpdate("已启动，识别页面中...")

        loopJob = scope.launch(Dispatchers.Default) {
            try {
                while (isActive) {
                    if (!ensureXuexitongForeground()) {
                        break
                    }

                    // 全局最高优先级：拦截「还有任务点未完成」确认弹窗，防止半透明黑幕遮罩干扰页面识别与 ColorDetector 取色
                    if (handleUnfinishedTaskDialog()) {
                        continue
                    }

                    val snapshot = captureScreenSnapshot()
                    if (snapshot == null || snapshot.packageName != SelectorConfig.TARGET_PACKAGE) {
                        onStatusUpdate("已离开学习通，等待返回...")
                        delay(SelectorConfig.FOREGROUND_POLL_INTERVAL_MS)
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
                            onStatusUpdate("已离开学习通，等待返回...")
                            delay(SelectorConfig.FOREGROUND_POLL_INTERVAL_MS)
                        }
                    }
                }
            } catch (_: CancellationException) {
                // 正常停止
            } catch (e: Exception) {
                Log.e(TAG, "Automation loop unexpected error", e)
                resetPlaybackTransientState()
                onStatusUpdate("运行异常，已暂停")
                onRunningChanged(false)
            }
        }
    }

    fun stop(statusText: String = "待机") {
        resetPlaybackTransientState()
        stallReentryCount = 0
        pendingStallReenterWait = false
        playLaunchFailCount = 0
        lastDetailChapterTitle = ""
        resetSectionLoadFailState()
        loopJob?.cancel()
        loopJob = null
        onRunningChanged(false)
        onStatusUpdate(statusText)
    }

    private fun resetAllRuntimeState() {
        detailNoTaskRetryCount = 0
        lastCatalogSignature = ""
        catalogSameScreenCount = 0
        consecutiveVideoReplays = 0
        justFinishedVideo = false
        chapterPlayCounts.clear()
        consecutiveBackToCatalogCount = 0
        playLaunchFailCount = 0
        lastDetailChapterTitle = ""
        resetPlaybackTransientState()
        resetChapterStallState()
        resetSectionLoadFailState()
    }

    private fun resetPlaybackTransientState() {
        justFinishedVideo = false
        lastWakeTapTime = 0L
        lastVerifiedSec = -1
        stallCount = 0
    }

    private fun resetChapterStallState() {
        lastVerifiedSec = -1
        stallCount = 0
        stallReentryCount = 0
        pendingStallReenterWait = false
    }

    /**
     * 前台包名白名单守卫：
     * 若当前最顶层应用窗口不是学习通（com.chaoxing.mobile），暂停一切操作并每 2 秒静默轮询等待切回。
     */
    private suspend fun ensureXuexitongForeground(): Boolean {
        if (!isRunning) return false
        if (isXuexitongInForeground()) return true

        onStatusUpdate("已离开学习通，等待返回...")
        while (isRunning && !isXuexitongInForeground()) {
            delay(SelectorConfig.FOREGROUND_POLL_INTERVAL_MS)
        }
        return isRunning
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
        if (!ensureXuexitongForeground()) return

        // 进入详情页逻辑与任何 ColorDetector 取色前再次拦截未完成提示弹窗，避免黑幕压暗误判
        if (handleUnfinishedTaskDialog()) {
            return
        }

        if (pendingDetailReenterWait) {
            pendingDetailReenterWait = false
            justFinishedVideo = false
            onStatusUpdate("重试失败已退回，等待5秒重进...")
            delayWithForegroundPause(SelectorConfig.VIDEO_REENTER_WAIT_MS)
            return
        }

        if (pendingStallReenterWait) {
            pendingStallReenterWait = false
            justFinishedVideo = false
            onStatusUpdate("停滞已退回，等待5秒重进视频...")
            delayWithForegroundPause(SelectorConfig.VIDEO_REENTER_WAIT_MS)
            return
        }

        val currentChapterTitle = extractChapterTitle(snapshot)
        if (currentChapterTitle.isNotEmpty() && currentChapterTitle != lastDetailChapterTitle) {
            lastDetailChapterTitle = currentChapterTitle
            playLaunchFailCount = 0
        }

        // 优先级 1：刚从 PLAYING_VIDEO 正常播完退回详情页，跳过可能未刷新的旧橙色圆点缓存
        if (justFinishedVideo) {
            justFinishedVideo = false
            playLaunchFailCount = 0
            if (currentChapterTitle.isNotEmpty()) {
                val updatedCount = chapterPlayCounts.getOrDefault(currentChapterTitle, 0) + 1
                chapterPlayCounts[currentChapterTitle] = updatedCount
                Log.i(TAG, "Chapter finished: \"$currentChapterTitle\" (playCount=$updatedCount)")
            }
            onStatusUpdate("播完等待上报，准备下一节")
            delay(REPORT_WAIT_AFTER_FINISH_MS)
            if (!isRunning) return
            scrollToFindAndClickNextChapter(currentChapterTitle)
            return
        }

        // 优先级 2：单章节已达到本次运行最大完整播放次数上限（或已被熔断标记跳过），直接跳过防原地死循环
        if (currentChapterTitle.isNotEmpty() &&
            chapterPlayCounts.getOrDefault(currentChapterTitle, 0) >= MAX_PLAYS_PER_CHAPTER
        ) {
            playLaunchFailCount = 0
            onStatusUpdate("本节已播完，跳过重复检测")
            Log.i(TAG, "Skipping already played/skipped chapter: \"$currentChapterTitle\"")
            scrollToFindAndClickNextChapter(currentChapterTitle)
            return
        }

        // 优先级 3：测验/非视频特征提前拦截（在检测任务点颜色与点击播放之前！）
        val hasQuizKeyword = hasAnyKeywordInPageAndTitle(
            snapshot = snapshot,
            chapterTitle = currentChapterTitle,
            keywords = SelectorConfig.QUIZ_KEYWORDS
        )
        val hasVideoClue = hasAnyKeywordInPageAndTitle(
            snapshot = snapshot,
            chapterTitle = currentChapterTitle,
            keywords = SelectorConfig.VIDEO_CLUE_KEYWORDS
        )
        if (hasQuizKeyword && !hasVideoClue) {
            detailNoTaskRetryCount = 0
            playLaunchFailCount = 0
            markChapterAsHandled(currentChapterTitle)
            onStatusUpdate("识别到测验页，下滑跳过")
            Log.i(TAG, "Quiz/non-video page matched (title=\"$currentChapterTitle\"), scrolling to next chapter")
            scrollToFindAndClickNextChapter(currentChapterTitle)
            return
        }

        // 优先级 4：常规分发（任务点橙/绿颜色判断 + 点播无响应熔断）
        val debugMode = AppPrefs.isDebugMode(service)
        val taskNodes = findTaskPointNodes(snapshot)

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
                launchVideoWithFuse(
                    snapshot = snapshot,
                    taskNode = firstOrange.first,
                    chapterTitle = currentChapterTitle,
                    debugMode = debugMode
                )
                return
            }

            val allGreen = colorResults.all {
                it.second.category == ColorDetector.TaskColor.GREEN_COMPLETED
            }
            if (allGreen) {
                playLaunchFailCount = 0
                onStatusUpdate(
                    if (debugMode) "详情页[绿色]: 点击下一节" else "任务点已完成，下一节"
                )
                scrollToFindAndClickNextChapter(currentChapterTitle)
                return
            }

            // 颜色未识别时，若页面包含测验关键词则跳过；否则等待并提示抓包校准
            if (hasQuizKeyword) {
                playLaunchFailCount = 0
                markChapterAsHandled(currentChapterTitle)
                onStatusUpdate("识别到测验页，下滑跳过")
                scrollToFindAndClickNextChapter(currentChapterTitle)
                return
            }

            onStatusUpdate("未识别任务点颜色，请抓包校准")
            delay(3_000L)
            return
        }

        // 情况 B：存在下一节按钮但暂未看到「任务点」，等待一次确认 WebView 渲染完毕
        if (findNextSectionNode(snapshot) != null) {
            detailNoTaskRetryCount++
            if (detailNoTaskRetryCount < 2) {
                onStatusUpdate("等待章节内容加载...")
                delay(2_500L)
            } else {
                detailNoTaskRetryCount = 0
                playLaunchFailCount = 0
                onStatusUpdate("无视频任务，切下一节")
                scrollToFindAndClickNextChapter(currentChapterTitle)
            }
            return
        }

        onStatusUpdate("详情页等待中...")
        delay(2_200L)
    }

    /**
     * 点播无响应熔断逻辑（防止嵌套 iframe 隐藏文字的测验/PPT/阅读页反复空点卡死）：
     * - 点击播放后等待 3500ms 校验是否进入 PLAYING_VIDEO
     * - 第 1 次未拉起全屏：等待 1500ms，改为基于「任务点」bounds.bottom 向下偏移 250~350dp 再试一次
     * - 连续 2 次仍未进入 PLAYING_VIDEO：判定为非视频任务，标记当前章节已跳过并下滑寻找「下一节」
     */
    private suspend fun launchVideoWithFuse(
        snapshot: ScreenSnapshot,
        taskNode: UiNode,
        chapterTitle: String,
        debugMode: Boolean
    ) {
        var currentSnap = snapshot
        var currentTaskNode = taskNode

        while (isRunning && playLaunchFailCount < SelectorConfig.VIDEO_MAX_PLAY_LAUNCH_FAILS) {
            if (!ensureXuexitongForeground()) return

            if (playLaunchFailCount == 0) {
                onStatusUpdate(
                    if (debugMode) "详情页[橙色]: 点击播放" else "未完成视频，点击播放"
                )
                clickVideoPlayTarget(currentSnap, currentTaskNode)
            } else {
                onStatusUpdate("点播无响应，下移重试播放...")
                clickVideoPlayBelowTaskWithLargeOffset(currentSnap, currentTaskNode)
            }

            // 等待 3500ms 校验是否成功拉起横屏全屏播放页
            delayWithForegroundPause(SelectorConfig.VIDEO_LAUNCH_VERIFY_WAIT_MS)
            if (!isRunning || !ensureXuexitongForeground()) return

            // 若期间弹出加载失败弹窗，视为已进入播放流程交由 PLAYING_VIDEO 处理
            if (hasVideoLoadFailDialogOpen()) {
                playLaunchFailCount = 0
                return
            }

            val verifySnap = captureScreenSnapshot() ?: return
            if (verifySnap.packageName != SelectorConfig.TARGET_PACKAGE) return

            val verifyState = detectPageState(verifySnap)
            if (verifyState == PageState.PLAYING_VIDEO) {
                playLaunchFailCount = 0
                return
            }
            if (verifyState != PageState.IN_DETAIL) {
                playLaunchFailCount = 0
                return
            }

            // 如果页面已经跳到其他章节，清零并交回主循环
            val verifyTitle = extractChapterTitle(verifySnap)
            if (chapterTitle.isNotEmpty() && verifyTitle.isNotEmpty() && verifyTitle != chapterTitle) {
                playLaunchFailCount = 0
                lastDetailChapterTitle = verifyTitle
                return
            }

            playLaunchFailCount++
            Log.w(
                TAG,
                "Play launch did not enter PLAYING_VIDEO (failCount=$playLaunchFailCount/${SelectorConfig.VIDEO_MAX_PLAY_LAUNCH_FAILS}, title=\"$chapterTitle\")"
            )

            if (playLaunchFailCount < SelectorConfig.VIDEO_MAX_PLAY_LAUNCH_FAILS) {
                delayWithForegroundPause(SelectorConfig.VIDEO_LAUNCH_RETRY_WAIT_MS)
                if (!isRunning || !ensureXuexitongForeground()) return
                val freshSnap = captureScreenSnapshot() ?: return
                if (freshSnap.packageName != SelectorConfig.TARGET_PACKAGE) return
                if (detectPageState(freshSnap) == PageState.PLAYING_VIDEO) {
                    playLaunchFailCount = 0
                    return
                }
                currentSnap = freshSnap
                currentTaskNode = findTaskPointNodes(freshSnap).firstOrNull() ?: currentTaskNode
            }
        }

        // 连续 2 次点播仍未进入全屏播放页：触发熔断，判定为非视频任务并下滑跳过
        if (playLaunchFailCount >= SelectorConfig.VIDEO_MAX_PLAY_LAUNCH_FAILS) {
            Log.w(TAG, "Play launch fuse tripped for chapter=\"$chapterTitle\", skipping as non-video task")
            playLaunchFailCount = 0
            markChapterAsHandled(chapterTitle)
            onStatusUpdate("非视频任务，自动下滑跳过")
            scrollToFindAndClickNextChapter(chapterTitle)
        }
    }

    /**
     * 基于「任务点」节点 bounds.bottom 向下偏移 250~350dp 点击视频封面，
     * 避开顶部出现「讨论」卡片导致视频整体下移的情况。
     */
    private suspend fun clickVideoPlayBelowTaskWithLargeOffset(
        snapshot: ScreenSnapshot,
        taskNode: UiNode
    ) {
        val density = service.resources.displayMetrics.density
        val minOffsetDp = SelectorConfig.VIDEO_LAUNCH_RETRY_OFFSET_MIN_DP.roundToInt()
        val maxOffsetDp = SelectorConfig.VIDEO_LAUNCH_RETRY_OFFSET_MAX_DP.roundToInt()
        val offsetDp = Random.nextInt(minOffsetDp, maxOffsetDp + 1)
        val offsetPx = offsetDp * density

        val targetX = snapshot.screenWidth * SelectorConfig.VIDEO_COVER_FALLBACK_X_RATIO
        val targetY = (taskNode.bounds.bottom + offsetPx)
            .coerceIn(snapshot.screenHeight * 0.25f, snapshot.screenHeight * 0.85f)
        Log.d(
            TAG,
            "Retry play click below taskNode(bottom=${taskNode.bounds.bottom}) + ${offsetDp}dp -> ($targetX, $targetY)"
        )
        gesture.click(targetX, targetY)
    }

    private fun markChapterAsHandled(chapterTitle: String) {
        if (chapterTitle.isNotEmpty()) {
            val current = chapterPlayCounts.getOrDefault(chapterTitle, 0)
            if (current < MAX_PLAYS_PER_CHAPTER) {
                chapterPlayCounts[chapterTitle] = MAX_PLAYS_PER_CHAPTER
            }
        }
    }

    /**
     * 下滑详情页查找屏幕内可见的「下一节」按钮，随后点击并执行弹窗放行 + 章节标题切换校验。
     */
    private suspend fun scrollToFindAndClickNextChapter(oldTitle: String) {
        for (swipeIndex in 1..SelectorConfig.DETAIL_SCROLL_NEXT_MAX_SWIPES) {
            if (!isRunning || !ensureXuexitongForeground()) return

            if (handleUnfinishedTaskDialog()) {
                val postDialogWaitMs = Random.nextLong(
                    SelectorConfig.NEXT_CHAPTER_VERIFY_MIN_MS,
                    SelectorConfig.NEXT_CHAPTER_VERIFY_MAX_MS + 1L
                )
                delay(postDialogWaitMs)
                val afterDialogSnap = captureScreenSnapshot()
                if (afterDialogSnap != null && afterDialogSnap.packageName == SelectorConfig.TARGET_PACKAGE) {
                    if (detectPageState(afterDialogSnap) != PageState.IN_DETAIL) {
                        consecutiveBackToCatalogCount = 0
                        return
                    }
                    val newTitle = extractChapterTitle(afterDialogSnap)
                    if (newTitle.isNotEmpty() && newTitle != oldTitle) {
                        detailNoTaskRetryCount = 0
                        consecutiveBackToCatalogCount = 0
                        playLaunchFailCount = 0
                        lastDetailChapterTitle = newTitle
                        resetChapterStallState()
                        return
                    }
                }
            }

            val snap = captureScreenSnapshot() ?: return
            if (snap.packageName != SelectorConfig.TARGET_PACKAGE) return
            if (detectPageState(snap) != PageState.IN_DETAIL) return

            if (findVisibleNextSectionNode(snap) != null) {
                break
            }

            onStatusUpdate("下滑查找下一节 ($swipeIndex/${SelectorConfig.DETAIL_SCROLL_NEXT_MAX_SWIPES})")
            gesture.swipeRatio(
                startXRatio = SelectorConfig.CATALOG_SCROLL_X_RATIO,
                startYRatio = SelectorConfig.CATALOG_SCROLL_START_Y_RATIO,
                endXRatio = SelectorConfig.CATALOG_SCROLL_X_RATIO,
                endYRatio = SelectorConfig.CATALOG_SCROLL_END_Y_RATIO
            )
            delay(900L)
        }

        clickNextChapterAndVerify(oldTitle)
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
     * - 点击「下一节」后先等待 1200ms 主动拦截「未完成任务点」确认弹窗（点「下一章节」）
     * - 再等待 2000~3000ms 重新提取标题与 oldTitle 对比；若未变化则重试点击一次「下一节」
     * - 若连续 2 次标题仍未变化，执行返回键退回 IN_CATALOG 目录页重新定位未完成章节
     */
    private suspend fun clickNextChapterAndVerify(oldTitle: String) {
        val maxAttempts = 2
        for (attempt in 1..maxAttempts) {
            if (!isRunning || !ensureXuexitongForeground()) return

            // 若此时弹窗已存在，直接放行
            if (handleUnfinishedTaskDialog()) {
                val postDialogWaitMs = Random.nextLong(
                    SelectorConfig.NEXT_CHAPTER_VERIFY_MIN_MS,
                    SelectorConfig.NEXT_CHAPTER_VERIFY_MAX_MS + 1L
                )
                delay(postDialogWaitMs)
                if (!isRunning) return
                val afterDialogSnap = captureScreenSnapshot()
                if (afterDialogSnap != null && afterDialogSnap.packageName == SelectorConfig.TARGET_PACKAGE) {
                    if (detectPageState(afterDialogSnap) != PageState.IN_DETAIL) {
                        consecutiveBackToCatalogCount = 0
                        return
                    }
                    val dialogNewTitle = extractChapterTitle(afterDialogSnap)
                    if (dialogNewTitle.isNotEmpty() && dialogNewTitle != oldTitle) {
                        detailNoTaskRetryCount = 0
                        consecutiveBackToCatalogCount = 0
                        playLaunchFailCount = 0
                        lastDetailChapterTitle = dialogNewTitle
                        resetChapterStallState()
                        return
                    }
                }
            }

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

            // 1. 点击「下一节」后先等待 1200ms，主动检测并放行「还有任务点未完成」确认框
            delay(SelectorConfig.NEXT_CLICK_DIALOG_CHECK_DELAY_MS)
            if (!isRunning || !ensureXuexitongForeground()) return
            handleUnfinishedTaskDialog()

            // 2. 再等待 2000~3000ms 等待页面跳转渲染后重新提取标题校验
            val verifyWaitMs = Random.nextLong(
                SelectorConfig.NEXT_CHAPTER_VERIFY_MIN_MS,
                SelectorConfig.NEXT_CHAPTER_VERIFY_MAX_MS + 1L
            )
            delay(verifyWaitMs)
            if (!isRunning || !ensureXuexitongForeground()) return

            // 防止慢网速下弹窗晚到，校验前顺手再检查一次
            if (handleUnfinishedTaskDialog()) {
                delay(1_000L)
                if (!isRunning) return
            }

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
                playLaunchFailCount = 0
                lastDetailChapterTitle = newTitle
                resetChapterStallState()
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
        playLaunchFailCount = 0
        resetSectionLoadFailState()
        resetChapterStallState()
        if (!ensureXuexitongForeground()) return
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
        val nextNode = findVisibleNextSectionNode(snapshot)
            ?: findNextSectionNode(snapshot)?.takeIf {
                isVisibleOnScreen(it.bounds, snapshot.screenWidth, snapshot.screenHeight)
            }
            ?: return false
        val clicked = gesture.clickRect(nextNode.bounds)
        if (clicked) {
            resetSectionLoadFailState()
        }
        return clicked
    }

    // ==================== PLAYING_VIDEO（横屏全屏播放页） ====================

    /**
     * 安全读取视频播放进度（返回 Pair(currentSec, totalSec)）：
     * 1. 先静默扫描当前窗口节点，兼容解析 mm:ss 与 hh:mm:ss
     * 2. 仅在静默读不到时间时，且距上次唤出点击已超过 3000ms 冷却期，才轻点横屏中上方安全空白区 (0.50, 0.35)
     * 3. 等待 500ms 后重新解析一次，避免双击误暂停与误触控制栏/悬浮窗
     */
    private suspend fun readVideoProgressSafely(): Pair<Int, Int>? {
        if (!isXuexitongInForeground()) return null

        // 1. 先静默读取（不点击屏幕）
        val silentSnapshot = captureScreenSnapshot()
        if (silentSnapshot != null && silentSnapshot.packageName == SelectorConfig.TARGET_PACKAGE) {
            val silentProgress = extractVideoProgress(silentSnapshot)
            if (silentProgress != null && silentProgress.totalSec > 0) {
                return silentProgress.currentSec to silentProgress.totalSec
            }
        }

        // 2. 防双击暂停冷却检查：距上次唤出点击不足 3000ms 绝不重复点击屏幕
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeTapTime < SelectorConfig.PLAYER_WAKE_TAP_COOLDOWN_MS) {
            Log.d(TAG, "Skip wake tap: within ${SelectorConfig.PLAYER_WAKE_TAP_COOLDOWN_MS}ms cooldown")
            return null
        }

        if (!isXuexitongInForeground()) return null
        lastWakeTapTime = now
        val tapped = gesture.clickRatio(
            SelectorConfig.PLAYER_SAFE_WAKE_X_RATIO,
            SelectorConfig.PLAYER_SAFE_WAKE_Y_RATIO
        )
        if (!tapped) return null

        delay(500L)
        if (!isRunning || !isXuexitongInForeground()) return null

        val afterTapSnapshot = captureScreenSnapshot() ?: return null
        if (afterTapSnapshot.packageName != SelectorConfig.TARGET_PACKAGE) return null
        val afterProgress = extractVideoProgress(afterTapSnapshot)
        return if (afterProgress != null && afterProgress.totalSec > 0) {
            afterProgress.currentSec to afterProgress.totalSec
        } else {
            null
        }
    }

    private fun isProgressFinished(currentSec: Int, totalSec: Int): Boolean {
        if (totalSec <= 0) return false
        val remaining = (totalSec - currentSec).coerceAtLeast(0)
        return currentSec >= (totalSec * SelectorConfig.VIDEO_FINISH_PROGRESS_RATIO).toInt() ||
            remaining < SelectorConfig.VIDEO_FINISH_REMAINING_THRESHOLD_SEC
    }

    private fun randomVerifyIntervalSec(): Int {
        return (SelectorConfig.VIDEO_VERIFY_INTERVAL_MIN_SEC..SelectorConfig.VIDEO_VERIFY_INTERVAL_MAX_SEC).random()
    }

    private suspend fun handlePlayingVideo() {
        if (!ensureXuexitongForeground()) return
        playLaunchFailCount = 0
        onStatusUpdate("播放页: 读取视频时长...")

        // 新进入一次全屏播放会话：重置会话级停滞检测变量（保留单章节 stallReentryCount）
        lastVerifiedSec = -1
        stallCount = 0

        var initialProgress: VideoProgress? = null
        var recoveredWaitSec: Int? = null
        var replayDetected = false

        for (attempt in 1..3) {
            if (!ensureXuexitongForeground()) return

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

            val readPair = readVideoProgressSafely()
            if (readPair != null) {
                val parsed = VideoProgress(currentSec = readPair.first, totalSec = readPair.second)
                initialProgress = parsed
                lastVerifiedSec = parsed.currentSec
                stallCount = 0
                onVideoProgressObserved(parsed)
                break
            }

            // 唤出后再顺便检查一次是否刚好出现加载失败弹窗、弹题或重播按钮
            when (val failAfterRead = tryHandleVideoLoadFailDialog()) {
                LoadFailOutcome.AbortPlaybackLoop -> return
                LoadFailOutcome.ReplayDetected -> {
                    replayDetected = true
                    break
                }
                is LoadFailOutcome.RetriedAndRecovered -> {
                    if (failAfterRead.newWaitSec != null) {
                        recoveredWaitSec = failAfterRead.newWaitSec
                        break
                    }
                    continue
                }
                LoadFailOutcome.NoDialog -> Unit
            }

            val postSnapshot = captureScreenSnapshot() ?: return
            if (hasAnyKeyword(postSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
                handlePopupQuizDetected()
                return
            }
            if (hasAnyKeyword(postSnapshot, SelectorConfig.REPLAY_KEYWORDS)) {
                replayDetected = true
                break
            }

            if (attempt < 3) {
                delay(3_200L)
            }
        }

        if (replayDetected) {
            finishVideoAndExit("检测到重播，返回详情页")
            return
        }

        val bufferSec = AppPrefs.getVideoExtraBufferSec(service)
        val initialWaitSec: Int? = when {
            recoveredWaitSec != null -> recoveredWaitSec
            initialProgress != null && initialProgress.totalSec > 0 -> {
                if (isProgressFinished(initialProgress.currentSec, initialProgress.totalSec)) {
                    finishVideoAndExit("播放完毕，返回详情页")
                    return
                }
                initialProgress.remainingSec + bufferSec
            }
            else -> null
        }

        if (initialWaitSec != null) {
            runCountdownAndFinishPlayback(initialWaitSec = initialWaitSec, endExtendCount = 0)
            return
        }

        // 未能解析出进度条时长（兜底监控）：支持前台白名单暂停，每 5 秒静默巡检加载失败弹窗与视频弹题
        val scanIntervalSec = (SelectorConfig.LOAD_FAIL_SCAN_INTERVAL_MS / 1_000L).toInt().coerceAtLeast(3)
        val monitorTotalSec = (SelectorConfig.POPUP_SCAN_INTERVAL_MS / 1_000L).toInt().coerceAtLeast(10)
        var secLeft = monitorTotalSec
        var sinceSilentScan = 0

        while (secLeft > 0 && isRunning) {
            if (!ensureXuexitongForeground()) return
            onStatusUpdate("播放中(待校准时长) ${secLeft}s")
            delay(1_000L)
            secLeft--
            sinceSilentScan++

            if (sinceSilentScan >= scanIntervalSec && isRunning) {
                sinceSilentScan = 0
                when (val outcome = tryHandleVideoLoadFailDialog()) {
                    LoadFailOutcome.AbortPlaybackLoop -> return
                    LoadFailOutcome.ReplayDetected -> {
                        finishVideoAndExit("检测到重播，返回详情页")
                        return
                    }
                    is LoadFailOutcome.RetriedAndRecovered -> {
                        if (outcome.newWaitSec != null) {
                            runCountdownAndFinishPlayback(initialWaitSec = outcome.newWaitSec, endExtendCount = 0)
                            return
                        }
                    }
                    LoadFailOutcome.NoDialog -> Unit
                }

                val checkSnapshot = captureScreenSnapshot() ?: return
                if (hasAnyKeyword(checkSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
                    handlePopupQuizDetected()
                    return
                }
                if (hasAnyKeyword(checkSnapshot, SelectorConfig.REPLAY_KEYWORDS)) {
                    finishVideoAndExit("检测到重播，返回详情页")
                    return
                }
            }
        }
    }

    /**
     * 执行视频动态倒计时等待 + 结尾二次确认（防假播完漏刷）：
     * - 倒计时归零后必须先调用 readVideoProgressSafely() / 检测重播按钮确认进度 >= 95% 或剩余 < 5s
     * - 若进度未满，按 (totalSec - currentSec) + 10 秒动态续播（最多续播 3 次）
     */
    private suspend fun runCountdownAndFinishPlayback(
        initialWaitSec: Int,
        endExtendCount: Int = 0
    ) {
        val finishedCountdown = runVideoCountdownWithPopupScan(initialWaitSec)
        if (!finishedCountdown) {
            return
        }

        if (!ensureXuexitongForeground()) return

        // 倒计时结束后先检查是否正好弹出加载失败弹窗
        when (val endFail = tryHandleVideoLoadFailDialog()) {
            LoadFailOutcome.AbortPlaybackLoop -> return
            LoadFailOutcome.ReplayDetected -> {
                finishVideoAndExit("播放完毕，返回详情页")
                return
            }
            is LoadFailOutcome.RetriedAndRecovered -> {
                if (endFail.newWaitSec != null && endFail.newWaitSec > SelectorConfig.VIDEO_FINISH_REMAINING_THRESHOLD_SEC) {
                    runCountdownAndFinishPlayback(
                        initialWaitSec = endFail.newWaitSec,
                        endExtendCount = endExtendCount
                    )
                    return
                }
            }
            LoadFailOutcome.NoDialog -> Unit
        }

        // 结尾二次确认：先检查重播/结束提示或安全读取当前进度
        onStatusUpdate("结尾二次确认进度...")
        val preEndSnapshot = captureScreenSnapshot()
        if (preEndSnapshot != null && preEndSnapshot.packageName == SelectorConfig.TARGET_PACKAGE) {
            if (hasAnyKeyword(preEndSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
                handlePopupQuizDetected()
                return
            }
            if (hasAnyKeyword(preEndSnapshot, SelectorConfig.REPLAY_KEYWORDS)) {
                finishVideoAndExit("播放完毕，返回详情页")
                return
            }
        }

        val endPair = readVideoProgressSafely()
        val postEndSnapshot = captureScreenSnapshot()
        if (postEndSnapshot != null && postEndSnapshot.packageName == SelectorConfig.TARGET_PACKAGE) {
            if (hasAnyKeyword(postEndSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
                handlePopupQuizDetected()
                return
            }
            if (hasAnyKeyword(postEndSnapshot, SelectorConfig.REPLAY_KEYWORDS)) {
                finishVideoAndExit("播放完毕，返回详情页")
                return
            }
        }

        if (endPair != null) {
            val (currentSec, totalSec) = endPair
            if (isProgressFinished(currentSec, totalSec)) {
                onVideoProgressObserved(VideoProgress(currentSec, totalSec))
                finishVideoAndExit("播放完毕，返回详情页")
                return
            }

            // 进度明显未达标（未达 95% 且剩余 >= 5 秒）：先走一次停滞检测，再按 (totalSec - currentSec) + 10 秒动态续播
            when (evaluateProgressAndRescueStall(currentSec, totalSec)) {
                StallCheckOutcome.AbortPlaybackLoop -> return
                StallCheckOutcome.ReplayDetected,
                StallCheckOutcome.FinishedThresholdReached -> {
                    finishVideoAndExit("播放完毕，返回详情页")
                    return
                }
                is StallCheckOutcome.ContinueWithWait -> Unit
            }

            if (endExtendCount < SelectorConfig.VIDEO_MAX_END_EXTENSIONS) {
                val nextExtendIndex = endExtendCount + 1
                val extendWaitSec = (totalSec - currentSec).coerceAtLeast(0) +
                    SelectorConfig.VIDEO_END_EXTEND_EXTRA_SEC
                Log.i(
                    TAG,
                    "Video end progress incomplete ($currentSec/$totalSec), dynamic extend #$nextExtendIndex for ${extendWaitSec}s"
                )
                onStatusUpdate("进度未满，动态续播")
                delay(1_000L)
                runCountdownAndFinishPlayback(
                    initialWaitSec = extendWaitSec,
                    endExtendCount = nextExtendIndex
                )
                return
            }

            // 已续播 3 次仍未达 95%（可能是视频元数据总时长异常），避免无限卡死直接退出
            Log.w(
                TAG,
                "Reached max end extensions (${SelectorConfig.VIDEO_MAX_END_EXTENSIONS}) at $currentSec/$totalSec, exiting"
            )
            finishVideoAndExit("续播达上限，返回详情页")
            return
        }

        // 未能读出时间且无重播/报错弹窗：已走完完整倒计时，确认结束返回
        finishVideoAndExit("播放完毕，返回详情页")
    }

    /**
     * 播放倒计时主循环（动态校准 + 前台白名单守卫 + 停滞自救）：
     * - 离开学习通时自动暂停倒计时，每 2 秒静默等待切回后自动恢复
     * - 每 5 秒静默扫描一次「视频加载失败」弹窗与视频内弹题关键词（不点屏幕）
     * - 每 45~75 秒随机执行一次 readVideoProgressSafely() 动态重算剩余倒计时并检测停滞
     */
    private suspend fun runVideoCountdownWithPopupScan(initialWaitSec: Int): Boolean {
        val silentScanEverySec = (SelectorConfig.LOAD_FAIL_SCAN_INTERVAL_MS / 1_000L)
            .toInt()
            .coerceAtLeast(3)

        var remaining = initialWaitSec
        var sinceSilentScan = 0
        var sinceLastVerifySec = 0
        var nextVerifyDelaySec = randomVerifyIntervalSec()

        while (remaining > 0 && isRunning) {
            // 0. 前台包名白名单守卫：离开学习通时暂停倒计时，切回后自动恢复
            if (!isXuexitongInForeground()) {
                if (!ensureXuexitongForeground()) return false
                // 切回学习通后校验是否仍在播放页，并缩短下次校准延迟以同步最新进度
                val resumeSnapshot = captureScreenSnapshot()
                if (resumeSnapshot != null &&
                    resumeSnapshot.packageName == SelectorConfig.TARGET_PACKAGE &&
                    !resumeSnapshot.isLandscape &&
                    (findTaskPointNodes(resumeSnapshot).isNotEmpty() || findNextSectionNode(resumeSnapshot) != null)
                ) {
                    return false
                }
                sinceSilentScan = 0
                sinceLastVerifySec = (nextVerifyDelaySec - 3).coerceAtLeast(0)
                continue
            }

            onStatusUpdate("播放中 剩余${formatDuration(remaining)}")
            delay(1_000L)
            remaining--
            sinceSilentScan++
            sinceLastVerifySec++

            // 1. 每 5 秒静默扫描加载失败弹窗与视频内弹题关键词（绝不点击屏幕）
            if (sinceSilentScan >= silentScanEverySec && isRunning) {
                sinceSilentScan = 0
                if (!isXuexitongInForeground()) continue

                when (val outcome = tryHandleVideoLoadFailDialog()) {
                    LoadFailOutcome.AbortPlaybackLoop -> return false
                    LoadFailOutcome.ReplayDetected -> return true
                    is LoadFailOutcome.RetriedAndRecovered -> {
                        if (outcome.newWaitSec != null) {
                            remaining = outcome.newWaitSec
                        }
                        sinceSilentScan = 0
                        sinceLastVerifySec = 0
                        nextVerifyDelaySec = randomVerifyIntervalSec()
                        if (remaining <= 0) {
                            return isRunning
                        }
                        continue
                    }
                    LoadFailOutcome.NoDialog -> Unit
                }

                val silentSnapshot = captureScreenSnapshot()
                if (silentSnapshot != null && silentSnapshot.packageName == SelectorConfig.TARGET_PACKAGE) {
                    if (hasAnyKeyword(silentSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
                        handlePopupQuizDetected()
                        return false
                    }
                    if (hasAnyKeyword(silentSnapshot, SelectorConfig.REPLAY_KEYWORDS)) {
                        return true
                    }
                    // 若已退出全屏回到竖屏详情页，提前结束倒计时
                    if (!silentSnapshot.isLandscape &&
                        (findTaskPointNodes(silentSnapshot).isNotEmpty() || findNextSectionNode(silentSnapshot) != null)
                    ) {
                        return false
                    }
                }
            }

            // 2. 每 45~75 秒随机执行一次进度校验 + 动态校准倒计时 + 停滞自救
            if (sinceLastVerifySec >= nextVerifyDelaySec &&
                remaining > SelectorConfig.VIDEO_FINISH_REMAINING_THRESHOLD_SEC &&
                isRunning
            ) {
                sinceLastVerifySec = 0
                nextVerifyDelaySec = randomVerifyIntervalSec()
                if (!isXuexitongInForeground()) continue

                val verifiedPair = readVideoProgressSafely()
                if (verifiedPair != null) {
                    val (currentSec, totalSec) = verifiedPair
                    when (val stallOutcome = evaluateProgressAndRescueStall(currentSec, totalSec)) {
                        StallCheckOutcome.AbortPlaybackLoop -> return false
                        StallCheckOutcome.ReplayDetected,
                        StallCheckOutcome.FinishedThresholdReached -> return true
                        is StallCheckOutcome.ContinueWithWait -> {
                            remaining = stallOutcome.newWaitSec
                            Log.i(
                                TAG,
                                "Periodic verify synced: $currentSec/$totalSec -> remaining=${remaining}s (next check in ${nextVerifyDelaySec}s)"
                            )
                        }
                    }
                } else {
                    // 未读出时间时顺手检查是否出现重播按钮或弹窗题
                    val snap = captureScreenSnapshot()
                    if (snap != null && snap.packageName == SelectorConfig.TARGET_PACKAGE) {
                        if (hasAnyKeyword(snap, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
                            handlePopupQuizDetected()
                            return false
                        }
                        if (hasAnyKeyword(snap, SelectorConfig.REPLAY_KEYWORDS)) {
                            return true
                        }
                    }
                }
            }
        }
        return isRunning
    }

    /**
     * 进度停滞评估与自救逻辑：
     * - 进度正常前进（currentSec > lastVerifiedSec）：更新 lastVerifiedSec，重置 stallCount = 0
     * - 进度停滞（currentSec <= lastVerifiedSec 且未达 95%）：stallCount++
     *   - 第 1 次停滞：先查加载失败弹窗；若无弹窗则查找左下角播放按钮/含「播放」描述节点尝试恢复播放
     *   - 连续 2 次停滞：保持 justFinishedVideo = false（不增 chapterPlayCounts），退回详情页等 5 秒重进
     *   - 单章节停滞重进超过 3 次仍卡死：暂停状态机并震动提醒
     */
    private suspend fun evaluateProgressAndRescueStall(
        currentSec: Int,
        totalSec: Int
    ): StallCheckOutcome {
        val progress = VideoProgress(currentSec = currentSec, totalSec = totalSec)
        val bufferSec = AppPrefs.getVideoExtraBufferSec(service)
        val recalcWaitSec = progress.remainingSec + bufferSec

        if (isProgressFinished(currentSec, totalSec)) {
            onVideoProgressObserved(progress)
            lastVerifiedSec = currentSec
            stallCount = 0
            return StallCheckOutcome.FinishedThresholdReached
        }

        if (lastVerifiedSec < 0 || currentSec > lastVerifiedSec) {
            lastVerifiedSec = currentSec
            stallCount = 0
            onVideoProgressObserved(progress)
            return StallCheckOutcome.ContinueWithWait(recalcWaitSec)
        }

        // 进度停滞：currentSec <= lastVerifiedSec 且未达 95%
        stallCount++
        Log.w(
            TAG,
            "Video progress stalled at $currentSec/$totalSec (lastVerifiedSec=$lastVerifiedSec, stallCount=$stallCount, reentryCount=$stallReentryCount)"
        )

        if (stallCount == 1) {
            // 第 1 次停滞：优先排查加载失败弹窗
            when (val failOutcome = tryHandleVideoLoadFailDialog()) {
                LoadFailOutcome.AbortPlaybackLoop -> return StallCheckOutcome.AbortPlaybackLoop
                LoadFailOutcome.ReplayDetected -> return StallCheckOutcome.ReplayDetected
                is LoadFailOutcome.RetriedAndRecovered -> {
                    return StallCheckOutcome.ContinueWithWait(failOutcome.newWaitSec ?: recalcWaitSec)
                }
                LoadFailOutcome.NoDialog -> Unit
            }

            // 无加载失败弹窗：尝试点击左下角播放/暂停区域或含「播放」描述的节点恢复播放
            onStatusUpdate("检测到停滞，尝试恢复播放")
            attemptResumePlaybackFromStall()
            return StallCheckOutcome.ContinueWithWait(recalcWaitSec)
        }

        // 连续 2 次停滞：判定为网络静默死锁转圈 -> 保持 justFinishedVideo = false，不增加 chapterPlayCounts
        justFinishedVideo = false
        stallReentryCount++
        if (stallReentryCount > SelectorConfig.VIDEO_MAX_STALL_REENTRIES) {
            onAlertVibrate()
            stop("视频多次停滞卡死，已暂停")
            return StallCheckOutcome.AbortPlaybackLoop
        }

        pendingStallReenterWait = true
        lastVerifiedSec = -1
        stallCount = 0
        exitVideoPlayer(
            "连续停滞，退回重进 ($stallReentryCount/${SelectorConfig.VIDEO_MAX_STALL_REENTRIES})"
        )
        return StallCheckOutcome.AbortPlaybackLoop
    }

    /**
     * 第 1 次停滞时尝试点击播放按钮恢复播放（优先匹配左下角或含「播放」描述节点，兜底轻点左下角播放区）。
     */
    private suspend fun attemptResumePlaybackFromStall() {
        if (!isXuexitongInForeground()) return
        val snapshot = captureScreenSnapshot()
        if (snapshot != null && snapshot.packageName == SelectorConfig.TARGET_PACKAGE) {
            val resumeBtn = findPausedResumeButton(snapshot) ?: findAnyPlayDescButton(snapshot)
            if (resumeBtn != null && !resumeBtn.bounds.isEmpty) {
                gesture.clickRect(resumeBtn.bounds)
                delay(500L)
                return
            }
        }
        // 兜底点击横屏左下角播放/暂停按钮区域
        gesture.clickRatio(
            SelectorConfig.PLAYER_BOTTOM_LEFT_PLAY_X_RATIO,
            SelectorConfig.PLAYER_BOTTOM_LEFT_PLAY_Y_RATIO
        )
        delay(500L)
    }

    private suspend fun finishVideoAndExit(statusMsg: String) {
        consecutiveVideoReplays = 0
        justFinishedVideo = true
        resetChapterStallState()
        resetSectionLoadFailState()
        exitVideoPlayer(statusMsg)
    }

    private suspend fun delayWithForegroundPause(totalMs: Long) {
        var remainingMs = totalMs
        while (remainingMs > 0L && isRunning) {
            if (!ensureXuexitongForeground()) return
            val step = remainingMs.coerceAtMost(1_000L)
            delay(step)
            remainingMs -= step
        }
    }

    // ==================== 未完成任务点确认弹窗多窗口拦截 ====================

    /**
     * 拦截「当前章节还有任务点未完成，是否去完成？」原生弹窗并自动点击左侧「下一章节」放行：
     * - 复用多窗口遍历（service.windows + rootInActiveWindow），防止 Dialog 位于独立窗口层级漏检
     * - 严禁点击右侧「继续学习」
     * - 优先对「下一章节」执行 ACTION_CLICK；不可点击或点击无效时回退至 bounds 中心点 HumanGesture 模拟点击
     * - 点击后延迟 1500ms 等待弹窗关闭与页面跳转，返回 true
     */
    private suspend fun handleUnfinishedTaskDialog(): Boolean {
        if (!isXuexitongInForeground()) return false
        val match = findUnfinishedTaskDialog() ?: return false

        onStatusUpdate("检测到未完成提示，自动点击下一章节")
        Log.i(TAG, "Detected unfinished-task dialog (${match.matchedHint}), clicking allow button")

        val bounds = Rect(match.allowBounds)
        var actionClicked = false
        try {
            if (isXuexitongInForeground() && match.allowNode.isClickable) {
                actionClicked = try {
                    match.allowNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } catch (e: Exception) {
                    Log.w(TAG, "performAction(ACTION_CLICK) on unfinished-task allow button failed", e)
                    false
                }
            }
        } finally {
            recycleNodes(match.nodesToRecycle)
        }

        if (!isXuexitongInForeground()) return false

        if (!actionClicked) {
            gesture.clickRect(bounds)
        } else {
            // 短暂确认 ACTION_CLICK 是否生效，若确认框仍存在则回退坐标模拟点击
            delay(350L)
            if (isXuexitongInForeground() && hasUnfinishedTaskDialogOpen()) {
                Log.w(TAG, "ACTION_CLICK did not dismiss unfinished-task dialog, falling back to HumanGesture")
                gesture.clickRect(bounds)
            }
        }

        delay(SelectorConfig.UNFINISHED_DIALOG_CLOSE_WAIT_MS)
        return true
    }

    private fun hasUnfinishedTaskDialogOpen(): Boolean {
        val check = findUnfinishedTaskDialog() ?: return false
        recycleNodes(check.nodesToRecycle)
        return true
    }

    private fun findUnfinishedTaskDialog(): UnfinishedTaskDialogMatch? {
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
            Log.w(TAG, "Failed to read service.windows for unfinished-task dialog scan", e)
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
        var globalBestAllow: Pair<Int, AccessibilityNodeInfo>? = null

        for (rootIndex in roots.indices) {
            val root = roots[rootIndex]
            val windowNodes = mutableListOf<AccessibilityNodeInfo>()
            collectLiveNodesRecursive(root, 0, windowNodes)
            allOwnedNodes.addAll(windowNodes)

            var windowHint: String? = null
            var windowBestAllow: Pair<Int, AccessibilityNodeInfo>? = null

            for (node in windowNodes) {
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                if (text.isEmpty() && desc.isEmpty()) continue

                val matchedHintKw = SelectorConfig.UNFINISHED_TASK_DIALOG_KEYWORDS.firstOrNull { kw ->
                    text.contains(kw, ignoreCase = true) || desc.contains(kw, ignoreCase = true)
                }
                if (matchedHintKw != null) {
                    if (windowHint == null) windowHint = matchedHintKw
                    if (globalHint == null) globalHint = matchedHintKw
                    continue
                }

                // 严禁点击右侧「继续学习」
                if (text.contains("继续学习") || desc.contains("继续学习")) {
                    continue
                }

                val score = scoreUnfinishedAllowButtonNode(node, text, desc)
                if (score > 0) {
                    if (windowBestAllow == null || score > windowBestAllow.first) {
                        windowBestAllow = score to node
                    }
                    if (globalBestAllow == null || score > globalBestAllow.first) {
                        globalBestAllow = score to node
                    }
                }
            }

            // 优先匹配同一窗口（如独立 Dialog 窗口）内同时命中提示词与「下一章节」按钮
            if (windowHint != null && windowBestAllow != null) {
                val bounds = Rect()
                windowBestAllow.second.getBoundsInScreen(bounds)
                if (!bounds.isEmpty) {
                    for (j in (rootIndex + 1) until roots.size) {
                        safeRecycle(roots[j])
                    }
                    return UnfinishedTaskDialogMatch(
                        matchedHint = windowHint,
                        allowNode = windowBestAllow.second,
                        allowBounds = bounds,
                        nodesToRecycle = allOwnedNodes
                    )
                }
            }
        }

        if (globalHint != null && globalBestAllow != null) {
            val bounds = Rect()
            globalBestAllow.second.getBoundsInScreen(bounds)
            if (!bounds.isEmpty) {
                return UnfinishedTaskDialogMatch(
                    matchedHint = globalHint,
                    allowNode = globalBestAllow.second,
                    allowBounds = bounds,
                    nodesToRecycle = allOwnedNodes
                )
            }
        }

        recycleNodes(allOwnedNodes)
        return null
    }

    private fun scoreUnfinishedAllowButtonNode(
        node: AccessibilityNodeInfo,
        text: String,
        desc: String
    ): Int {
        val matchedKw = SelectorConfig.UNFINISHED_TASK_ALLOW_BUTTON_KEYWORDS.firstOrNull { kw ->
            text.equals(kw, ignoreCase = true) ||
                desc.equals(kw, ignoreCase = true) ||
                (text.length <= kw.length + 2 && text.contains(kw, ignoreCase = true)) ||
                (desc.length <= kw.length + 2 && desc.contains(kw, ignoreCase = true))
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

        // 缓冲结束后安全唤出控制栏，重新解析时间并检查左下角是否处于暂停态
        var recoveredPair = readVideoProgressSafely()
        var controlSnapshot = captureScreenSnapshot() ?: return LoadFailOutcome.RetriedAndRecovered(
            recoveredPair?.let { (cur, total) ->
                val p = VideoProgress(cur, total)
                onVideoProgressObserved(p)
                lastVerifiedSec = cur
                stallCount = 0
                p.remainingSec + AppPrefs.getVideoExtraBufferSec(service)
            }
        )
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
            val afterResume = extractVideoProgress(controlSnapshot)
            if (afterResume != null && afterResume.totalSec > 0) {
                recoveredPair = afterResume.currentSec to afterResume.totalSec
            }
        }

        val finalPair = recoveredPair ?: extractVideoProgress(controlSnapshot)
            ?.takeIf { it.totalSec > 0 }
            ?.let { it.currentSec to it.totalSec }

        if (finalPair != null) {
            val newProgress = VideoProgress(currentSec = finalPair.first, totalSec = finalPair.second)
            onVideoProgressObserved(newProgress)
            if (lastVerifiedSec < 0 || newProgress.currentSec > lastVerifiedSec) {
                lastVerifiedSec = newProgress.currentSec
                stallCount = 0
            }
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
            if (isXuexitongInForeground() && match.retryNode.isClickable) {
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

        if (!isXuexitongInForeground()) return

        if (!actionClicked) {
            gesture.clickRect(bounds)
            return
        }

        // 短暂确认 ACTION_CLICK 是否真实生效，若弹窗仍滞留则兜底执行带随机偏移的坐标点击
        delay(350L)
        if (isXuexitongInForeground() && hasVideoLoadFailDialogOpen()) {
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
     * 在整个播放页查找包含「播放」描述且不含「暂停」的可点击/播放恢复节点（停滞自救辅助）。
     */
    private fun findAnyPlayDescButton(snapshot: ScreenSnapshot): UiNode? {
        return snapshot.nodes.firstOrNull { node ->
            !node.bounds.isEmpty &&
                !node.text.contains("暂停", ignoreCase = true) &&
                !node.contentDesc.contains("暂停", ignoreCase = true) &&
                (node.contentDesc.contains("播放", ignoreCase = true) ||
                    node.text.contains("播放", ignoreCase = true))
        }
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
        if (!ensureXuexitongForeground()) return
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
            playLaunchFailCount = 0
            lastDetailChapterTitle = ""
            resetSectionLoadFailState()
            resetChapterStallState()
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
                node.text.contains(kw, ignoreCase = true) ||
                    node.contentDesc.contains(kw, ignoreCase = true)
            }
        }
    }

    private fun findVisibleNextSectionNode(snapshot: ScreenSnapshot): UiNode? {
        val byId = findFirstByViewIds(snapshot, SelectorConfig.NEXT_SECTION_VIEW_IDS)
        if (byId != null && isVisibleOnScreen(byId.bounds, snapshot.screenWidth, snapshot.screenHeight)) {
            return byId
        }

        return snapshot.nodes.firstOrNull { node ->
            isVisibleOnScreen(node.bounds, snapshot.screenWidth, snapshot.screenHeight) &&
                SelectorConfig.NEXT_SECTION_KEYWORDS.any { kw ->
                    node.text.contains(kw, ignoreCase = true) ||
                        node.contentDesc.contains(kw, ignoreCase = true)
                }
        }
    }

    private fun isVisibleOnScreen(bounds: Rect, screenW: Int, screenH: Int): Boolean {
        return !bounds.isEmpty &&
            bounds.centerX() in 1 until screenW &&
            bounds.centerY() in 1 until screenH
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

    private fun hasAnyKeywordInPageAndTitle(
        snapshot: ScreenSnapshot,
        chapterTitle: String,
        keywords: List<String>
    ): Boolean {
        if (chapterTitle.isNotEmpty() &&
            keywords.any { kw -> chapterTitle.contains(kw, ignoreCase = true) }
        ) {
            return true
        }
        return hasAnyKeyword(snapshot, keywords)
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
