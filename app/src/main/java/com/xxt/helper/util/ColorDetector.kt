package com.xxt.helper.util

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.Log
import android.view.Display
import android.view.WindowManager
import com.xxt.helper.config.SelectorConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * 任务点颜色识别工具（Android 11+ 免授权截屏）：
 * - 封装 AccessibilityService.takeScreenshot
 * - HardwareBuffer -> 软件 ARGB_8888 Bitmap 后立刻 close() 并 recycle()，防止内存泄漏
 * - 统计区域平均 RGB/HSV 与彩色像素占比，区分橙色（未完成）、绿色（已完成）、其他
 */
class ColorDetector(private val service: AccessibilityService) {

    enum class TaskColor(val label: String) {
        ORANGE_UNFINISHED("橙色-未完成"),
        GREEN_COMPLETED("绿色-已完成"),
        OTHER("其他")
    }

    data class ColorSampleResult(
        val category: TaskColor,
        val rect: Rect,
        val totalPixels: Int,
        val avgR: Int,
        val avgG: Int,
        val avgB: Int,
        val avgH: Float,
        val avgS: Float,
        val avgV: Float,
        val chromaPixels: Int,
        val chromaR: Int,
        val chromaG: Int,
        val chromaB: Int,
        val chromaH: Float,
        val chromaS: Float,
        val chromaV: Float,
        val orangeRatio: Float,
        val greenRatio: Float
    ) {
        fun toLogString(): String {
            return String.format(
                Locale.US,
                "rect(%d,%d,%d,%d) => %s | avgRGB(%d,%d,%d) avgHSV(%.1f,%.2f,%.2f) | chromaRGB(%d,%d,%d) chromaHSV(%.1f,%.2f,%.2f) | orange=%.1f%% green=%.1f%% (px=%d/%d)",
                rect.left, rect.top, rect.right, rect.bottom,
                category.label,
                avgR, avgG, avgB, avgH, avgS, avgV,
                chromaR, chromaG, chromaB, chromaH, chromaS, chromaV,
                orangeRatio * 100f, greenRatio * 100f,
                chromaPixels, totalPixels
            )
        }
    }

    companion object {
        private const val TAG = "ColorDetector"
        private const val SCREENSHOT_TIMEOUT_MS = 4_000L
        private const val RETRY_INTERVAL_SHORT_MS = 1_050L
    }

