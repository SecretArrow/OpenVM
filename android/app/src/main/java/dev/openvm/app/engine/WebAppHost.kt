package dev.openvm.app.engine

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import android.webkit.MimeTypeMap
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
 * Wraps the asset handler with two fixes WebViewAssetLoader does not provide:
 *  - exact MIME types: .wasm -> application/wasm (required for streaming wasm
 *    compile), .erofs -> application/octet-stream, .mjs -> text/javascript
 *    (module scripts refuse text/plain), falling back to the system map;
 *  - HTTP Range requests (206): unkernel's HttpBase disk reader opens the distro
 *    image with `Range: bytes=0-...` and hard-fails on a non-206 response, so
 *    byte ranges are mandatory for distro/openvm-distro.erofs.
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
    private val defaultMimeMap = MimeTypeMap.getSingleton()

    private val delegateHandler = WebViewAssetLoader.AssetsPathHandler(context)

    private val loader: WebViewAssetLoader = WebViewAssetLoader.Builder()
        .setDomain(DOMAIN)
        .addPathHandler(PREFIX, object : WebViewAssetLoader.PathHandler {
            override fun handle(request: WebResourceRequest): WebResourceResponse? {
                return handleAssetRequest(request)
            }
        })
        .build()

    /** Entry point for WebViewClient.shouldInterceptRequest. */
    fun handle(request: WebResourceRequest): WebResourceResponse? = loader.shouldInterceptRequest(request.url)

    private fun handleAssetRequest(request: WebResourceRequest): WebResourceResponse? {
        val urlPath = request.url.path ?: return null
        if (!urlPath.startsWith(PREFIX)) return null
        var assetPath = urlPath.removePrefix(PREFIX)
        if (assetPath.contains("..")) return null
        if (assetPath.isEmpty() || assetPath.endsWith("/")) assetPath += "index.html"
        val fullAssetPath = "$WEBAPP_ASSET_ROOT/$assetPath"
        val mime = mimeFor(assetPath) ?: return null

        val range = parseRange(request.getRequestHeaders()?.get("Range"))
        if (range != null) {
            val ranged = serveRange(fullAssetPath, mime, range.first, range.second)
            if (ranged != null) return ranged
        }
        return serveFull(fullAssetPath, mime)
    }

    private fun mimeFor(assetPath: String): String? {
        val ext = assetPath.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        MIME_OVERRIDES[ext]?.let { return it }
        return defaultMimeMap.getMimeTypeFromExtension(ext) ?: "application/octet-stream"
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

    private fun serveRange(assetPath: String, mime: String, start: Long, endInclusive: Long): WebResourceResponse? {
        val afd = try {
            assets.openFd(assetPath)
        } catch (_: FileNotFoundException) {
            return null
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
        return WebResourceResponse(mime, null, 206, "Partial Content", headers, ClosingAwareStream(stream, afd))
    }

    private fun serveFull(assetPath: String, mime: String): WebResourceResponse {
        val stream = assets.open(assetPath, android.content.res.AssetManager.ACCESS_STREAMING)
        val headers = mapOf("Accept-Ranges" to "bytes")
        return WebResourceResponse(mime, null, 200, "OK", headers, stream)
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
