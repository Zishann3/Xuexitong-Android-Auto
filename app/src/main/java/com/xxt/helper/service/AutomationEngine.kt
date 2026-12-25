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

/**
 * 核心自动看课协程状态机：
 * - IN_DETAIL     （章节详情页：测验跳过、任务点红绿取色分发）
 * - PLAYING_VIDEO （横屏播放页：读取时长倒计时 + 每 25 秒静默扫描弹窗题 + 播完返回）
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

    companion object {
        private const val TAG = "AutomationEngine"
        private const val MAX_TREE_DEPTH = 55
    }

    private var loopJob: Job? = null
    private var detailNoTaskRetryCount = 0
    private var lastCatalogSignature = ""
    private var catalogSameScreenCount = 0
    private var consecutiveVideoReplays = 0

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
                onStatusUpdate("运行异常，已暂停")
                onRunningChanged(false)
            }
        }
    }

    fun stop(statusText: String = "待机") {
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
                val clicked = clickNextSection(snapshot)
                if (!clicked) {
                    onStatusUpdate("未找到下一节按钮")
                }
                gesture.randomActionDelay()
                return
            }

            // 颜色未识别时，若页面包含测验关键词则跳过；否则等待并提示抓包校准
            if (hasQuiz) {
                onStatusUpdate("跳过测验页")
                clickNextSection(snapshot)
                gesture.randomActionDelay()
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
            val clicked = clickNextSection(snapshot)
            if (!clicked) {
                onStatusUpdate("测验页未找到下一节")
            }
            gesture.randomActionDelay()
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
                clickNextSection(snapshot)
                gesture.randomActionDelay()
            }
            return
        }

        onStatusUpdate("详情页等待中...")
        delay(2_200L)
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
        return gesture.clickRect(nextNode.bounds)
    }

    // ==================== PLAYING_VIDEO（横屏全屏播放页） ====================

    private suspend fun handlePlayingVideo() {
        onStatusUpdate("播放页: 读取视频时长...")

        var progress: VideoProgress? = null
        var replayDetected = false

        for (attempt in 1..3) {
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
                break
            }

            if (attempt < 3) {
                delay(2_200L)
            }
        }

        if (replayDetected) {
            exitVideoPlayer("检测到重播，返回详情页")
            return
        }

        val bufferSec = AppPrefs.getVideoExtraBufferSec(service)
        if (progress != null && progress.totalSec > 0) {
            val remaining = progress.remainingSec
            if (remaining <= 1) {
                exitVideoPlayer("播放完毕，返回详情页")
                return
            }

            val totalWaitSec = remaining + bufferSec
            val finishedCountdown = runVideoCountdownWithPopupScan(totalWaitSec)
            if (!finishedCountdown) {
                return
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
            exitVideoPlayer("播放完毕，返回详情页")
            return
        }

        // 未能解析出进度条时长（例如第一阶段尚未适配时间节点 ID），静默监控 25 秒并定期扫描弹窗
        val scanIntervalSec = (SelectorConfig.POPUP_SCAN_INTERVAL_MS / 1_000L).toInt().coerceAtLeast(10)
        for (secLeft in scanIntervalSec downTo 1) {
            if (!isRunning) return
            onStatusUpdate("播放中(待校准时长) ${secLeft}s")
            delay(1_000L)
        }
        val checkSnapshot = captureScreenSnapshot() ?: return
        if (hasAnyKeyword(checkSnapshot, SelectorConfig.POPUP_QUIZ_KEYWORDS)) {
            handlePopupQuizDetected()
        } else if (hasAnyKeyword(checkSnapshot, SelectorConfig.REPLAY_KEYWORDS)) {
            exitVideoPlayer("检测到重播，返回详情页")
        }
    }

    /**
     * 播放倒计时循环：每 25 秒静默扫描一次是否出现视频内弹窗题目。
     * 返回 true 表示正常走完倒计时（或提前检测到重播）；返回 false 表示因弹窗暂停或切出页面中断。
     */
    private suspend fun runVideoCountdownWithPopupScan(initialWaitSec: Int): Boolean {
        val scanEverySec = (SelectorConfig.POPUP_SCAN_INTERVAL_MS / 1_000L).toInt().coerceAtLeast(5)
        var remaining = initialWaitSec
        var sinceLastScan = 0

        while (remaining > 0 && isRunning) {
            onStatusUpdate("播放中 剩余${formatDuration(remaining)}")
            delay(1_000L)
            remaining--
            sinceLastScan++

            if (sinceLastScan >= scanEverySec && remaining > 0) {
                sinceLastScan = 0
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
            // 策略 1：扫描数字角标或配置的任务角标 ID，验证是否为橙色圆点
            val badgeCandidates = findCatalogBadgeNodes(snapshot)
            for (badge in badgeCandidates) {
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

            // 策略 2：扫描可见章节行的左右侧角标区域，寻找橙色未完成圆点
            val rowCandidates = findCatalogRowNodes(snapshot)
            for (row in rowCandidates) {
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
