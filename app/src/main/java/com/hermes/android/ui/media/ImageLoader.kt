package com.hermes.android.ui.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * 聊天图片的轻量加载器 —— 不引 Coil/Glide，只覆盖气泡里的缩略图预览。
 *
 * 输入四种来源：`data:` / 裸 base64（本机发出的图片）、`content://`、
 * `file://`、`http(s)`（模型回复里的图片链接）。解码统一按目标宽度降采样，
 * 避免一张 4000px 原图直接吃掉几十 MB 堆。
 */
object ChatImageLoader {
    /** 单张图读进内存的硬上限，超过直接放弃（聊天里不该出现这种图）。 */
    private const val MAX_SOURCE_BYTES = 24 * 1024 * 1024
    /** 解码后的目标宽度：够清晰，又不会把堆撑爆。 */
    private const val TARGET_WIDTH = 1280

    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** 失败一次就不再重试，避免滚动时反复打同一张坏图。 */
    private val failed = ConcurrentHashMap<String, Boolean>()

    suspend fun load(context: Context, source: String): Bitmap? = withContext(Dispatchers.IO) {
        cache.get(source)?.let { return@withContext it }
        if (failed.containsKey(source)) return@withContext null
        val bytes = runCatching { readBytes(context, source) }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            failed[source] = true
            return@withContext null
        }
        val bitmap = runCatching { decode(bytes) }.getOrNull()
        if (bitmap == null) failed[source] = true else cache.put(source, bitmap)
        bitmap
    }

    private fun readBytes(context: Context, source: String): ByteArray = when {
        source.startsWith("data:") -> decodeBase64(source.substringAfter("base64,", ""))
        source.startsWith("http://") || source.startsWith("https://") -> download(source)
        else -> context.contentResolver.openInputStream(Uri.parse(source))?.use { input ->
            input.readBytes().takeIf { it.size <= MAX_SOURCE_BYTES }
        } ?: ByteArray(0)
    }

    private fun decodeBase64(raw: String): ByteArray {
        val cleaned = raw.filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) return ByteArray(0)
        return runCatching { android.util.Base64.decode(cleaned, android.util.Base64.DEFAULT) }
            .getOrElse { ByteArray(0) }
    }

    private fun download(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Accept", "image/*")
        return try {
            if (conn.responseCode !in 200..299) return ByteArray(0)
            conn.inputStream.use { input ->
                val buffer = ByteArray(8 * 1024)
                var total = 0
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val n = input.read(buffer)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_SOURCE_BYTES) return ByteArray(0)
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= TARGET_WIDTH) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        if (decoded.width <= TARGET_WIDTH) return decoded

        // inSampleSize 只保证不小于目标，最后再来一次精确缩放。
        val scaled = Bitmap.createScaledBitmap(
            decoded,
            TARGET_WIDTH,
            (decoded.height * (TARGET_WIDTH.toFloat() / decoded.width)).toInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }
}

/**
 * 气泡里的图片。按图片比例定高，失败时给出明确提示而不是留一片空白。
 * [onClick] 非空时点击可看大图。
 */
@Composable
fun ChatImage(
    source: String?,
    modifier: Modifier = Modifier,
    corner: Dp = 12.dp,
    onClick: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    var bitmap by remember(source) { mutableStateOf<Bitmap?>(null) }
    var loading by remember(source) { mutableStateOf(true) }

    LaunchedEffect(source) {
        if (source.isNullOrBlank()) {
            loading = false
            return@LaunchedEffect
        }
        bitmap = ChatImageLoader.load(context, source)
        loading = false
    }

    val ratio = bitmap?.let { it.width.toFloat() / it.height.toFloat() }
    val shape = RoundedCornerShape(corner)

    Box(
        modifier
            .fillMaxWidth()
            .then(
                if (ratio != null && ratio > 0f) {
                    Modifier.aspectRatio(ratio.coerceIn(0.45f, 2.2f))
                } else {
                    Modifier.height(160.dp)
                },
            )
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = bitmap
        when {
            bmp != null -> Image(
                bmp.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
            loading -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else -> Text(
                if (source.isNullOrBlank()) "图片" else "图片加载失败",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 文件卡片上的体积文案。 */
fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> ""
    bytes < 1024 -> "${bytes} B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    bytes < 1024L * 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
    else -> String.format(java.util.Locale.US, "%.1f GB", bytes / 1024.0 / 1024.0 / 1024.0)
}
