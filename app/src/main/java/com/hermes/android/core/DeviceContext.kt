package com.hermes.android.core

import android.content.Context
import android.os.Build
import android.view.WindowManager
import java.util.Locale

/**
 * Application context for facts the gateway cannot see: the device the user is
 * actually holding. Set once in [com.hermes.android.HermesApp.onCreate] so no
 * Context has to be threaded through every ViewModel.
 */
object AppCtx {
    private var application: Context? = null

    fun init(context: Context) {
        application = context.applicationContext
    }

    fun require(): Context = application
        ?: error("AppCtx used before HermesApp.onCreate")
}

/**
 * Client identity injected into the conversation.
 *
 * Same contract as the LAN web client: one full block at `session.create`
 * (hidden from the transcript) plus a short per-turn tag, so a long or
 * compressed conversation still knows which device it is talking to. The tag
 * travels in the outgoing text and is stripped before anything is painted.
 */
object DeviceContext {
    private const val OPEN = "<<lanchat-ctx>>"
    private const val CLOSE = "<</lanchat-ctx>>"

    private fun windowPx(): Pair<Int, Int> {
        val wm = AppCtx.require().getSystemService(WindowManager::class.java)
        val bounds = wm.currentWindowMetrics.bounds
        return bounds.width() to bounds.height()
    }

    private fun metrics(): String {
        val ctx = AppCtx.require()
        val dm = ctx.resources.displayMetrics
        val (w, h) = windowPx()
        val wDp = (w / dm.density).toInt()
        val hDp = (h / dm.density).toInt()
        return "${w}×${h} px · ${wDp}×${hDp} dp · density ${dm.density} · 字体缩放 ${dm.scaledDensity / dm.density}"
    }

    private fun device(): String {
        val maker = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        return "$maker ${Build.MODEL} (${Build.DEVICE})"
    }

    /** Full block seeded once per new session; model-visible, never painted. */
    fun seed(): String = buildString {
        appendLine("[lan-chat 客户端上下文｜App 自动注入，非用户发言]")
        appendLine("入口: Hermes Android 原生客户端（直连网关）")
        appendLine("系统: Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
        appendLine("设备: ${device()}")
        appendLine("屏幕: ${metrics()}")
        appendLine("语言: ${Locale.getDefault().toLanguageTag()}")
        appendLine("渲染: Markdown（代码块、表格、标题、列表、引用、链接）；不支持内联 SVG / canvas 图表 / 图片内嵌")
        appendLine("约定: 需要图示时用 Markdown 表格或分步文字，不要输出 \u0060\u0060\u0060svg / \u0060\u0060\u0060chart（本入口不渲染）；MEDIA 路径只会按文本显示")
    }.trim()

    /** One-line reminder carried by every outgoing message. */
    fun turnTag(): String {
        val dm = AppCtx.require().resources.displayMetrics
        val (w, _) = windowPx()
        val wDp = (w / dm.density).toInt()
        return "Android ${Build.VERSION.RELEASE} · ${Build.MODEL} · ${wDp}dp@${dm.density} · 富文本:md"
    }

    fun withTag(text: String): String =
        if (text.isBlank()) text else "$text\n$OPEN${turnTag()}$CLOSE"

    /** Removes the per-turn tag from text that came back in a transcript. */
    fun strip(text: String): String {
        val at = text.indexOf(OPEN)
        if (at < 0) return text
        val end = text.indexOf(CLOSE, at)
        val tail = if (end < 0) "" else text.substring(end + CLOSE.length)
        return (text.substring(0, at).trimEnd() + tail).trim()
    }
}
