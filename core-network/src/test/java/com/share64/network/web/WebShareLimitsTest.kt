package com.share64.network.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The PIN, the time limit and the download limit of a "share with anyone" session. */
class WebShareLimitsTest {
    private fun bytes(n: Int, seed: Int): ByteArray {
        val b = ByteArray(n)
        var x = seed * 2654435761L + 12345
        for (i in 0 until n) {
            x = x * 6364136223846793005L + 1442695040888963407L
            b[i] = (x ushr 33).toByte()
        }
        return b
    }

    private fun file(id: String, name: String, data: ByteArray) =
        WebShareFile(id, name, data.size.toLong(), "application/octet-stream") { off -> ByteArrayInputStream(data, off.toInt(), data.size - off.toInt()) }

    /** A file of [size] zero bytes that is not held in memory, big enough that the server stays busy writing it. */
    private fun bigFile(id: String, name: String, size: Long) =
        WebShareFile(id, name, size, "application/octet-stream") { off ->
            object : java.io.InputStream() {
                private var pos = off
                override fun read(): Int = if (pos >= size) -1 else { pos++; 0 }
                override fun read(b: ByteArray, o: Int, l: Int): Int {
                    if (pos >= size) return -1
                    val n = minOf(l.toLong(), size - pos).toInt()
                    java.util.Arrays.fill(b, o, o + n, 0.toByte())
                    pos += n
                    return n
                }
            }
        }

    private class Rig(val server: WebShareServer, val port: Int) : AutoCloseable {
        val base get() = "/s/${server.token}/"
        override fun close() = server.close()
    }

    private fun rig(files: List<WebShareFile>, cfg: WebShareConfig): Rig {
        val s = WebShareServer(files, cfg)
        return Rig(s, s.start(18500 + (Math.random() * 400).toInt()))
    }

    private fun knock(r: Rig, pin: String? = null, extraHeaders: Map<String, String> = emptyMap()): Triple<Int, String, String> {
        val form = "label=Test" + (if (pin != null) "&pin=$pin" else "")
        val headers = mapOf("Content-Type" to "application/x-www-form-urlencoded") + extraHeaders
        MiniHttp.request("POST", "127.0.0.1", r.port, r.base + "access", headers, form.toByteArray()).use { res ->
            val text = res.readText()
            val id = Regex("\"client\":\"([^\"]+)\"").find(text)?.groupValues?.get(1) ?: ""
            val state = Regex("\"state\":\"([^\"]+)\"").find(text)?.groupValues?.get(1) ?: ""
            return Triple(res.status, state, id)
        }
    }

