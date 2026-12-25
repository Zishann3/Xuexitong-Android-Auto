package com.xxt.helper.util

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.xxt.helper.config.AppPrefs
import com.xxt.helper.config.SelectorConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 无障碍节点树调试抓包工具：
 * - 遍历 rootInActiveWindow 及必要时的多窗口（过滤自身悬浮窗）
 * - 按 `[深度] className | viewIdResourceName | text | contentDescription | clickable | bounds(l,t,r,b)` 输出树状文本
 * - 剪枝完全空信息且无子节点的冗余容器，保留含文本、描述、ID 或可点击的原生/WebView 节点
 * - 调试模式下检测到「任务点」文本时，自动在末尾附带其左侧偏移区域的取色 RGB/HSV 结果
 * - 同时写入系统剪贴板与 Download/cx_node_dump_时间戳.txt
 */
class NodeDumper(
    private val service: AccessibilityService,
    private val colorDetector: ColorDetector
) {

    data class DumpResult(
        val fileName: String,
        val savedLocation: String,
        val copiedToClipboard: Boolean,
        val nodeCount: Int,
        val taskPointSampledCount: Int,
        val errorMessage: String? = null
    )

    private data class PrunedNode(
        val depth: Int,
        val className: String,
        val viewId: String,
        val text: String,
        val contentDesc: String,
        val clickable: Boolean,
        val bounds: Rect,
        val children: List<PrunedNode>
    )

    private data class TaskPointHit(
        val label: String,
        val bounds: Rect
    )

    companion object {
        private const val TAG = "NodeDumper"
        private const val MAX_DEPTH = 60
        private const val MAX_TEXT_PREVIEW = 120
    }

    /**
     * 抓取当前屏幕无障碍节点树（含调试模式任务点取色），复制到剪贴板并保存到 Download 目录。
     */
    suspend fun dumpCurrentScreen(): DumpResult {
        val debugMode = AppPrefs.isDebugMode(service)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "cx_node_dump_${timestamp}.txt"
        val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val displayBounds = windowManager.maximumWindowMetrics.bounds
        val density = service.resources.displayMetrics.density
        val orientation = if (displayBounds.width() > displayBounds.height()) "LANDSCAPE" else "PORTRAIT"

        val sb = StringBuilder(8192)
        sb.appendLine("========================================")
        sb.appendLine("XXT Accessibility Node Dump")
        sb.appendLine("time=$timestamp | debugMode=$debugMode")
        sb.appendLine("screen=${displayBounds.width()}x${displayBounds.height()} | density=$density | orientation=$orientation")
        sb.appendLine("format: [depth] className | viewIdResourceName | text | contentDescription | clickable | bounds(left,top,right,bottom)")
        sb.appendLine("========================================")

        val taskPointHits = mutableListOf<TaskPointHit>()
        var totalPrintedNodes = 0

        val windowSnapshots = collectTargetWindowRoots()
        if (windowSnapshots.isEmpty()) {
            sb.appendLine("(未能获取到有效的活动窗口节点，请确认目标应用在前台且无障碍服务正常)")
        } else {
            windowSnapshots.forEachIndexed { index, (header, root) ->
                sb.appendLine()
                sb.appendLine("=== Window #$index $header ===")
                try {
                    val pruned = pruneNode(root, depth = 0, taskHits = taskPointHits)
                    if (pruned != null) {
                        totalPrintedNodes += appendPrunedTree(sb, pruned)
                    } else {
                        sb.appendLine("(该窗口过滤后无有效节点)")
                    }
                } finally {
                    safeRecycle(root)
                }
            }
        }

        var sampledCount = 0
        if (debugMode) {
            sb.appendLine()
            sb.appendLine("=== 调试模式：任务点左侧取色校准 ===")
            if (taskPointHits.isEmpty()) {
                sb.appendLine("当前屏幕未检测到包含「${SelectorConfig.TASK_POINT_KEYWORD}」的文本节点。")
            } else {
                val colorLogs = colorDetector.withScreenshot { bitmap ->
                    val lines = mutableListOf<String>()
                    taskPointHits.forEachIndexed { idx, hit ->
                        lines.add("任务点 #$idx: text=\"${hit.label}\" bounds(${hit.bounds.left},${hit.bounds.top},${hit.bounds.right},${hit.bounds.bottom})")
                        val defaultRect = colorDetector.computeTaskPointIconRect(hit.bounds)
                        val defaultSample = colorDetector.sampleRegionColor(bitmap, defaultRect)
                        lines.add("  [默认偏移 ${SelectorConfig.TASK_ICON_OFFSET_LEFT_DP}dp] ${defaultSample.toLogString()}")

                        SelectorConfig.DEBUG_EXTRA_LEFT_OFFSETS_DP.forEach { offsetDp ->
                            val probeRect = colorDetector.computeTaskPointIconRect(
                                taskTextBounds = hit.bounds,
                                offsetLeftDp = offsetDp
                            )
                            val probeSample = colorDetector.sampleRegionColor(bitmap, probeRect)
                            lines.add("  [对比偏移 ${offsetDp}dp] ${probeSample.toLogString()}")
                        }
                        sampledCount++
                    }
                    lines
                }

                if (colorLogs == null) {
                    sb.appendLine("截屏失败（可能触发系统截屏限流或受安全窗口限制），未能获取 RGB 值。")
                } else {
                    colorLogs.forEach { sb.appendLine(it) }
                }
            }
        }

        val fullDumpText = sb.toString()

        val clipboardOk = copyToClipboard(fullDumpText)
        val (savedLocation, saveError) = withContext(Dispatchers.IO) {
            saveToDownloads(fileName, fullDumpText)
        }

        return DumpResult(
            fileName = fileName,
            savedLocation = savedLocation,
            copiedToClipboard = clipboardOk,
            nodeCount = totalPrintedNodes,
            taskPointSampledCount = sampledCount,
            errorMessage = saveError
        )
    }

    private fun collectTargetWindowRoots(): List<Pair<String, AccessibilityNodeInfo>> {
        val result = mutableListOf<Pair<String, AccessibilityNodeInfo>>()
        val seenWindowIds = mutableSetOf<Int>()
        val selfPkg = service.packageName

        val activeRoot = service.rootInActiveWindow
        if (activeRoot != null) {
            if (activeRoot.packageName?.toString() != selfPkg) {
                seenWindowIds.add(activeRoot.windowId)
                val pkg = activeRoot.packageName?.toString() ?: "unknown"
                result.add("[ACTIVE pkg=$pkg windowId=${activeRoot.windowId}]" to activeRoot)
            } else {
                safeRecycle(activeRoot)
            }
        }

        val allWindows = try {
            service.windows
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read service.windows", e)
            emptyList()
        }

        for (window in allWindows) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                window.type == AccessibilityWindowInfo.TYPE_SYSTEM
            ) {
                continue
            }
            val root = window.root ?: continue
            val pkg = root.packageName?.toString() ?: "unknown"
            if (pkg == selfPkg || !seenWindowIds.add(root.windowId)) {
                safeRecycle(root)
                continue
            }

            val title = sanitize(window.title?.toString() ?: "")
            val typeName = windowTypeName(window.type)
            result.add("[type=$typeName pkg=$pkg title=$title windowId=${root.windowId}]" to root)
        }

        return result
    }

    private fun pruneNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        taskHits: MutableList<TaskPointHit>
    ): PrunedNode? {
        if (depth > MAX_DEPTH) return null

        val className = node.className?.toString() ?: ""
        val viewId = node.viewIdResourceName ?: ""
        val text = sanitize(node.text?.toString() ?: "")
        val contentDesc = sanitize(node.contentDescription?.toString() ?: "")
        val clickable = node.isClickable
        val scrollable = node.isScrollable
        val bounds = Rect()
        node.getBoundsInScreen(bounds)

        if (text.contains(SelectorConfig.TASK_POINT_KEYWORD) ||
            contentDesc.contains(SelectorConfig.TASK_POINT_KEYWORD)
        ) {
            if (!bounds.isEmpty) {
                val label = text.ifEmpty { contentDesc }
                taskHits.add(TaskPointHit(label = label, bounds = Rect(bounds)))
            }
        }

        val keptChildren = mutableListOf<PrunedNode>()
        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            try {
                val prunedChild = pruneNode(child, depth + 1, taskHits)
                if (prunedChild != null) {
                    keptChildren.add(prunedChild)
                }
            } finally {
                safeRecycle(child)
            }
        }

        val hasMeaningfulInfo = text.isNotEmpty() ||
            contentDesc.isNotEmpty() ||
            clickable ||
            scrollable ||
            viewId.isNotEmpty() ||
            className.contains("WebView", ignoreCase = true)

        if (!hasMeaningfulInfo && keptChildren.isEmpty()) {
            return null
        }

        return PrunedNode(
            depth = depth,
            className = className.ifEmpty { "-" },
            viewId = viewId.ifEmpty { "-" },
            text = text.ifEmpty { "-" },
            contentDesc = contentDesc.ifEmpty { "-" },
            clickable = clickable,
            bounds = bounds,
            children = keptChildren
        )
    }

    private fun appendPrunedTree(sb: StringBuilder, node: PrunedNode): Int {
        val indent = "  ".repeat(node.depth.coerceAtMost(24))
        sb.append(indent)
            .append('[')
            .append(node.depth)
            .append("] ")
            .append(node.className)
            .append(" | ")
            .append(node.viewId)
            .append(" | ")
            .append(node.text)
            .append(" | ")
            .append(node.contentDesc)
            .append(" | clickable=")
            .append(node.clickable)
            .append(" | bounds(")
            .append(node.bounds.left).append(',')
            .append(node.bounds.top).append(',')
            .append(node.bounds.right).append(',')
            .append(node.bounds.bottom)
            .append(')')
            .append('\n')

        var count = 1
        for (child in node.children) {
            count += appendPrunedTree(sb, child)
        }
        return count
    }

    private suspend fun copyToClipboard(content: String): Boolean = withContext(Dispatchers.Main) {
        try {
            val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@withContext false
            val clip = ClipData.newPlainText("cx_node_dump", content)
            clipboard.setPrimaryClip(clip)
            true
        } catch (e: Exception) {
            Log.e(TAG, "copyToClipboard failed", e)
            false
        }
    }

    private fun saveToDownloads(fileName: String, content: String): Pair<String, String?> {
        // Android 11+ (minSdk 30) 优先使用 MediaStore.Downloads，无需额外存储权限
        try {
            val resolver = service.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { output ->
                    output.write(content.toByteArray(Charsets.UTF_8))
                    output.flush()
                }
                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                return "Download/$fileName" to null
            }
        } catch (e: Exception) {
            Log.e(TAG, "MediaStore.Downloads save failed, falling back to app external dir", e)
        }

        return try {
            val dir = service.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: service.filesDir
            val file = File(dir, fileName)
            file.writeText(content, Charsets.UTF_8)
            file.absolutePath to null
        } catch (e: Exception) {
            Log.e(TAG, "Fallback save failed", e)
            "" to (e.message ?: "保存文件失败")
        }
    }

    private fun sanitize(raw: String): String {
        val cleaned = raw.replace('\r', ' ').replace('\n', ' ').trim()
        return if (cleaned.length > MAX_TEXT_PREVIEW) {
            cleaned.take(MAX_TEXT_PREVIEW) + "..."
        } else {
            cleaned
        }
    }

    private fun windowTypeName(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "APPLICATION"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "IME"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "A11Y_OVERLAY"
        else -> "TYPE_$type"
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
