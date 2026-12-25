package com.xxt.helper

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.xxt.helper.config.AppPrefs
import com.xxt.helper.config.SelectorConfig
import com.xxt.helper.databinding.ActivityMainBinding
import com.xxt.helper.service.CourseAccessibilityService

/**
 * 极简控制台：
 * - 实时检测并跳转开启「无障碍服务」与「悬浮窗权限 (SYSTEM_ALERT_WINDOW)」
 * - 切换「调试模式 / 自动模式」
 * - 配置视频结束额外缓冲秒数（默认 15 秒）
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        initViews()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
        // 如果无障碍服务已运行且刚授予悬浮窗权限，刷新悬浮窗层级
        CourseAccessibilityService.instance?.refreshFloatingWindow()
    }

    private fun initViews() {
        binding.btnOpenAccessibility.setOnClickListener {
            openAccessibilitySettings()
        }

        binding.btnOpenOverlay.setOnClickListener {
            openOverlayPermissionSettings()
        }

        binding.btnLaunchChaoxing.setOnClickListener {
            launchChaoxingApp()
        }

        val initialDebug = AppPrefs.isDebugMode(this)
        binding.switchDebugMode.isChecked = initialDebug
        updateModeDescription(initialDebug)

        binding.switchDebugMode.setOnCheckedChangeListener { _, isChecked ->
            AppPrefs.setDebugMode(this, isChecked)
            updateModeDescription(isChecked)
        }

        val savedBuffer = AppPrefs.getVideoExtraBufferSec(this)
        binding.etBufferSeconds.setText(savedBuffer.toString())

        binding.btnSaveBuffer.setOnClickListener {
            val raw = binding.etBufferSeconds.text?.toString()?.trim().orEmpty()
            val parsed = raw.toIntOrNull()
            if (parsed == null) {
                Toast.makeText(this, "请输入有效的整数秒数", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val clamped = parsed.coerceIn(
                AppPrefs.MIN_VIDEO_EXTRA_BUFFER_SEC,
                AppPrefs.MAX_VIDEO_EXTRA_BUFFER_SEC
            )
            AppPrefs.setVideoExtraBufferSec(this, clamped)
            binding.etBufferSeconds.setText(clamped.toString())
            Toast.makeText(this, "已保存：视频结束额外缓冲 $clamped 秒", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshPermissionStatus() {
        val a11yEnabled = CourseAccessibilityService.isRunning || isAccessibilityServiceEnabled()
        updateStatusBadge(
            enabled = a11yEnabled,
            badgeView = binding.tvAccessibilityStatus,
            actionBtn = binding.btnOpenAccessibility
        )

        val overlayEnabled = Settings.canDrawOverlays(this)
        updateStatusBadge(
            enabled = overlayEnabled,
            badgeView = binding.tvOverlayStatus,
            actionBtn = binding.btnOpenOverlay
        )

        val launchIntent = packageManager.getLaunchIntentForPackage(SelectorConfig.TARGET_PACKAGE)
        val installed = launchIntent != null
        binding.tvTargetAppStatus.text = if (installed) {
            "状态：${getString(R.string.status_installed)} (${SelectorConfig.TARGET_PACKAGE})"
        } else {
            "状态：${getString(R.string.status_not_installed)} (${SelectorConfig.TARGET_PACKAGE})"
        }
        binding.btnLaunchChaoxing.isEnabled = installed
    }

    private fun updateStatusBadge(
        enabled: Boolean,
        badgeView: android.widget.TextView,
        actionBtn: com.google.android.material.button.MaterialButton
    ) {
        if (enabled) {
            badgeView.text = getString(R.string.status_enabled)
            badgeView.setBackgroundResource(R.drawable.bg_status_ok)
            badgeView.setTextColor(ContextCompat.getColor(this, R.color.color_ok_text))
            actionBtn.text = getString(R.string.btn_manage)
        } else {
            badgeView.text = getString(R.string.status_disabled)
            badgeView.setBackgroundResource(R.drawable.bg_status_bad)
            badgeView.setTextColor(ContextCompat.getColor(this, R.color.color_bad_text))
            actionBtn.text = getString(R.string.btn_go_settings)
        }
    }

    private fun updateModeDescription(debugMode: Boolean) {
        if (debugMode) {
            binding.tvModeTitle.text = "当前模式：调试模式"
            binding.tvModeDesc.text = "抓取节点时自动对「任务点」左侧取色校准，并在悬浮窗展示详细状态日志"
        } else {
            binding.tvModeTitle.text = "当前模式：自动模式"
            binding.tvModeDesc.text = "精简状态显示，全自动执行任务点检测、播放等待、切节与测验跳过"
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val expectedComponent = ComponentName(this, CourseAccessibilityService::class.java)
        val fullFlat = expectedComponent.flattenToString()
        val shortFlat = expectedComponent.flattenToShortString()

        return enabledServices
            .split(':')
            .any { it.equals(fullFlat, ignoreCase = true) || it.equals(shortFlat, ignoreCase = true) }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            Toast.makeText(this, "无法打开无障碍设置页: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openOverlayPermissionSettings() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "无法打开悬浮窗权限设置页: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchChaoxingApp() {
        val intent = packageManager.getLaunchIntentForPackage(SelectorConfig.TARGET_PACKAGE)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } else {
            Toast.makeText(this, "未检测到超星学习通 (${SelectorConfig.TARGET_PACKAGE})", Toast.LENGTH_SHORT).show()
        }
    }
}