    private fun drain(res: MiniHttp.Response): Int {
        val buf = ByteArray(65536)
        var total = 0
        while (true) {
            val n = res.body.read(buf)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun cfg(pin: String? = null, lifetimeMs: Long = 0, maxDownloads: Int = 0) =
        WebShareConfig("Tester's Pixel", autoAllow = true, watchdogMs = 50, pin = pin, lifetimeMs = lifetimeMs, maxDownloads = maxDownloads)

    private fun waitUntil(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(20)
        }
        return cond()
    }

    // ------------------------------------------------------------------ PIN

    @Test fun aPinIsRequiredBeforeAnyDeviceIsListed() {
        rig(listOf(file("1", "a.bin", bytes(100, 1))), cfg(pin = "4821")).use { r ->
            val none = knock(r)
            assertEquals("pin", none.second)
            assertEquals("", none.third)
            val bad = knock(r, "1111")
            assertEquals("badpin", bad.second)
            assertEquals("", bad.third)
            assertTrue("a device with a wrong PIN must not appear in the host's list", r.server.clients.value.isEmpty())

            val ok = knock(r, "4821")
            assertEquals("approved", ok.second)
            assertTrue(ok.third.isNotEmpty())
            assertEquals(1, r.server.clients.value.size)

            MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "manifest.json?c=${ok.third}").use { assertEquals(200, it.status) }
            MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "manifest.json").use { assertEquals(403, it.status) }
        }
    }

    @Test fun aKnownDeviceDoesNotAskForThePinAgain() {
        rig(listOf(file("1", "a.bin", bytes(100, 1))), cfg(pin = "0042")).use { r ->
            val first = knock(r, "0042")
            assertEquals("approved", first.second)
            val again = knock(r, null, mapOf("Cookie" to "s64c=${first.third}"))
            assertEquals("approved", again.second)
            assertEquals(first.third, again.third)
        }
    }

    @Test fun guessingThePinIsThrottled() {
        rig(listOf(file("1", "a.bin", bytes(100, 1))), cfg(pin = "7777")).use { r ->
            repeat(6) { assertEquals("badpin", knock(r, "00$it").second) }
            val blocked = knock(r, "7777")
            assertEquals("even the right PIN is refused for a minute after too many guesses", 429, blocked.first)
            assertTrue(r.server.clients.value.isEmpty())
        }
    }

    @Test fun noPinMeansNoQuestion() {
        rig(listOf(file("1", "a.bin", bytes(100, 1))), cfg()).use { r ->
            assertEquals("approved", knock(r).second)
        }
    }

    // ------------------------------------------------------------------ download limit

    @Test fun theSessionEndsAfterTheLastAllowedDownload() {
        val expired = CountDownLatch(1)
        val files = listOf(file("1", "a.bin", bytes(5000, 1)), file("2", "b.bin", bytes(6000, 2)), file("3", "c.bin", bytes(7000, 3)))
        val r = rig(files, cfg(maxDownloads = 2))
        r.server.onExpired = { expired.countDown() }
        r.use {
            val id = knock(r).third
            MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "f/1/a.bin?c=$id").use { assertEquals(5000, drain(it)) }
            assertTrue(waitUntil(2000) { r.server.downloads.value == 1 })
            assertFalse(r.server.isClosed)
            MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "f/2/b.bin?c=$id").use { assertEquals(6000, drain(it)) }
            assertTrue("the limit is reached: the session must end by itself", expired.await(3, TimeUnit.SECONDS))
            assertTrue(r.server.isClosed)
            assertEquals(2, r.server.downloads.value)
        }
    }

    @Test fun overTheLimitIsRefusedButAStartedFileCanBeResumed() {
        val files = listOf(bigFile("1", "big.bin", 200L * 1024 * 1024), file("2", "other.bin", bytes(1000, 2)))
        rig(files, cfg(maxDownloads = 1)).use { r ->
            val id = knock(r).third
            // the first download is under way (the client does not read, so the server stays busy with it)
            val running = MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "f/1/big.bin?c=$id")
            try {
                assertEquals(200, running.status)
                MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "f/2/other.bin?c=$id").use {
                    assertEquals("a second download is over the limit", 403, it.status)
                    assertTrue(it.readText().contains("limit"))
                }
                // the file that was already started may be requested again (resume / seek)
                MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "f/1/big.bin?c=$id", mapOf("Range" to "bytes=1000-1999")).use {
                    assertEquals(206, it.status)
                    assertEquals(1000, drain(it))
                }
                assertFalse("the first download has not finished", r.server.isClosed)
            } finally {
                running.close()
            }
        }
    }

    @Test fun aSeekThatDoesNotReachTheEndIsNotAFinishedDownload() {
        val big = bytes(200_000, 4)
        rig(listOf(file("1", "v.bin", big)), cfg(maxDownloads = 1)).use { r ->
            val id = knock(r).third
            MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "f/1/v.bin?c=$id", mapOf("Range" to "bytes=0-99")).use { assertEquals(100, drain(it)) }
            assertEquals(0, r.server.downloads.value)
            assertFalse(r.server.isClosed)
            MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "f/1/v.bin?c=$id").use { assertEquals(200_000, drain(it)) }
            assertTrue(waitUntil(2000) { r.server.downloads.value == 1 })
        }
    }

    @Test fun aZipCountsAsOneDownload() {
        val files = listOf(file("1", "a.bin", bytes(2000, 1)), file("2", "b.bin", bytes(3000, 2)), file("3", "c.bin", bytes(4000, 3)))
        val expired = CountDownLatch(1)
        val r = rig(files, cfg(maxDownloads = 1))
        r.server.onExpired = { expired.countDown() }
        r.use {
            val id = knock(r).third
            MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "zip/all.zip?c=$id").use { res ->
                assertEquals(200, res.status)
                assertTrue(drain(res) > 9000)
            }
            assertTrue(expired.await(3, TimeUnit.SECONDS))
        }
    }

    // ------------------------------------------------------------------ time limit

    @Test fun theSessionEndsWhenTheTimeIsUp() {
        val expired = CountDownLatch(1)
        val calls = AtomicInteger()
        val r = rig(listOf(file("1", "a.bin", bytes(100, 1))), cfg(lifetimeMs = 400))
        r.server.onExpired = { calls.incrementAndGet(); expired.countDown() }
        r.use {
            assertTrue(r.server.expiresAtMs > System.currentTimeMillis())
            assertEquals("approved", knock(r).second)
            assertTrue(expired.await(4, TimeUnit.SECONDS))
            assertTrue(r.server.isClosed)
            Thread.sleep(150)
            assertEquals("the end is reported once", 1, calls.get())
        }
    }

    @Test fun afterTheTimeIsUpNothingNewIsServedButARunningDownloadFinishes() {
        val size = 64L * 1024 * 1024
        val r = rig(listOf(bigFile("1", "big.bin", size)), cfg(lifetimeMs = 600))
        r.use {
            val id = knock(r).third
            assertNotNull(id)
            val running = MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "f/1/big.bin?c=$id")
            try {
                assertEquals(200, running.status)
                assertTrue(waitUntil(3000) { System.currentTimeMillis() >= r.server.expiresAtMs })
                MiniHttp.request("GET", "127.0.0.1", r.port, r.base + "manifest.json?c=$id").use { assertEquals(410, it.status) }
                MiniHttp.request("POST", "127.0.0.1", r.port, r.base + "access", mapOf("Content-Type" to "application/x-www-form-urlencoded"), "label=x".toByteArray()).use {
                    assertTrue(it.readText().contains("\"ended\""))
                }
                MiniHttp.request("GET", "127.0.0.1", r.port, r.base).use { assertEquals("the page itself is still served", 200, it.status) }
                assertFalse("a running download keeps the session alive", r.server.isClosed)
                assertEquals(size.toInt(), drain(running))
            } finally {
                running.close()
            }
            assertTrue(waitUntil(3000) { r.server.isClosed })
        }
    }

    @Test fun limitsAreOffByDefault() {
        val c = WebShareConfig("x")
        assertEquals(null, c.pin)
        assertEquals(0L, c.lifetimeMs)
        assertEquals(0, c.maxDownloads)
        rig(listOf(file("1", "a.bin", bytes(10, 1))), cfg()).use { r -> assertEquals(0L, r.server.expiresAtMs) }
    }

    @Test fun theSettingsChoicesStartWithNoLimit() {
        assertEquals(0, WebShareLimits.MINUTES.first())
        assertEquals(0, WebShareLimits.DOWNLOADS.first())
        assertTrue(WebShareLimits.MINUTES.zipWithNext().all { (a, b) -> a < b })
        assertTrue(WebShareLimits.DOWNLOADS.zipWithNext().all { (a, b) -> a < b })
    }
}
