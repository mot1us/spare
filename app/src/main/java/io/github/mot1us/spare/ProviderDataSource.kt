package io.github.mot1us.spare

import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.SocketTimeoutException
import java.util.zip.GZIPInputStream

/** The server sent the wrong part of a file on a seek or reconnect. */
internal class RangeIgnored : IOException("Server ignored the requested byte range")

// Allow short probes of non-seekable files, including a TS duration check near the end.
private const val MAX_MANUAL_SKIP = 32L * 1024 * 1024

/**
 * Applies source consent to every segment, key, subtitle, and manifest request. With [rememberRedirects] (a media server's
 * title), where its link led is reused for the title's later requests (the header, the index, each seek), so the server is
 * not asked to find the file again every time; if that address stops working, the server's link is asked once more.
 */
@UnstableApi
class ProviderDataSource(private val allowHttp: () -> Boolean, private val rememberRedirects: () -> Boolean = { false }) : BaseDataSource(true) {
    @Volatile private var connection: HttpURLConnection? = null
    private var input: InputStream? = null
    private var opened = false
    private var remaining = C.LENGTH_UNSET.toLong()
    private var destination: Uri? = null
    private var redirectedLink: String? = null
    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val original = dataSpec.uri.toString(); val remember = rememberRedirects()
        if (remember) Destinations.get(original)?.let { known ->
            try { return connect(dataSpec, original, known, remember) }
            catch (failed: IOException) {
                // A socket timeout is an InterruptedIOException too. Only cancellation should stop resolution.
                if (Thread.currentThread().isInterrupted ||
                    failed is java.io.InterruptedIOException && failed !is SocketTimeoutException) throw failed
                Destinations.forget(original, known)
            }
        }
        try {
            return connect(dataSpec, original, original, remember)
        } catch (ignored: RangeIgnored) {
            // A playlist may redirect to a different host next time. Give the original GET one fresh
            // resolution while Media3 still has its buffer. Server titles have their own fallback above.
            if (remember || dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET || Thread.currentThread().isInterrupted) throw ignored
            return connect(dataSpec, original, original, remember)
        }
    }
    private fun connect(dataSpec: DataSpec, original: String, start: String, remember: Boolean): Long {
        val consent = allowHttp(); var target = start
        val visited = hashSetOf<String>()
        var headers = if (Redirects.sameOrigin(original, start)) dataSpec.httpRequestHeaders else dataSpec.httpRequestHeaders.filterKeys { !it.equals("Authorization", true) && !it.equals("Cookie", true) }
        try {
            repeat(8) {
                Redirects.requireAllowed(target, consent)
                if (!visited.add(target)) throw java.net.ProtocolException("Redirect loop")
                val client = URI(target).toURL().openConnection() as HttpURLConnection
                connection = client; client.instanceFollowRedirects = false; client.connectTimeout = 12000; client.readTimeout = 15000
                client.requestMethod = DataSpec.getStringForHttpMethod(dataSpec.httpMethod)
                headers.forEach { (name, value) -> client.setRequestProperty(name, value) }
                Network.userAgentFor(target)?.let { client.setRequestProperty("User-Agent", it) }; client.setRequestProperty("Accept-Encoding", "identity")
                if (dataSpec.position > 0 || dataSpec.length != C.LENGTH_UNSET.toLong()) {
                    val end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) "" else (dataSpec.position + dataSpec.length - 1).toString()
                    client.setRequestProperty("Range", "bytes=${dataSpec.position}-$end")
                }
                dataSpec.httpBody?.let { body -> client.doOutput = true; client.outputStream.use { it.write(body) } }
                val code = client.responseCode
                if (code in setOf(300, 301, 302, 303, 307, 308)) {
                    val next = Redirects.next(target, client.getHeaderField("Location"), consent)
                    if (!Redirects.sameOrigin(target, next)) headers = headers.filterKeys { !it.equals("Authorization", true) && !it.equals("Cookie", true) }
                    client.disconnect(); connection = null; target = next
                } else {
                    if (code !in 200..299) throw HttpDataSource.InvalidResponseCodeException(code, client.responseMessage, null, responseHeaders(client), dataSpec, byteArrayOf())
                    // Check headers before touching the body. A full reply to a distant request can
                    // otherwise spend minutes downloading the already watched part of a movie.
                    val range = client.getHeaderField("Content-Range")
                    if (code == 200 && dataSpec.position > MAX_MANUAL_SKIP ||
                        code == 206 && range != null && range.substringBefore('-').substringAfterLast(' ').toLongOrNull() != dataSpec.position) {
                        Traffic.rangeIgnored()
                        throw RangeIgnored()
                    }
                    destination = target.toUri()
                    // The whole file's size ("bytes 0-99/12345" or the full length), for the report's "title needs" rate.
                    (range?.substringAfterLast('/')?.trim()?.toLongOrNull()
                        ?: client.contentLengthLong.takeIf { code == 200 && dataSpec.position == 0L })?.let { if (it > 0) Traffic.titleSize(it) }
                    input = client.inputStream.let { if (client.contentEncoding.equals("gzip", true)) GZIPInputStream(it) else it }
                    remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else if (client.contentEncoding.equals("gzip", true)) C.LENGTH_UNSET.toLong() else client.contentLengthLong
                    opened = true; transferStarted(dataSpec)
                    if (code == 200 && dataSpec.position > 0) {
                        val buffer = ByteArray(8192); var skip = dataSpec.position
                        while (skip > 0) {
                            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                            val n = input!!.read(buffer, 0, minOf(buffer.size.toLong(), skip).toInt()); if (n < 0) throw EOFException()
                            skip -= n
                            bytesTransferred(n)
                            Traffic.skipped(n)
                        }
                        if (dataSpec.length == C.LENGTH_UNSET.toLong() && remaining >= 0) remaining = (remaining - dataSpec.position).coerceAtLeast(0)
                    }
                    if (remember && target != original) {
                        Destinations.put(original, target)
                        redirectedLink = original
                    }
                    return remaining
                }
            }
            throw java.net.ProtocolException("Too many redirects")
        } catch (error: Exception) { close(); throw if (error is IOException) error else IOException(error) }
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val amount = if (remaining < 0) length else minOf(length.toLong(), remaining).toInt()
        val read = try {
            val count = input?.read(buffer, offset, amount) ?: C.RESULT_END_OF_INPUT
            if (count < 0 && remaining > 0) throw EOFException()
            count
        } catch (failure: IOException) {
            redirectedLink?.let { Destinations.forget(it, destination.toString()) }
            throw failure
        }
        if (read > 0) { if (remaining > 0) remaining -= read; bytesTransferred(read) }
        return read
    }
    override fun getUri(): Uri? = destination
    override fun getResponseHeaders(): Map<String, List<String>> = connection?.let(::responseHeaders).orEmpty()
    override fun close() {
        try { input?.close() } finally {
            input = null
            connection?.disconnect()
            connection = null
            destination = null
            redirectedLink = null
            if (opened) { opened = false; transferEnded() }
        }
    }
    private fun responseHeaders(client: HttpURLConnection) = client.headerFields.entries.filter { it.key != null }.associate { it.key!! to it.value.orEmpty() }
}

