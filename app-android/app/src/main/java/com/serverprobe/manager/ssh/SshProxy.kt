package com.serverprobe.manager.ssh

import com.serverprobe.manager.data.db.PROXY_SOCKS5
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.Base64

/**
 * 通过代理建立到 SSH 目标机的 TCP 隧道。
 *
 * sshj 0.38 核心包不带代理实现，但它允许替换 `SocketFactory`：`SocketClient.connect()`
 * 只调用 `createSocket()` → `bind()` → `connect()` → `setSoTimeout()` → 取流。
 * 这里返回一个委托型 Socket，在 `connect()` 里先连上代理完成握手（HTTP CONNECT /
 * SOCKS5），之后所有读写都落在同一条隧道上。
 *
 * 目标主机名一律原样交给代理解析（SOCKS5 用域名类型 ATYP=3，HTTP 用 CONNECT host:port），
 * 本地不做 DNS 解析——这样内网域名/被墙域名也能通过代理访问。
 */
internal class ProxySocketFactory(
    private val proxyType: Int,
    private val proxyHost: String,
    private val proxyPort: Int,
    private val proxyUser: String?,
    private val proxyPassword: String?,
) : javax.net.SocketFactory() {

    override fun createSocket(): Socket =
        ProxiedSocket(proxyType, proxyHost, proxyPort, proxyUser, proxyPassword)

    override fun createSocket(host: String?, port: Int): Socket =
        throw UnsupportedOperationException("仅支持无参 createSocket")

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        throw UnsupportedOperationException("仅支持无参 createSocket")

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        throw UnsupportedOperationException("仅支持无参 createSocket")

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        throw UnsupportedOperationException("仅支持无参 createSocket")
}

