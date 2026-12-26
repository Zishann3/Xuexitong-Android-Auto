package com.xxt.helper.ui

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import com.xxt.helper.R
import com.xxt.helper.config.AppPrefs
import com.xxt.helper.databinding.LayoutFloatingWindowBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * 可拖拽半透明紧凑悬浮窗管理器：
 * - WindowManager.LayoutParams 强制附加 FLAG_KEEP_SCREEN_ON 防止息屏
 * - 实时状态栏（单行小字）+ [抓取节点] + [开始/暂停]
 * - 支持竖屏/横屏切换时自动边界回弹，避免悬浮窗移出屏幕外
 */
class FloatingWindowManager(
    private val service: AccessibilityService,
    private val onDumpClicked: () -> Unit,
    private val onToggleRunClicked: () -> Unit
) {

    companion object {
        private const val TAG = "FloatingWindowManager"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val touchSlop = ViewConfiguration.get(service).scaledTouchSlop

    private var binding: LayoutFloatingWindowBinding? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attachedWindowType: Int? = null
    private var isAttached = false

    private var latestStatusText: String = service.getString(R.string.float_status_idle)
    private var isRunning: Boolean = false
    private var isDumping: Boolean = false
    private var isTouchPassThrough: Boolean = false

    /**
     * 临时切换悬浮窗是否透传触摸事件（FLAG_NOT_TOUCHABLE）：
     * 在执行无障碍模拟手势前开启透传，手势结束后恢复，彻底防止横屏点击落到悬浮窗或误触暂停按钮。
     */
    suspend fun setTouchPassThrough(passThrough: Boolean) {
        withContext(Dispatchers.Main.immediate) {
            isTouchPassThrough = passThrough
            val root = binding?.root ?: return@withContext
            val params = layoutParams ?: return@withContext
            if (!isAttached) return@withContext

            val newFlags = if (passThrough) {
                params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            if (params.flags != newFlags) {
                params.flags = newFlags
                try {
                    windowManager.updateViewLayout(root, params)
                } catch (e: Exception) {
                    Log.w(TAG, "updateViewLayout for FLAG_NOT_TOUCHABLE=$passThrough failed", e)
                }
            }
        }
    }

    fun show() {
        runOnMain {
            if (isAttached) return@runOnMain
            attachInternal()
        }
    }

    /**
     * 当用户在设置页新授予 SYSTEM_ALERT_WINDOW 后，可将兜底窗口平滑升级为 TYPE_APPLICATION_OVERLAY。
     */
    fun refreshOverlayWindowIfNeeded() {
        runOnMain {
            val desiredType = resolveWindowType()
            if (!isAttached) {
                attachInternal()
            } else if (attachedWindowType != desiredType) {
                dismissInternal()
                attachInternal()
            }
        }
    }

    fun dismiss() {
        runOnMain {
            dismissInternal()
        }
    }

    fun updateStatus(status: String) {
        latestStatusText = status
        runOnMain {
            binding?.tvFloatStatus?.text = status
        }
    }

    fun setRunningState(running: Boolean) {
        isRunning = running
        runOnMain {
            val b = binding ?: return@runOnMain
            if (running) {
                b.btnToggleRun.text = service.getString(R.string.float_btn_pause)
                b.btnToggleRun.setBackgroundResource(R.drawable.bg_float_btn_stop)
            } else {
                b.btnToggleRun.text = service.getString(R.string.float_btn_start)
                b.btnToggleRun.setBackgroundResource(R.drawable.bg_float_btn_primary)
            }
        }
    }

    fun setDumpingState(dumping: Boolean) {
        isDumping = dumping
        runOnMain {
            val b = binding ?: return@runOnMain
            b.btnDumpNodes.isEnabled = !dumping
            b.btnDumpNodes.alpha = if (dumping) 0.55f else 1.0f
        }
    }

    fun onOrientationChanged() {
        runOnMain {
            val root = binding?.root ?: return@runOnMain
            val params = layoutParams ?: return@runOnMain
            if (!isAttached) return@runOnMain

            clampPositionToScreen(params, root.width, root.height)
            try {
                windowManager.updateViewLayout(root, params)
            } catch (e: Exception) {
                Log.w(TAG, "updateViewLayout on orientation change failed", e)
            }
        }
    }

    private fun resolveWindowType(): Int {
        return if (Settings.canDrawOverlays(service)) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachInternal() {
        val inflater = LayoutInflater.from(service)
        val b = LayoutFloatingWindowBinding.inflate(inflater)

        val windowType = resolveWindowType()
        val displayBounds = windowManager.maximumWindowMetrics.bounds
        val defaultX = (displayBounds.width() * 0.04f).toInt()
        val defaultY = (displayBounds.height() * 0.14f).toInt()

        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (isTouchPassThrough) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = AppPrefs.getFloatX(service, defaultX)
            y = AppPrefs.getFloatY(service, defaultY)
        }
        clampPositionToScreen(params, 0, 0)

        b.tvFloatStatus.text = latestStatusText
        if (isRunning) {
            b.btnToggleRun.text = service.getString(R.string.float_btn_pause)
            b.btnToggleRun.setBackgroundResource(R.drawable.bg_float_btn_stop)
        } else {
            b.btnToggleRun.text = service.getString(R.string.float_btn_start)
            b.btnToggleRun.setBackgroundResource(R.drawable.bg_float_btn_primary)
        }
        b.btnDumpNodes.isEnabled = !isDumping
        b.btnDumpNodes.alpha = if (isDumping) 0.55f else 1.0f

        attachDragListener(b.floatRoot, params, b.root, onClick = null)
        attachDragListener(b.tvFloatStatus, params, b.root, onClick = null)
        attachDragListener(b.btnDumpNodes, params, b.root) {
            if (!isDumping) {
                onDumpClicked()
            }
        }
        attachDragListener(b.btnToggleRun, params, b.root) {
            onToggleRunClicked()
        }

        try {
            windowManager.addView(b.root, params)
            binding = b
            layoutParams = params
            attachedWindowType = windowType
            isAttached = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach floating window (type=$windowType)", e)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(
        targetView: View,
        params: WindowManager.LayoutParams,
        rootView: View,
        onClick: (() -> Unit)?
    ) {
        var downRawX = 0f
        var downRawY = 0f
        var startParamX = 0
        var startParamY = 0
        var dragging = false

        targetView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startParamX = params.x
                    startParamY = params.y
                    dragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging && isAttached) {
                        params.x = startParamX + dx
                        params.y = startParamY + dy
                        clampPositionToScreen(params, rootView.width, rootView.height)
                        try {
                            windowManager.updateViewLayout(rootView, params)
                        } catch (e: Exception) {
                            Log.w(TAG, "updateViewLayout failed during drag", e)
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        AppPrefs.saveFloatPosition(service, params.x, params.y)
                    } else {
                        onClick?.invoke()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
    }

    private fun clampPositionToScreen(
        params: WindowManager.LayoutParams,
        viewWidth: Int,
        viewHeight: Int
    ) {
        val density = service.resources.displayMetrics.density
        val displayBounds = windowManager.maximumWindowMetrics.bounds
        val marginPx = (8 * density).toInt()
        val estWidth = if (viewWidth > 0) viewWidth else (180 * density).toInt()
        val estHeight = if (viewHeight > 0) viewHeight else (68 * density).toInt()

        val maxX = (displayBounds.width() - estWidth - marginPx).coerceAtLeast(marginPx)
        val maxY = (displayBounds.height() - estHeight - marginPx).coerceAtLeast(marginPx)
        params.x = params.x.coerceIn(marginPx, maxX)
        params.y = params.y.coerceIn(marginPx, maxY)
    }

    private fun dismissInternal() {
        val root = binding?.root
        if (isAttached && root != null) {
            try {
                windowManager.removeViewImmediate(root)
            } catch (e: Exception) {
                Log.w(TAG, "removeViewImmediate failed", e)
            }
        }
        isAttached = false
        attachedWindowType = null
        binding = null
        layoutParams = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
