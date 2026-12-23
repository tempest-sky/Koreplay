package com.github.tvbox.osc.mobile

import android.util.Base64
import coil3.intercept.Interceptor
import coil3.request.ImageResult
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 支持封面直接返回 base64 图片的站源。
 *
 * 有些源的 vod_pic 不是图片链接，而是一串 base64 文本，或者
 * `data:image/jpeg;base64,...` 这种 data URI。Coil 没有 data URI 的
 * fetcher，这类封面会全部加载失败（列表、详情、搜索里都是黑图）。
 *
 * 这里在请求发出前把这类数据解码成图片字节再交给 Coil，之后和网络
 * 图片走同一套降采样与内存/磁盘缓存。普通 http(s) 地址原样放行，
 * 不受影响。解码放在后台线程，并给大小设上限，避免个别源返回
 * 超大原图时一页几十张全解码进内存。
 */
internal object Base64ImageInterceptor : Interceptor {

    /** base64 文本长度上限，约对应 3MB 图片；超过直接放弃，显示占位图 */
    private const val MAX_ENCODED_LENGTH = 4_200_000

    /** 纯 base64 图片的常见文件头前缀（JPEG/PNG/GIF/WebP/BMP） */
    private val imagePrefixes = listOf("/9j/", "iVBORw0KGgo", "R0lGOD", "UklGR", "Qk")

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val raw = request.data as? String ?: return chain.proceed()
        val encoded = extractBase64(raw) ?: return chain.proceed()
        if (encoded.length > MAX_ENCODED_LENGTH) return chain.proceed()

        val bytes = withContext(Dispatchers.Default) {
            runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
        } ?: return chain.proceed()
        if (bytes.isEmpty()) return chain.proceed()

        // 缓存键用内容哈希，别把整串 base64 当键
        val key = "base64:" + MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
        return chain.withRequest(
            request.newBuilder()
                .data(bytes)
                .memoryCacheKey(key)
                .diskCacheKey(key)
                .build(),
        ).proceed()
    }

    /** 是 data URI 或纯 base64 图片时返回待解码文本，否则返回 null */
    private fun extractBase64(raw: String): String? {
        val text = raw.trim()
        if (text.startsWith("data:", ignoreCase = true)) {
            val marker = ";base64,"
            val index = text.indexOf(marker, ignoreCase = true)
            if (index < 0) return null
            return text.substring(index + marker.length).takeIf { it.isNotEmpty() }
        }
        // 纯 base64：不带协议头、以图片文件头开头、字符集合法
        if (text.length < 100) return null
        if (imagePrefixes.none { text.startsWith(it) }) return null
        if (!text.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' || it == '\n' || it == '\r' }) {
            return null
        }
        return text
    }
}