/** Where a media server's links led recently (see [ProviderDataSource]); a few titles, for half an hour. */
internal object Destinations {
    private const val KEPT_MS = 30 * 60000L
    private val known = LinkedHashMap<String, Pair<String, Long>>()
    @Synchronized fun get(link: String, now: Long = android.os.SystemClock.elapsedRealtime()): String? =
        known[link]?.takeIf { now - it.second < KEPT_MS }?.first ?: run { known.remove(link); null }
    @Synchronized fun put(link: String, target: String, now: Long = android.os.SystemClock.elapsedRealtime()) {
        known.remove(link); known[link] = target to now
        while (known.size > 8) known.remove(known.keys.first())
    }
    @Synchronized fun forget(link: String, target: String? = null) {
        if (target == null || known[link]?.first == target) known.remove(link)
    }
}

object Redirects {
    fun requireAllowed(url: String, http: Boolean) {
        if (!Network.allowed(url, http)) throw IOException(SourceFailure(if (runCatching { URI(url).scheme.equals("http", true) }.getOrDefault(false) && !http) SourceProblem.HTTP_REQUIRED else SourceProblem.ADDRESS))
    }
    fun next(current: String, location: String?, http: Boolean): String {
        if (location.isNullOrBlank() || location.length > 16384 || location.any { it.isISOControl() }) throw java.net.ProtocolException("Missing or invalid redirect location")
        val next = runCatching { URI(current).resolve(location.trim().replace(" ", "%20")).toString() }.getOrElse { throw java.net.ProtocolException("Invalid redirect") }
        requireAllowed(next, http); return next
    }
    fun sameOrigin(a: String, b: String): Boolean = runCatching { val x = URI(a); val y = URI(b); x.scheme.equals(y.scheme, true) && x.host.equals(y.host, true) && x.port == y.port }.getOrDefault(false)
}
