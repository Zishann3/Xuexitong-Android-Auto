package com.xxt.helper.config

/**
 * 集中式界面选择器与识别参数配置。
 *
 * 第一阶段使用合理的默认占位值；第二阶段拿到真机抓取的节点树与取色日志后，
 * 只需集中更新本文件中的 viewId、关键词、相对坐标比例与色值阈值即可完成适配。
 */
object SelectorConfig {

    // ================= 目标应用 =================
    const val TARGET_PACKAGE = "com.chaoxing.mobile"

    // ================= 章节详情页 (IN_DETAIL) =================
    const val TASK_POINT_KEYWORD = "任务点"

    /** 测验/答题/非视频任务页关键词（全页与标题模糊匹配，命中且无视频正向特征词时直接下滑跳过） */
    val QUIZ_KEYWORDS = listOf(
        "章节测验",
        "自测题",
        "自测",
        "随堂练习",
        "单元测试",
        "待完成",
        "由此作答",
        "单选题",
        "多选题",
        "判断题",
        "填空题",
        "简答题",
        "提交",
        "重做",
        "作业",
        "考试"
    )

    /** 视频页正向特征词（同时出现时避免被标题中的普通词误判为纯测验页） */
    val VIDEO_CLUE_KEYWORDS = listOf(
        "观看时长",
        "总时长",
        "完成条件",
        "不可离开",
        "页面最小化"
    )

    /** 「下一节」按钮优先匹配的 viewId（第二阶段根据真实抓包补充） */
    val NEXT_SECTION_VIEW_IDS = listOf<String>(
        // 示例占位：如 "com.chaoxing.mobile:id/btn_next"
    )

    /** 「下一节」按钮文本/描述关键词 */
    val NEXT_SECTION_KEYWORDS = listOf(
        "下一节",
        "下一章"
    )

    /** 点击下一节后弹出的「未完成任务点」确认框提示特征词 */
    val UNFINISHED_TASK_DIALOG_KEYWORDS = listOf(
        "还有任务点未完成",
        "是否去完成",
        "任务点未完成"
    )

    /** 「未完成任务点」确认框放行按钮文本（严禁匹配右侧「继续学习」） */
    val UNFINISHED_TASK_ALLOW_BUTTON_KEYWORDS = listOf(
        "下一章节"
    )

    /** 点击「下一节」后等待未完成提示框弹出的检测延迟（毫秒） */
    const val NEXT_CLICK_DIALOG_CHECK_DELAY_MS = 1_200L

    /** 点击「下一章节」放行后等待弹窗关闭与跳转的延迟（毫秒） */
    const val UNFINISHED_DIALOG_CLOSE_WAIT_MS = 1_500L

    /** 放行或点击下一节后重新提取章节标题前的等待范围（毫秒） */
    const val NEXT_CHAPTER_VERIFY_MIN_MS = 2_000L
    const val NEXT_CHAPTER_VERIFY_MAX_MS = 3_000L

    /** 详情页视频播放按钮/封面优先匹配的 viewId（第二阶段补充） */
    val VIDEO_PLAY_VIEW_IDS = listOf<String>(
        // 示例占位：如 "com.chaoxing.mobile:id/iv_play"
    )

    /** 详情页视频播放按钮文本/描述关键词 */
    val VIDEO_PLAY_DESC_KEYWORDS = listOf(
        "播放",
        "开始播放",
        "播放视频"
    )

    /** 详情页辅助识别关键词 */
    val DETAIL_PAGE_HINT_KEYWORDS = listOf(
        "任务点",
        "下一节",
        "上一节",
        "章节测验",
        "随堂练习"
    )

    /**
     * 「任务点」左侧状态图标的默认采样区域偏移（dp）：
     * 采样框中心位于 taskBounds.left - TASK_ICON_OFFSET_LEFT_DP，垂直居中于 taskBounds.centerY()。
     */
    const val TASK_ICON_OFFSET_LEFT_DP = 18f
    const val TASK_ICON_SAMPLE_HALF_SIZE_DP = 9f

    /** 调试模式额外探测的左侧偏移列表（dp），方便单次抓包对比多个距离的取色结果 */
    val DEBUG_EXTRA_LEFT_OFFSETS_DP = listOf(12f, 24f, 36f)

    /** 找不到明确播放控件时，在「任务点」文本下方偏移点击视频封面的默认距离（dp） */
    const val VIDEO_COVER_OFFSET_BELOW_TASK_DP = 110f

    /** 首次点播无响应后，重试点击基于「任务点」bounds.bottom 向下偏移的随机范围（dp，避开顶部讨论卡片） */
    const val VIDEO_LAUNCH_RETRY_OFFSET_MIN_DP = 250f
    const val VIDEO_LAUNCH_RETRY_OFFSET_MAX_DP = 350f

    /** 点击播放后等待拉起全屏播放页的校验时长（毫秒） */
    const val VIDEO_LAUNCH_VERIFY_WAIT_MS = 3_500L

