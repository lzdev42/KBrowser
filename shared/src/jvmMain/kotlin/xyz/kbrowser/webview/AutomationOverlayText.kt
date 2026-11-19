package xyz.kbrowser.webview

/** Text supplied by the host for the desktop OSR automation overlay. */
data class AutomationOverlayText(
    val status: String = "自动化中",
    val stop: String = "停止任务",
    val takeover: String = "接管控制",
    val stopping: String = "正在停止…",
    val takingOver: String = "正在接管…",
    val stopFailed: String = "停止失败，重试",
    val takeoverFailed: String = "接管失败，重试",
    val stopUnavailable: String = "调用方未配置停止任务回调"
)
