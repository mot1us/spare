package io.github.mot1us.spare

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Loopback HTTP only. Ignored long requests send headers without a body: trying to skip would hit EOF. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class ProviderRangeTest {
    private val offset = 40L * 1024 * 1024
    private val whole = "200 OK\r\nContent-Length: ${offset + 1}\r\n\r\n"
    private fun partial(start: Long) =
        "206 Partial Content\r\nContent-Range: bytes $start-$start/${offset + 1}\r\nContent-Length: 1\r\n\r\nB"

    @Test fun providerResumesAtTheRequestedByteIncludingAfterOneBadReply() {
        checkRange(listOf(partial(offset)))
        checkRange(listOf(whole, partial(offset)))
        checkRange(listOf(partial(0), partial(offset)))
    }

    @Test fun providerAndServerRejectWrongRangesBeforeReadingTheBody() {
        checkRange(listOf(whole, whole), rejected = true)
        checkRange(listOf(partial(0), partial(0)), rejected = true)
        checkRange(listOf(whole), serverTitle = true, rejected = true)
    }

    @Test fun shortNonRangeProbeCountsSkippedBytesAndBalancesTransfers() {
        checkRange(listOf("200 OK\r\nContent-Length: 6\r\n\r\n1234BC"), position = 4L, expectedBytes = 5)
    }

    private fun checkRange(replies: List<String>, position: Long = offset, serverTitle: Boolean = false,
                           rejected: Boolean = false, expectedBytes: Int = if (rejected) 0 else 1) {
        ServerSocket(0, 3, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val worker = FutureTask {
                replies.map { reply ->
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val headers = socket.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
                        socket.getOutputStream().write("HTTP/1.1 $reply".toByteArray())
                        headers.single { it.startsWith("Range:", true) }.substringAfter(':').trim()
                    }
                }
            }
            Thread(worker, "fixture-range").apply { isDaemon = true; start() }
            val source = ProviderDataSource({ true }, { serverTitle })
            var bytes = 0; var starts = 0; var ends = 0
            source.addTransferListener(object : TransferListener {
                override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { starts++ }
                override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { ends++ }
                override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                    assertEquals(ends + 1, starts)
                    bytes += bytesTransferred
                }
            })
            val request = DataSpec.Builder().setUri("http://127.0.0.1:${server.localPort}/movie")
                .setPosition(position).setLength(1).build()
            try {
                if (rejected) {
                    val failure = runCatching { source.open(request) }.exceptionOrNull()
                    assertTrue("Expected RangeIgnored, got $failure", failure is RangeIgnored)
                } else {
                    assertEquals(1L, source.open(request))
                    val buffer = ByteArray(1)
                    assertEquals(1, source.read(buffer, 0, 1))
                    assertEquals('B'.code, buffer.single().toInt())
                    assertEquals(-1, source.read(buffer, 0, 1))
                }
            } finally { source.close() }
            assertEquals(List(replies.size) { "bytes=$position-$position" }, worker.get())
            assertEquals(expectedBytes, bytes)
            assertEquals(if (rejected) 0 else 1, starts)
            assertEquals(starts, ends)
        }
    }
}
