package com.xxt.helper.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.xxt.helper.ui.FloatingWindowManager
import com.xxt.helper.util.ColorDetector
import com.xxt.helper.util.HumanGesture
import com.xxt.helper.util.NodeDumper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 超星学习通看课助手核心无障碍服务：
 * - 依托系统级 AccessibilityService 保活
 * - 管理悬浮控制面板、节点抓包器、取色器、拟人化手势与自动状态机
 */
class CourseAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "CourseA11yService"

        @Volatile
        var instance: CourseAccessibilityService? = null
            private set

        val isRunning: Boolean
            get() = instance != null
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var humanGesture: HumanGesture
    private lateinit var colorDetector: ColorDetector
    private lateinit var nodeDumper: NodeDumper
    private lateinit var floatingWindowManager: FloatingWindowManager
    private lateinit var automationEngine: AutomationEngine

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "CourseAccessibilityService connected")

        humanGesture = HumanGesture(this)
        colorDetector = ColorDetector(this)
        nodeDumper = NodeDumper(this, colorDetector)

        floatingWindowManager = FloatingWindowManager(
            service = this,
            onDumpClicked = { handleDumpNodesClick() },
            onToggleRunClicked = { handleToggleRunClick() }
        )

        automationEngine = AutomationEngine(
            service = this,
            scope = serviceScope,
            gesture = humanGesture,
            colorDetector = colorDetector,
            onStatusUpdate = { status -> floatingWindowManager.updateStatus(status) },
            onRunningChanged = { running -> floatingWindowManager.setRunningState(running) },
            onAlertVibrate = { vibrateAlert() }
        )

        floatingWindowManager.show()
        floatingWindowManager.updateStatus("待机")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 状态机采用主动协程轮询 + 按需读取节点树，避免高频事件风暴造成耗电与抖动
    }

    override fun onInterrupt() {
        Log.w(TAG, "CourseAccessibilityService interrupted")
        if (::automationEngine.isInitialized) {
            automationEngine.stop("服务被中断")
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::floatingWindowManager.isInitialized) {
            floatingWindowManager.onOrientationChanged()
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "CourseAccessibilityService destroyed")
        if (::automationEngine.isInitialized) {
            automationEngine.stop("已停止")
        }
        if (::floatingWindowManager.isInitialized) {
            floatingWindowManager.dismiss()
        }
        if (::colorDetector.isInitialized) {
            colorDetector.release()
        }
        serviceScope.cancel()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    fun refreshFloatingWindow() {
        if (::floatingWindowManager.isInitialized) {
            floatingWindowManager.refreshOverlayWindowIfNeeded()
        }
    }

    private fun handleToggleRunClick() {
        if (!::automationEngine.isInitialized) return
        automationEngine.toggle()
    }

    private fun handleDumpNodesClick() {
        if (!::nodeDumper.isInitialized || !::floatingWindowManager.isInitialized) return

        serviceScope.launch {
            floatingWindowManager.setDumpingState(true)
            val previousWasRunning = ::automationEngine.isInitialized && automationEngine.isRunning
            if (!previousWasRunning) {
                floatingWindowManager.updateStatus("正在抓取节点...")
            }

            try {
                val result = withContext(Dispatchers.Default) {
                    nodeDumper.dumpCurrentScreen()
                }
                val clipMsg = if (result.copiedToClipboard) "已复制剪贴板" else "剪贴板写入失败"
                val colorMsg = if (result.taskPointSampledCount > 0) {
                    "，任务点取色 ${result.taskPointSampledCount} 处"
                } else {
                    ""
                }
                val toastMsg = if (result.errorMessage == null) {
                    "抓包完成(${result.nodeCount}节点$colorMsg)\n$clipMsg | ${result.savedLocation}"
                } else {
                    "抓包完成(${result.nodeCount}节点)\n$clipMsg | 保存失败: ${result.errorMessage}"
                }
                Toast.makeText(applicationContext, toastMsg, Toast.LENGTH_LONG).show()
                if (!previousWasRunning) {
                    floatingWindowManager.updateStatus("抓包完成 (${result.nodeCount})")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Dump nodes failed", e)
                Toast.makeText(
                    applicationContext,
                    "抓取节点失败: ${e.message}",
                    Toast.LENGTH_SHORT
                ).show()
                if (!previousWasRunning) {
                    floatingWindowManager.updateStatus("抓包失败")
                }
            } finally {
                floatingWindowManager.setDumpingState(false)
            }
        }
    }

    private fun vibrateAlert() {
        try {
            val pattern = longArrayOf(0L, 350L, 150L, 350L, 150L, 500L)
            val effect = VibrationEffect.createWaveform(pattern, -1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(effect)
            } else {
                @Suppress("DEPRECATION")
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                vibrator?.vibrate(effect)
            }
        } catch (e: Exception) {
            Log.w(TAG, "vibrateAlert failed", e)
        }
    }
}
