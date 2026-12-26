package com.xxt.helper.util

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.util.Log
import android.view.WindowManager
import com.xxt.helper.config.SelectorConfig
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.random.Random

/**
 * 拟人化手势操作封装：
 * - 点击坐标附加 ±10px 随机偏移
 * - 按压时长在 60~140ms 随机波动
 * - 动作间隔在 2000~5000ms 随机波动
 * - 执行前校验前台包名白名单，并临时将悬浮窗设为 FLAG_NOT_TOUCHABLE 防止误触
 */
class HumanGesture(
    private val service: AccessibilityService,
    private val isTargetForeground: () -> Boolean = { true },
    private val onSetOverlayPassThrough: suspend (Boolean) -> Unit = {}
) {

    companion object {
        private const val TAG = "HumanGesture"
        private const val OVERLAY_PASS_THROUGH_SETTLE_MS = 35L
    }

    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val gestureMutex = Mutex()

    private fun screenBounds(): Pair<Int, Int> {
        val bounds = windowManager.maximumWindowMetrics.bounds
        return bounds.width().coerceAtLeast(100) to bounds.height().coerceAtLeast(100)
    }

    /**
     * 拟人化单点点击。
     */
    suspend fun click(
        x: Float,
        y: Float,
        jitterPx: Int = SelectorConfig.CLICK_JITTER_PX
    ): Boolean {
        val (screenW, screenH) = screenBounds()
        val dx = if (jitterPx > 0) Random.nextInt(-jitterPx, jitterPx + 1) else 0
        val dy = if (jitterPx > 0) Random.nextInt(-jitterPx, jitterPx + 1) else 0
        val targetX = (x + dx).coerceIn(1f, (screenW - 2).toFloat())
        val targetY = (y + dy).coerceIn(1f, (screenH - 2).toFloat())
        val pressDuration = Random.nextLong(
            SelectorConfig.CLICK_PRESS_MIN_MS,
            SelectorConfig.CLICK_PRESS_MAX_MS + 1L
        )

        val path = Path().apply {
            moveTo(targetX, targetY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, pressDuration)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        return dispatch(gesture)
    }

    /**
     * 拟人化点击目标区域中心。
     */
    suspend fun clickRect(rect: Rect): Boolean {
        if (rect.isEmpty) return false
        val maxJitterX = (rect.width() / 4).coerceIn(0, SelectorConfig.CLICK_JITTER_PX)
        val maxJitterY = (rect.height() / 4).coerceIn(0, SelectorConfig.CLICK_JITTER_PX)
        val dx = if (maxJitterX > 0) Random.nextInt(-maxJitterX, maxJitterX + 1) else 0
        val dy = if (maxJitterY > 0) Random.nextInt(-maxJitterY, maxJitterY + 1) else 0
        return click(
            x = rect.exactCenterX() + dx,
            y = rect.exactCenterY() + dy,
            jitterPx = 0
        )
    }

    /**
     * 按屏幕相对比例点击（0f..1f）。
     */
    suspend fun clickRatio(xRatio: Float, yRatio: Float): Boolean {
        val (screenW, screenH) = screenBounds()
        return click(screenW * xRatio, screenH * yRatio)
    }

    /**
     * 拟人化平滑滑动（带起终点随机偏移与轻微弧线控制点）。
     */
    suspend fun swipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = Random.nextLong(
            SelectorConfig.SWIPE_DURATION_MIN_MS,
            SelectorConfig.SWIPE_DURATION_MAX_MS + 1L
        )
    ): Boolean {
        val (screenW, screenH) = screenBounds()
        val jitter = SelectorConfig.CLICK_JITTER_PX
        val sx = (startX + Random.nextInt(-jitter, jitter + 1)).coerceIn(2f, (screenW - 2).toFloat())
        val sy = (startY + Random.nextInt(-jitter, jitter + 1)).coerceIn(2f, (screenH - 2).toFloat())
        val ex = (endX + Random.nextInt(-jitter, jitter + 1)).coerceIn(2f, (screenW - 2).toFloat())
        val ey = (endY + Random.nextInt(-jitter, jitter + 1)).coerceIn(2f, (screenH - 2).toFloat())

        val ctrlX = ((sx + ex) / 2f + Random.nextInt(-18, 19)).coerceIn(2f, (screenW - 2).toFloat())
        val ctrlY = ((sy + ey) / 2f + Random.nextInt(-18, 19)).coerceIn(2f, (screenH - 2).toFloat())

        val path = Path().apply {
            moveTo(sx, sy)
            quadTo(ctrlX, ctrlY, ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(150L))
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        return dispatch(gesture)
    }

    /**
     * 按屏幕比例滑动（如目录页向上平滑滚动一屏）。
     */
    suspend fun swipeRatio(
        startXRatio: Float,
        startYRatio: Float,
        endXRatio: Float,
        endYRatio: Float
    ): Boolean {
        val (screenW, screenH) = screenBounds()
        return swipe(
            startX = screenW * startXRatio,
            startY = screenH * startYRatio,
            endX = screenW * endXRatio,
            endY = screenH * endYRatio
        )
    }

    /**
     * 动作间随机等待（默认 2000~5000ms）。
     */
    suspend fun randomActionDelay(
        minMs: Long = SelectorConfig.ACTION_DELAY_MIN_MS,
        maxMs: Long = SelectorConfig.ACTION_DELAY_MAX_MS
    ) {
        val low = minMs.coerceAtLeast(0L)
        val high = maxMs.coerceAtLeast(low)
        val waitMs = if (high == low) low else Random.nextLong(low, high + 1L)
        delay(waitMs)
    }

    private suspend fun dispatch(gesture: GestureDescription): Boolean {
        if (!isTargetForeground()) {
            Log.w(TAG, "Gesture blocked: target app is not in foreground")
            return false
        }

        return gestureMutex.withLock {
            if (!isTargetForeground()) {
                Log.w(TAG, "Gesture blocked inside lock: target app left foreground")
                return@withLock false
            }

            onSetOverlayPassThrough(true)
            try {
                delay(OVERLAY_PASS_THROUGH_SETTLE_MS)
                if (!isTargetForeground()) {
                    Log.w(TAG, "Gesture aborted after settle: target app left foreground")
                    return@withLock false
                }
                dispatchRaw(gesture)
            } finally {
                withContext(NonCancellable) {
                    delay(SelectorConfig.OVERLAY_TOUCH_RESTORE_DELAY_MS)
                    onSetOverlayPassThrough(false)
                }
            }
        }
    }

    private suspend fun dispatchRaw(gesture: GestureDescription): Boolean {
        return suspendCancellableCoroutine { continuation ->
            try {
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) {
                            continuation.resume(true)
                        }
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) {
                            continuation.resume(false)
                        }
                    }
                }
                val accepted = service.dispatchGesture(gesture, callback, null)
                if (!accepted && continuation.isActive) {
                    continuation.resume(false)
                }
            } catch (e: Exception) {
                Log.e(TAG, "dispatchGesture failed", e)
                if (continuation.isActive) {
                    continuation.resume(false)
                }
            }
        }
    }
}