    /** 首次点播失败后等待再次尝试点击的延迟（毫秒） */
    const val VIDEO_LAUNCH_RETRY_WAIT_MS = 1_500L

    /** 连续点播无响应熔断次数上限（达到后判定为非视频任务并下滑跳过） */
    const val VIDEO_MAX_PLAY_LAUNCH_FAILS = 2

    /** 详情页下滑查找「下一节」按钮时的最大连续上滑次数 */
    const val DETAIL_SCROLL_NEXT_MAX_SWIPES = 6

    /** 找不到「任务点」节点位置时的视频封面屏幕相对坐标兜底 */
    const val VIDEO_COVER_FALLBACK_X_RATIO = 0.50f
    const val VIDEO_COVER_FALLBACK_Y_RATIO = 0.36f

    // ================= 横屏播放页 (PLAYING_VIDEO) =================
    /** 视频内弹窗题目关键词（倒计时期间每 25 秒静默扫描一次） */
    val POPUP_QUIZ_KEYWORDS = listOf(
        "随堂测验",
        "随堂练习",
        "单选题",
        "多选题",
        "判断题",
        "填空题",
        "提交",
        "请作答"
    )

    /** 播放页优先匹配的播放器/进度条/时间控件 viewId（第二阶段补充） */
    val PLAYER_VIEW_IDS = listOf<String>(
        // 示例占位：如 "com.chaoxing.mobile:id/tv_current_time"
    )

    /** 播放页左上角返回按钮优先匹配的 viewId（第二阶段补充） */
    val PLAYER_BACK_VIEW_IDS = listOf<String>(
        // 示例占位：如 "com.chaoxing.mobile:id/iv_back"
    )

    /** 播放页返回按钮描述关键词 */
    val PLAYER_BACK_DESC_KEYWORDS = listOf(
        "返回",
        "退出全屏",
        "Navigate up"
    )

    /** 播放结束/重播按钮关键词 */
    val REPLAY_KEYWORDS = listOf(
        "重播",
        "重新播放",
        "再看一遍",
        "已播完",
        "播放结束",
        "播放完成"
    )

    /** 视频加载失败弹窗提示特征词 */
    val VIDEO_LOAD_FAIL_KEYWORDS = listOf(
        "视频加载失败",
        "切换线路",
        "检查网络连接",
        "加载失败"
    )

    /** 视频加载失败弹窗「重试」按钮文本/描述关键词 */
    val VIDEO_RETRY_BUTTON_KEYWORDS = listOf(
        "重试",
        "重新加载"
    )

    /** 播放页左下角恢复播放/暂停状态按钮优先匹配的 viewId（第二阶段可补充） */
    val PLAYER_RESUME_PLAY_VIEW_IDS = listOf<String>()

    /** 播放页左下角处于暂停态时的按钮文本/描述特征词 */
    val PLAYER_RESUME_PLAY_KEYWORDS = listOf(
        "播放",
        "开始播放",
        "继续播放",
        "点击重试",
        "重试"
    )

    /** 匹配播放时间 MM:SS 或 HH:MM:SS（兼容 "03:15" 与 "03:15 / 12:30"） */
    val VIDEO_TIME_REGEX = Regex("""(?<!\d)(\d{1,2}:\d{2}(?::\d{2})?)(?!\d)""")

    /** 轻点屏幕中央唤出控制栏的相对坐标比例 */
    const val PLAYER_CENTER_X_RATIO = 0.50f
    const val PLAYER_CENTER_Y_RATIO = 0.50f

    /** 横屏播放页安全唤出控制栏的中上方空白区坐标比例（避开底部控制条与左侧悬浮窗） */
    const val PLAYER_SAFE_WAKE_X_RATIO = 0.50f
    const val PLAYER_SAFE_WAKE_Y_RATIO = 0.35f

    /** 唤出控制栏最小冷却间隔（毫秒），防止误触发播放器双击暂停 */
    const val PLAYER_WAKE_TAP_COOLDOWN_MS = 3_000L

    /** 停滞自救时若找不到带文字的播放按钮，兜底点击左下角播放/暂停区域的相对坐标比例 */
    const val PLAYER_BOTTOM_LEFT_PLAY_X_RATIO = 0.06f
    const val PLAYER_BOTTOM_LEFT_PLAY_Y_RATIO = 0.91f

    /** 左上角返回按钮的相对坐标兜底（仅当无法找到返回节点且需要点击时使用） */
    const val PLAYER_BACK_FALLBACK_X_RATIO = 0.05f
    const val PLAYER_BACK_FALLBACK_Y_RATIO = 0.08f

    /** 视频播放期间静默扫描弹窗题目的周期（毫秒） */
    const val POPUP_SCAN_INTERVAL_MS = 25_000L

    /** 视频播放期间静默扫描加载失败弹窗与视频内弹题的周期（毫秒） */
    const val LOAD_FAIL_SCAN_INTERVAL_MS = 5_000L

    /** 播放期间定时随机进度校验的间隔范围（秒） */
    const val VIDEO_VERIFY_INTERVAL_MIN_SEC = 45
    const val VIDEO_VERIFY_INTERVAL_MAX_SEC = 75

