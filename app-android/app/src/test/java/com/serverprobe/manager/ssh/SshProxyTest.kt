package com.serverprobe.manager.ssh

import com.serverprobe.manager.data.db.PROXY_HTTP
import com.serverprobe.manager.data.db.PROXY_SOCKS5
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用本地假代理验证 SshProxy 的握手与隧道收发。
 * 目标主机名使用不可解析的 example.internal，顺带验证主机名是原样交给代理而非本地 DNS。
 */
class SshProxyTest {

    private fun withServer(handler: (java.net.Socket) -> Unit, block: (Int) -> Unit) {
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            val t = Thread {
                runCatching {
                    server.accept().use { handler(it) }
                }
            }.apply { isDaemon = true; start() }
            block(server.localPort)
            t.join(5_000)
        }
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) error("unexpected EOF")
            off += r
        }
        return out
    }

    private fun echoLoop(socket: java.net.Socket) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val buf = ByteArray(1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
            output.flush()
        }
    }

    private fun roundTrip(port: Int, type: Int, user: String? = null, pass: String? = null) {
        val socket = ProxiedSocket(type, "127.0.0.1", port, user, pass)
        socket.connect(InetSocketAddress("example.internal", 22), 5_000)
        socket.getOutputStream().write("ping".toByteArray())
        socket.getOutputStream().flush()
        val got = readExactly(socket.getInputStream(), 4)
        assertEquals("ping", got.toString(Charsets.UTF_8))
        socket.close()
    }

    @Test
    fun `http connect without auth forwards host and tunnels data`() {
        val requestSeen = CountDownLatch(1)
        var requestLine = ""
        withServer({ s ->
            val input = s.getInputStream()
            val header = ByteArrayOutputStream()
            while (!header.toString(Charsets.ISO_8859_1.name()).endsWith("\r\n\r\n")) {
                val b = input.read()
                if (b < 0) break
                header.write(b)
            }
            requestLine = header.toString(Charsets.ISO_8859_1.name()).substringBefore("\r\n")
            requestSeen.countDown()
            s.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            s.getOutputStream().flush()
            echoLoop(s)
        }, { port ->
            roundTrip(port, PROXY_HTTP)
            assertTrue(requestSeen.await(5, TimeUnit.SECONDS))
            assertEquals("CONNECT example.internal:22 HTTP/1.1", requestLine)
        })
    }

    @Test
    fun `http connect sends basic proxy authorization`() {
        var authHeader = ""
        withServer({ s ->
            val input = s.getInputStream()
            val header = ByteArrayOutputStream()
            while (!header.toString(Charsets.ISO_8859_1.name()).endsWith("\r\n\r\n")) {
                val b = input.read()
                if (b < 0) break
                header.write(b)
            }
            authHeader = header.toString(Charsets.ISO_8859_1.name())
                .lineSequence()
                .firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                .orEmpty()
            s.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            s.getOutputStream().flush()
            echoLoop(s)
        }, { port ->
            roundTrip(port, PROXY_HTTP, "alice", "s3cr3t")
            val expected = "Basic " + Base64.getEncoder().encodeToString("alice:s3cr3t".toByteArray())
            assertEquals("Proxy-Authorization: $expected", authHeader)
        })
    }

    @Test
    fun `http connect 407 surfaces authentication failure`() {
        withServer({ s ->
            val input = s.getInputStream()
            val header = ByteArrayOutputStream()
            while (!header.toString(Charsets.ISO_8859_1.name()).endsWith("\r\n\r\n")) {
                val b = input.read()
                if (b < 0) break
                header.write(b)
            }
            s.getOutputStream().write("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n".toByteArray())
            s.getOutputStream().flush()
        }, { port ->
            val socket = ProxiedSocket(PROXY_HTTP, "127.0.0.1", port, null, null)
            val e = runCatching {
                socket.connect(InetSocketAddress("example.internal", 22), 5_000)
            }.exceptionOrNull()
            assertTrue(e?.message.orEmpty().contains("407"))
        })
    }

    @Test
    fun `socks5 connect without auth uses domain address type`() {
        var seenHost = ""
        var seenPort = 0
        withServer({ s ->
            val input = s.getInputStream()
            val output = s.getOutputStream()
            val greeting = readExactly(input, 2)
            assertEquals(0x05, greeting[0].toInt())
            val methods = readExactly(input, greeting[1].toInt())
            assertEquals(listOf<Byte>(0x00), methods.toList())
            output.write(byteArrayOf(0x05, 0x00))
            output.flush()

            val req = readExactly(input, 4)
            assertEquals(0x05, req[0].toInt())
            assertEquals(0x01, req[1].toInt())
            assertEquals(0x03, req[3].toInt())
            val len = readExactly(input, 1)[0].toInt()
            seenHost = readExactly(input, len).toString(Charsets.UTF_8)
            val p = readExactly(input, 2)
            seenPort = ((p[0].toInt() and 0xFF) shl 8) or (p[1].toInt() and 0xFF)
            output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80))
            output.flush()
            echoLoop(s)
        }, { port ->
            roundTrip(port, PROXY_SOCKS5)
            assertEquals("example.internal", seenHost)
            assertEquals(22, seenPort)
        })
    }

    @Test
    fun `socks5 connect with username password authenticates`() {
        var seenUser = ""
        var seenPass = ""
        withServer({ s ->
            val input = s.getInputStream()
            val output = s.getOutputStream()
            val greeting = readExactly(input, 2)
            assertEquals(0x05, greeting[0].toInt())
            val methods = readExactly(input, greeting[1].toInt())
            assertEquals(listOf<Byte>(0x00, 0x02), methods.toList())
            output.write(byteArrayOf(0x05, 0x02))
            output.flush()

            val ver = readExactly(input, 1)[0].toInt()
            assertEquals(0x01, ver)
            val ulen = readExactly(input, 1)[0].toInt()
            seenUser = readExactly(input, ulen).toString(Charsets.UTF_8)
            val plen = readExactly(input, 1)[0].toInt()
            seenPass = readExactly(input, plen).toString(Charsets.UTF_8)
            output.write(byteArrayOf(0x01, 0x00))
            output.flush()

            val req = readExactly(input, 4)
            assertEquals(0x01, req[1].toInt())
            val len = readExactly(input, 1)[0].toInt()
            readExactly(input, len)
            readExactly(input, 2)
            output.write(byteArrayOf(0x05, 0x00, 0x00, 0x03, 0x00, 0x00, 0x00))
            output.flush()
            echoLoop(s)
        }, { port ->
            roundTrip(port, PROXY_SOCKS5, "bob", "hunter2")
            assertEquals("bob", seenUser)
            assertEquals("hunter2", seenPass)
        })
    }

    @Test
    fun `socks5 failure reply surfaces error`() {
        withServer({ s ->
            val input = s.getInputStream()
            val output = s.getOutputStream()
            val greeting = readExactly(input, 2)
            readExactly(input, greeting[1].toInt())
            output.write(byteArrayOf(0x05, 0x00))
            output.flush()
            val req = readExactly(input, 4)
            val len = readExactly(input, 1)[0].toInt()
            readExactly(input, len)
            readExactly(input, 2)
            output.write(byteArrayOf(0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            output.flush()
        }, { port ->
            val socket = ProxiedSocket(PROXY_SOCKS5, "127.0.0.1", port, null, null)
            val e = runCatching {
                socket.connect(InetSocketAddress("example.internal", 22), 5_000)
            }.exceptionOrNull()
            assertTrue(e?.message.orEmpty().contains("连接被拒绝"))
        })
    }
}