    private val screenshotExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    /**
     * 安全持有一次软件 Bitmap 截屏并在回调结束后强制 recycle()。
     */
    suspend fun <T> withScreenshot(block: (Bitmap) -> T): T? {
        val bitmap = captureSoftwareBitmap() ?: return null
        return try {
            block(bitmap)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    /**
     * 截屏并对指定区域取色，采样完成后立刻释放 Bitmap。
     */
    suspend fun sampleRegionColor(rect: Rect): ColorSampleResult? {
        return withScreenshot { bitmap ->
            sampleRegionColor(bitmap, rect)
        }
    }

    /**
     * 在已截取的软件 ARGB_8888 Bitmap 上统计指定小区域像素的 RGB/HSV，判定任务点颜色。
     */
    fun sampleRegionColor(bitmap: Bitmap, rect: Rect): ColorSampleResult {
        val left = rect.left.coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
        val top = rect.top.coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
        val right = rect.right.coerceIn(left, bitmap.width)
        val bottom = rect.bottom.coerceIn(top, bitmap.height)
        val clampedRect = Rect(left, top, right, bottom)

        val width = clampedRect.width()
        val height = clampedRect.height()
        if (width <= 0 || height <= 0) {
            return emptyResult(clampedRect)
        }

        val totalPixels = width * height
        val pixels = IntArray(totalPixels)
        bitmap.getPixels(pixels, 0, width, left, top, width, height)

        var sumR = 0L
        var sumG = 0L
        var sumB = 0L

        var chromaCount = 0
        var chromaSumR = 0L
        var chromaSumG = 0L
        var chromaSumB = 0L

        var orangeCount = 0
        var greenCount = 0
        val hsv = FloatArray(3)
        val thresholds = SelectorConfig.ColorThresholds

        for (pixel in pixels) {
            val r = Color.red(pixel)
            val g = Color.green(pixel)
            val b = Color.blue(pixel)
            sumR += r
            sumG += g
            sumB += b

            Color.RGBToHSV(r, g, b, hsv)
            val h = hsv[0]
            val s = hsv[1]
            val v = hsv[2]

            if (s >= thresholds.MIN_CHROMA_SATURATION && v >= thresholds.MIN_CHROMA_VALUE) {
                chromaCount++
                chromaSumR += r
                chromaSumG += g
                chromaSumB += b

                if (isOrangePixel(h, s, v, r, g, b)) {
                    orangeCount++
                } else if (isGreenPixel(h, s, v, r, g, b)) {
                    greenCount++
                }
            }
        }

        val avgR = (sumR / totalPixels).toInt()
        val avgG = (sumG / totalPixels).toInt()
        val avgB = (sumB / totalPixels).toInt()
        val avgHsv = FloatArray(3)
        Color.RGBToHSV(avgR, avgG, avgB, avgHsv)

        val chromaR: Int
        val chromaG: Int
        val chromaB: Int
        val chromaHsv = FloatArray(3)
        if (chromaCount > 0) {
            chromaR = (chromaSumR / chromaCount).toInt()
            chromaG = (chromaSumG / chromaCount).toInt()
            chromaB = (chromaSumB / chromaCount).toInt()
            Color.RGBToHSV(chromaR, chromaG, chromaB, chromaHsv)
        } else {
            chromaR = avgR
            chromaG = avgG
            chromaB = avgB
            chromaHsv[0] = avgHsv[0]
            chromaHsv[1] = avgHsv[1]
            chromaHsv[2] = avgHsv[2]
        }

        val orangeRatio = orangeCount.toFloat() / totalPixels.toFloat()
        val greenRatio = greenCount.toFloat() / totalPixels.toFloat()

        val category = classify(
            orangeCount = orangeCount,
            greenCount = greenCount,
            orangeRatio = orangeRatio,
            greenRatio = greenRatio,
            avgR = avgR,
            avgG = avgG,
            avgB = avgB,
            avgHsv = avgHsv
        )

        return ColorSampleResult(
            category = category,
            rect = clampedRect,
            totalPixels = totalPixels,
            avgR = avgR,
            avgG = avgG,
            avgB = avgB,
            avgH = avgHsv[0],
            avgS = avgHsv[1],
            avgV = avgHsv[2],
            chromaPixels = chromaCount,
            chromaR = chromaR,
            chromaG = chromaG,
            chromaB = chromaB,
            chromaH = chromaHsv[0],
            chromaS = chromaHsv[1],
            chromaV = chromaHsv[2],
            orangeRatio = orangeRatio,
            greenRatio = greenRatio
        )
    }

    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    /**
     * 根据「任务点」文本节点的 bounds 计算其左侧任务图标的采样区域。
     */
    fun computeTaskPointIconRect(
        taskTextBounds: Rect,
        offsetLeftDp: Float = SelectorConfig.TASK_ICON_OFFSET_LEFT_DP,
        halfSizeDp: Float = SelectorConfig.TASK_ICON_SAMPLE_HALF_SIZE_DP
    ): Rect {
        val density = service.resources.displayMetrics.density
        val displayBounds = windowManager.maximumWindowMetrics.bounds
        val screenW = displayBounds.width().coerceAtLeast(100)
        val screenH = displayBounds.height().coerceAtLeast(100)

        val offsetPx = (offsetLeftDp * density).roundToInt()
        val halfPx = (halfSizeDp * density).roundToInt().coerceAtLeast(6)

        val centerX = (taskTextBounds.left - offsetPx).coerceIn(halfPx, (screenW - halfPx).coerceAtLeast(halfPx))
        val centerY = taskTextBounds.centerY().coerceIn(halfPx, (screenH - halfPx).coerceAtLeast(halfPx))

        return Rect(
            (centerX - halfPx).coerceAtLeast(0),
            (centerY - halfPx).coerceAtLeast(0),
            (centerX + halfPx).coerceAtMost(screenW),
            (centerY + halfPx).coerceAtMost(screenH)
        )
    }

    fun release() {
        screenshotExecutor.shutdownNow()
    }

    private fun isOrangePixel(h: Float, s: Float, v: Float, r: Int, g: Int, b: Int): Boolean {
        val t = SelectorConfig.ColorThresholds
        return h in t.ORANGE_HUE_MIN..t.ORANGE_HUE_MAX &&
            s >= t.ORANGE_SAT_MIN &&
            v >= t.ORANGE_VAL_MIN &&
            r > g && r > b
    }

    private fun isGreenPixel(h: Float, s: Float, v: Float, r: Int, g: Int, b: Int): Boolean {
        val t = SelectorConfig.ColorThresholds
        return h in t.GREEN_HUE_MIN..t.GREEN_HUE_MAX &&
            s >= t.GREEN_SAT_MIN &&
            v >= t.GREEN_VAL_MIN &&
            g >= r && g > b
    }

    private fun classify(
        orangeCount: Int,
        greenCount: Int,
        orangeRatio: Float,
        greenRatio: Float,
        avgR: Int,
        avgG: Int,
        avgB: Int,
        avgHsv: FloatArray
    ): TaskColor {
        val t = SelectorConfig.ColorThresholds
        val orangeValid = orangeCount >= t.MIN_MATCH_PIXEL_COUNT &&
            orangeRatio >= t.MIN_MATCH_PIXEL_RATIO
        val greenValid = greenCount >= t.MIN_MATCH_PIXEL_COUNT &&
            greenRatio >= t.MIN_MATCH_PIXEL_RATIO

        if (orangeValid && orangeCount > greenCount * 1.4f) {
            return TaskColor.ORANGE_UNFINISHED
        }
        if (greenValid && greenCount > orangeCount * 1.4f) {
            return TaskColor.GREEN_COMPLETED
        }
        if (isOrangePixel(avgHsv[0], avgHsv[1], avgHsv[2], avgR, avgG, avgB)) {
            return TaskColor.ORANGE_UNFINISHED
        }
        if (isGreenPixel(avgHsv[0], avgHsv[1], avgHsv[2], avgR, avgG, avgB)) {
            return TaskColor.GREEN_COMPLETED
        }
        return TaskColor.OTHER
    }

    private fun emptyResult(rect: Rect): ColorSampleResult {
        return ColorSampleResult(
            category = TaskColor.OTHER,
            rect = rect,
            totalPixels = 0,
            avgR = 0, avgG = 0, avgB = 0,
            avgH = 0f, avgS = 0f, avgV = 0f,
            chromaPixels = 0,
            chromaR = 0, chromaG = 0, chromaB = 0,
            chromaH = 0f, chromaS = 0f, chromaV = 0f,
            orangeRatio = 0f, greenRatio = 0f
        )
    }

    private sealed class CaptureOutcome {
        data class Success(val bitmap: Bitmap) : CaptureOutcome()
        data class Failure(val errorCode: Int) : CaptureOutcome()
    }

    private suspend fun captureSoftwareBitmap(): Bitmap? {
        val firstAttempt = captureOnce()
        if (firstAttempt is CaptureOutcome.Success) {
            return firstAttempt.bitmap
        }
        if (firstAttempt is CaptureOutcome.Failure &&
            firstAttempt.errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
        ) {
            delay(RETRY_INTERVAL_SHORT_MS)
            val secondAttempt = captureOnce()
            if (secondAttempt is CaptureOutcome.Success) {
                return secondAttempt.bitmap
            }
        }
        return null
    }

    private suspend fun captureOnce(): CaptureOutcome {
        val result = withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) {
            suspendCancellableCoroutine<CaptureOutcome> { continuation ->
                try {
                    service.takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        screenshotExecutor,
                        object : AccessibilityService.TakeScreenshotCallback {
                            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                                val hardwareBuffer = screenshot.hardwareBuffer
                                val colorSpace = screenshot.colorSpace
                                var swBitmap: Bitmap? = null
                                try {
                                    val hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                                    try {
                                        swBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                    } finally {
                                        hwBitmap?.recycle()
                                    }
                                } catch (e: Exception) {
                                    Log.e(TAG, "Failed to convert HardwareBuffer to ARGB_8888", e)
                                } finally {
                                    hardwareBuffer.close()
                                }

                                if (continuation.isActive) {
                                    if (swBitmap != null) {
                                        continuation.resume(CaptureOutcome.Success(swBitmap))
                                    } else {
                                        continuation.resume(CaptureOutcome.Failure(-1))
                                    }
                                } else {
                                    swBitmap?.recycle()
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                Log.w(TAG, "takeScreenshot failed, errorCode=$errorCode")
                                if (continuation.isActive) {
                                    continuation.resume(CaptureOutcome.Failure(errorCode))
                                }
                            }
                        }
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "takeScreenshot exception", e)
                    if (continuation.isActive) {
                        continuation.resume(CaptureOutcome.Failure(-2))
                    }
                }
            }
        }
        return result ?: CaptureOutcome.Failure(-3)
    }
}