internal class ProxiedSocket(
    private val proxyType: Int,
    private val proxyHost: String,
    private val proxyPort: Int,
    private val proxyUser: String?,
    private val proxyPassword: String?,
) : Socket() {

    private val delegate = Socket()

    override fun bind(bindpoint: SocketAddress?) {
        if (bindpoint != null) delegate.bind(bindpoint)
    }

    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        val target = endpoint as? InetSocketAddress ?: throw IOException("无效的目标地址")
        val targetHost = target.hostString ?: target.address?.hostAddress
            ?: throw IOException("无效的目标主机")
        try {
            val proxyAddr = InetSocketAddress(proxyHost, proxyPort)
            if (timeout > 0) delegate.connect(proxyAddr, timeout) else delegate.connect(proxyAddr)
        } catch (e: SocketTimeoutException) {
            throw IOException("连接代理超时: $proxyHost:$proxyPort", e)
        } catch (e: IOException) {
            throw IOException("无法连接代理 $proxyHost:$proxyPort（${e.message ?: e.javaClass.simpleName}）", e)
        }
        try {
            delegate.soTimeout = if (timeout > 0) timeout else 0
            if (proxyType == PROXY_SOCKS5) {
                socks5Handshake(targetHost, target.port)
            } else {
                httpConnectHandshake(targetHost, target.port)
            }
        } catch (e: IOException) {
            runCatching { delegate.close() }
            throw e
        } finally {
            runCatching { delegate.soTimeout = 0 }
        }
    }

    // ---- SOCKS5（RFC 1928 / RFC 1929）----

    private fun socks5Handshake(host: String, port: Int) {
        val input = delegate.getInputStream()
        val output = delegate.getOutputStream()
        val hasAuth = !proxyUser.isNullOrEmpty()

        val methods = if (hasAuth) byteArrayOf(0x00, 0x02) else byteArrayOf(0x00)
        output.write(byteArrayOf(0x05, methods.size.toByte()) + methods)
        output.flush()

        val greeting = readExactly(input, 2)
        if (greeting[0].toInt() and 0xFF != 0x05) throw IOException("SOCKS5 代理响应异常")
        when (greeting[1].toInt() and 0xFF) {
            0x00 -> Unit
            0x02 -> {
                if (!hasAuth) throw IOException("SOCKS5 代理要求用户名密码认证")
                val user = proxyUser!!.toByteArray(Charsets.UTF_8)
                val pass = (proxyPassword ?: "").toByteArray(Charsets.UTF_8)
                if (user.size > 255 || pass.size > 255) throw IOException("SOCKS5 代理用户名或密码过长")
                val auth = ByteArrayOutputStream()
                auth.write(0x01)
                auth.write(user.size)
                auth.write(user)
                auth.write(pass.size)
                auth.write(pass)
                output.write(auth.toByteArray())
                output.flush()
                val authResp = readExactly(input, 2)
                if ((authResp[1].toInt() and 0xFF) != 0x00) throw IOException("SOCKS5 代理认证失败")
            }
            else -> throw IOException("SOCKS5 代理不支持所选认证方式")
        }

        val hostBytes = host.toByteArray(Charsets.UTF_8)
        if (hostBytes.isEmpty() || hostBytes.size > 255) throw IOException("目标主机名过长")
        val req = ByteArrayOutputStream()
        req.write(0x05) // VER
        req.write(0x01) // CMD = CONNECT
        req.write(0x00) // RSV
        req.write(0x03) // ATYP = 域名，由代理解析 DNS
        req.write(hostBytes.size)
        req.write(hostBytes)
        req.write((port shr 8) and 0xFF)
        req.write(port and 0xFF)
        output.write(req.toByteArray())
        output.flush()

        val head = readExactly(input, 4)
        if ((head[0].toInt() and 0xFF) != 0x05) throw IOException("SOCKS5 代理响应异常")
        val rep = head[1].toInt() and 0xFF
        if (rep != 0x00) throw IOException("SOCKS5 代理连接失败: ${socks5ErrorText(rep)}")
        when (head[3].toInt() and 0xFF) {
            0x01 -> readExactly(input, 4 + 2)
            0x04 -> readExactly(input, 16 + 2)
            0x03 -> {
                val len = readExactly(input, 1)[0].toInt() and 0xFF
                readExactly(input, len + 2)
            }
            else -> throw IOException("SOCKS5 代理响应地址类型异常")
        }
    }

    private fun socks5ErrorText(rep: Int): String = when (rep) {
        0x01 -> "一般性失败"
        0x02 -> "规则不允许该连接"
        0x03 -> "网络不可达"
        0x04 -> "主机不可达"
        0x05 -> "连接被拒绝"
        0x06 -> "TTL 超时"
        0x07 -> "不支持的命令"
        0x08 -> "不支持的地址类型"
        else -> "错误码 $rep"
    }

    // ---- HTTP(S) CONNECT 代理 ----

    private fun httpConnectHandshake(host: String, port: Int) {
        val input = delegate.getInputStream()
        val output = delegate.getOutputStream()
        val authority = if (host.contains(":") && !host.startsWith("[")) "[$host]:$port" else "$host:$port"
        val sb = StringBuilder()
        sb.append("CONNECT ").append(authority).append(" HTTP/1.1\r\n")
        sb.append("Host: ").append(authority).append("\r\n")
        if (!proxyUser.isNullOrEmpty()) {
            val cred = Base64.getEncoder().encodeToString(
                "$proxyUser:${proxyPassword ?: ""}".toByteArray(Charsets.UTF_8),
            )
            sb.append("Proxy-Authorization: Basic ").append(cred).append("\r\n")
        }
        sb.append("Proxy-Connection: Keep-Alive\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        output.flush()

        val header = readHttpHeader(input)
        val statusLine = header.substringBefore("\r\n")
        val code = statusLine.split(" ").getOrNull(1)?.toIntOrNull()
            ?: throw IOException("HTTP 代理响应异常: $statusLine")
        if (code == 407) throw IOException("HTTP 代理认证失败 (407)")
        if (code !in 200..299) throw IOException("HTTP 代理 CONNECT 失败: $statusLine")
    }

    /** 逐字节读到空行为止，避免多读走进 SSH 数据流 */
    private fun readHttpHeader(input: InputStream): String {
        val buf = ByteArrayOutputStream()
        var matched = 0
        while (buf.size() < MAX_HTTP_HEADER) {
            val b = input.read()
            if (b < 0) throw IOException("HTTP 代理提前关闭连接")
            buf.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) return buf.toString(Charsets.ISO_8859_1.name())
        }
        throw IOException("HTTP 代理响应头过长")
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) throw IOException("代理提前关闭连接")
            off += r
        }
        return out
    }

    // ---- 委托给底层真实 socket ----

    override fun getInputStream(): InputStream = delegate.getInputStream()
    override fun getOutputStream(): OutputStream = delegate.getOutputStream()
    override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
    override fun getSoTimeout(): Int = delegate.soTimeout
    override fun setTcpNoDelay(on: Boolean) { delegate.tcpNoDelay = on }
    override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay
    override fun setKeepAlive(on: Boolean) { delegate.keepAlive = on }
    override fun getKeepAlive(): Boolean = delegate.keepAlive
    override fun shutdownInput() { delegate.shutdownInput() }
    override fun shutdownOutput() { delegate.shutdownOutput() }
    override fun getLocalAddress(): InetAddress? = delegate.localAddress
    override fun getLocalPort(): Int = delegate.localPort
    override fun getInetAddress(): InetAddress? = delegate.inetAddress
    override fun getPort(): Int = delegate.port
    override fun getRemoteSocketAddress(): SocketAddress? = delegate.remoteSocketAddress
    override fun getLocalSocketAddress(): SocketAddress? = delegate.localSocketAddress
    override fun isConnected(): Boolean = delegate.isConnected
    override fun isClosed(): Boolean = delegate.isClosed
    override fun close() {
        runCatching { delegate.close() }
        runCatching { super.close() }
    }

    private companion object {
        const val MAX_HTTP_HEADER = 32 * 1024
    }
}
