package dev.openvm.app.engine

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * Serves the web app (webui + engine bundle + unkernel wasm + distro image) from
 * APK assets under https://appassets.androidplatform.net/assets/... so the engine
 * runs on a real https origin.
 *
 * Implementation notes for androidx.webkit 1.12.1 (this project's pin):
 *  - [WebViewAssetLoader.PathHandler] is String-based (`handle(path)`), so the
 *    loader itself cannot see HTTP headers. HTTP **Range** requests (mandatory:
 *    unkernel's disk reader opens the distro image with `Range` and hard-fails on
 *    a non-206 response) are therefore handled HERE, in the WebViewClient entry
 *    point, before delegating to the standard [AssetsPathHandler].
 *  - Exact MIME types are enforced (.wasm -> application/wasm for streaming wasm
 *    compile, .erofs -> application/octet-stream, .mjs -> text/javascript,
 *    .json -> application/json, .html/.css/.js text types); everything else falls
 *    back to the loader (which consults the system MIME map).
 *
 * Range support reads through AssetFileDescriptor, which only works for
 * uncompressed (STORED) APK entries: the app build must keep `erofs` and `wasm`
 * out of compression (androidResources { noCompress += listOf("erofs", "wasm") }).
 */
class WebAppHost(context: Context) {

    companion object {
        const val DOMAIN = "appassets.androidplatform.net"
        const val PREFIX = "/assets/"
        const val WEBAPP_ASSET_ROOT = "webapp"

        private val MIME_OVERRIDES = mapOf(
            "wasm" to "application/wasm",
            "erofs" to "application/octet-stream",
            "mjs" to "text/javascript",
            "js" to "text/javascript",
            "json" to "application/json",
            "html" to "text/html",
            "css" to "text/css",
            "svg" to "image/svg+xml",
            "png" to "image/png",
            "woff2" to "font/woff2",
        )
    }

    private val assets = context.applicationContext.assets
    private val defaultMimeMap = android.webkit.MimeTypeMap.getSingleton()

    private val loader: WebViewAssetLoader = WebViewAssetLoader.Builder()
        .setDomain(DOMAIN)
        .addPathHandler(PREFIX, WebViewAssetLoader.AssetsPathHandler(context))
        .build()

    /** Entry point for WebViewClient.shouldInterceptRequest. */
    fun handle(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url
        if (url.host == DOMAIN && (url.path?.startsWith(PREFIX) == true)) {
            val assetPath = sanitize(url.path ?: return delegate(url))
            if (assetPath != null) {
                // Range requests (the distro image) are served here: the String-based
                // PathHandler API cannot read the Range header itself.
                val range = parseRange(request.getRequestHeaders()?.get("Range"))
                if (range != null) {
                    val ranged = serveRange("$WEBAPP_ASSET_ROOT/$assetPath", mimeFor(assetPath), range.first, range.second)
                    if (ranged != null) return ranged
                }
                if (mimeFor(assetPath) != null) {
                    return serveFull("$WEBAPP_ASSET_ROOT/$assetPath", mimeFor(assetPath))
                }
            }
        }
        return delegate(url)
    }

    private fun delegate(url: Uri): WebResourceResponse? = loader.shouldInterceptRequest(url)

    /** Strips the prefix and rejects path traversal; null when not servable here. */
    private fun sanitize(urlPath: String): String? {
        if (!urlPath.startsWith(PREFIX)) return null
        var assetPath = urlPath.removePrefix(PREFIX)
        if (assetPath.contains("..")) return null
        if (assetPath.isEmpty() || assetPath.endsWith("/")) assetPath += "index.html"
        return assetPath
    }

    /** Extension-based MIME with explicit overrides; null lets the loader decide. */
    private fun mimeFor(assetPath: String): String? {
        val ext = assetPath.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        MIME_OVERRIDES[ext]?.let { return it }
        return null
    }

    /** Returns (start, endInclusive) or null when the header is absent/unsupported. */
    private fun parseRange(header: String?): Pair<Long, Long>? {
        if (header == null) return null
        if (!header.startsWith("bytes=") || header.contains(",")) return null
        val spec = header.removePrefix("bytes=").trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startText = spec.substring(0, dash).trim()
        val endText = spec.substring(dash + 1).trim()
        return try {
            when {
                startText.isEmpty() -> null // suffix ranges: serve whole file instead
                endText.isEmpty() -> Pair(startText.toLong(), -1L)
                else -> Pair(startText.toLong(), endText.toLong())
            }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun serveRange(assetPath: String, mime: String?, start: Long, endInclusive: Long): WebResourceResponse? {
        val afd = try {
            assets.openFd(assetPath)
        } catch (_: FileNotFoundException) {
            // Compressed APK entry (no file descriptor): fall back to a
            // stream-based partial response so Range still works, just slower.
            return serveRangeFromStream(assetPath, mime, start, endInclusive)
        }
        val total = afd.declaredLength
        if (start < 0 || start >= total) {
            try {
                afd.close()
            } catch (_: IOException) {
            }
            return errorResponse(416, "Requested Range Not Satisfiable")
        }
        val end = if (endInclusive < 0 || endInclusive >= total) total - 1 else endInclusive
        val count = end - start + 1
        val stream: InputStream = try {
            val fis = FileInputStream(afd.fileDescriptor)
            val position = afd.startOffset + start
            var skipped = 0L
            while (skipped < position) {
                val s = fis.skip(position - skipped)
                if (s <= 0) throw IOException("cannot seek asset")
                skipped += s
            }
            LimitedStream(fis, count)
        } catch (_: IOException) {
            try {
                afd.close()
            } catch (_: IOException) {
            }
            return null
        }
        val headers = mapOf(
            "Content-Range" to "bytes $start-$end/$total",
            "Accept-Ranges" to "bytes",
        )
        return WebResourceResponse(mime ?: "application/octet-stream", null, 206, "Partial Content", headers, ClosingAwareStream(stream, afd))
    }

    /**
     * Range fallback for entries stored compressed in the APK (openFd fails):
     * reads the whole asset as a stream, serves the requested byte window from
     * memory. Slower, but unkernel still gets its 206 + Content-Range and boots.
     */
    private fun serveRangeFromStream(
        assetPath: String,
        mime: String?,
        start: Long,
        endInclusive: Long,
    ): WebResourceResponse? {
        val bytes = try {
            assets.open(assetPath, android.content.res.AssetManager.ACCESS_STREAMING).use { it.readBytes() }
        } catch (_: IOException) {
            return null
        }
        val total = bytes.size.toLong()
        if (start < 0 || start >= total) return errorResponse(416, "Requested Range Not Satisfiable")
        val end = if (endInclusive < 0 || endInclusive >= total) total - 1 else endInclusive
        val count = (end - start + 1).toInt()
        val window = bytes.copyOfRange(start.toInt(), start.toInt() + count)
        val headers = mapOf(
            "Content-Range" to "bytes $start-$end/$total",
            "Accept-Ranges" to "bytes",
        )
        return WebResourceResponse(
            mime ?: "application/octet-stream",
            null,
            206,
            "Partial Content",
            headers,
            ByteArrayInputStream(window),
        )
    }

    private fun serveFull(assetPath: String, mime: String?): WebResourceResponse {
        val stream = assets.open(assetPath, android.content.res.AssetManager.ACCESS_STREAMING)
        val headers = mapOf("Accept-Ranges" to "bytes")
        return WebResourceResponse(mime ?: "application/octet-stream", null, 200, "OK", headers, stream)
    }

    private fun errorResponse(code: Int, reason: String): WebResourceResponse =
        WebResourceResponse(
            "text/plain", null, code, reason,
            mapOf("Content-Type" to "text/plain"),
            ByteArrayInputStream(reason.toByteArray(StandardCharsets.US_ASCII)),
        )

    /** Caps reads at `remaining` bytes and closes the shared AssetFileDescriptor at EOF. */
    private class LimitedStream(private val inner: FileInputStream, private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = inner.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = inner.read(buffer, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun close() {
            inner.close()
        }
    }

    /** Wraps a stream so closing it also closes the shared AssetFileDescriptor. */
    private class ClosingAwareStream(
        private val inner: InputStream,
        private val descriptor: android.content.res.AssetFileDescriptor,
    ) : InputStream() {
        override fun read(): Int = inner.read()

        override fun read(buffer: ByteArray, off: Int, len: Int): Int = inner.read(buffer, off, len)

        override fun available(): Int = inner.available()

        override fun close() {
            try {
                inner.close()
            } finally {
                try {
                    descriptor.close()
                } catch (_: IOException) {
                }
            }
        }
    }
}