    /** 结尾二次确认：达到总时长 95% 或剩余不足 5 秒即视为播完 */
    const val VIDEO_FINISH_PROGRESS_RATIO = 0.95
    const val VIDEO_FINISH_REMAINING_THRESHOLD_SEC = 5

    /** 结尾未满动态续播附加秒数与最大续播次数 */
    const val VIDEO_END_EXTEND_EXTRA_SEC = 10
    const val VIDEO_MAX_END_EXTENSIONS = 3

    /** 进度停滞连续次数阈值与单章节停滞重进上限 */
    const val VIDEO_STALL_REENTRY_THRESHOLD = 2
    const val VIDEO_MAX_STALL_REENTRIES = 3

    /** 前台包名白名单拦截后每 2 秒静默轮询一次 */
    const val FOREGROUND_POLL_INTERVAL_MS = 2_000L

    /** 手势完成后恢复悬浮窗可触摸状态的延迟（毫秒） */
    const val OVERLAY_TOUCH_RESTORE_DELAY_MS = 150L

    /** 点击「重试」后等待切换线路并重新缓冲的随机时长范围（毫秒） */
    const val VIDEO_RETRY_BUFFER_MIN_MS = 4_000L
    const val VIDEO_RETRY_BUFFER_MAX_MS = 5_000L

    /** 单节连续重试次数上限（达到后退回详情页重进） */
    const val VIDEO_MAX_CONSECUTIVE_RETRIES = 5

    /** 退回章节详情页后等待多久再重新点进视频（毫秒） */
    const val VIDEO_REENTER_WAIT_MS = 5_000L

    // ================= 章节目录页 (IN_CATALOG) =================
    /** 目录页辅助识别关键词 */
    val CATALOG_PAGE_HINT_KEYWORDS = listOf(
        "章节",
        "目录",
        "课程章节",
        "任务"
    )

    /** 目录列表容器 viewId（第二阶段补充） */
    val CATALOG_LIST_VIEW_IDS = listOf<String>()

    /** 目录章节行容器 viewId（第二阶段补充） */
    val CATALOG_ITEM_VIEW_IDS = listOf<String>()

    /** 目录任务点角标（橙色数字圆点 / 绿色对勾）viewId（第二阶段补充） */
    val CATALOG_TASK_BADGE_VIEW_IDS = listOf<String>()

    /** 匹配目录行内未完成任务数角标（如 "1"、"2"） */
    val CATALOG_UNFINISHED_COUNT_REGEX = Regex("""^[1-9]\d?$""")

    /** 目录页向上滚动（查看下方章节）的滑动起止比例 */
    const val CATALOG_SCROLL_X_RATIO = 0.50f
    const val CATALOG_SCROLL_START_Y_RATIO = 0.78f
    const val CATALOG_SCROLL_END_Y_RATIO = 0.26f

    /** 目录行内兜底取色区域（在行左右边缘扫描橙色圆点时的相对宽度比例） */
    const val CATALOG_ROW_BADGE_RIGHT_RATIO_START = 0.80f
    const val CATALOG_ROW_BADGE_RIGHT_RATIO_END = 0.96f
    const val CATALOG_ROW_BADGE_LEFT_RATIO_START = 0.03f
    const val CATALOG_ROW_BADGE_LEFT_RATIO_END = 0.16f

    // ================= 拟人化手势与延迟参数 =================
    const val CLICK_JITTER_PX = 10
    const val CLICK_PRESS_MIN_MS = 60L
    const val CLICK_PRESS_MAX_MS = 140L
    const val ACTION_DELAY_MIN_MS = 2_000L
    const val ACTION_DELAY_MAX_MS = 5_000L
    const val SWIPE_DURATION_MIN_MS = 420L
    const val SWIPE_DURATION_MAX_MS = 680L

    // ================= 任务点颜色识别 HSV 阈值 =================
    object ColorThresholds {
        /** 过滤白/灰/黑背景像素的最小饱和度与明度 */
        const val MIN_CHROMA_SATURATION = 0.25f
        const val MIN_CHROMA_VALUE = 0.28f

        /** 判定为橙色/绿色所需匹配的最小彩色像素占比与最少像素数 */
        const val MIN_MATCH_PIXEL_RATIO = 0.06f
        const val MIN_MATCH_PIXEL_COUNT = 8

        /** 橙色（未完成任务点）HSV 范围：Hue 12°~52° */
        const val ORANGE_HUE_MIN = 12f
        const val ORANGE_HUE_MAX = 52f
        const val ORANGE_SAT_MIN = 0.35f
        const val ORANGE_VAL_MIN = 0.45f

        /** 绿色（已完成任务点）HSV 范围：Hue 75°~168° */
        const val GREEN_HUE_MIN = 75f
        const val GREEN_HUE_MAX = 168f
        const val GREEN_SAT_MIN = 0.25f
        const val GREEN_VAL_MIN = 0.30f
    }
}
