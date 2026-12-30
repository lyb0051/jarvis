package com.jarvis.companion

import android.net.Network
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 0.6.3 앱 프로세스 안 RTSP 릴레이(가벼운 버전).
 *
 * 0.6.2 보고: Android MediaPlayer 의 RTSP 소켓은 mediaserver 프로세스에 생겨 `bindProcessToNetwork`가
 * 닿지 않을 수 있다 — "P2P 그룹 형성됨 · TCP 8554 응답됨"까지 되는데도 첫 프레임이 안 오는 원인 후보.
 * 그래서 앱 프로세스가 [net]의 socketFactory(안경 P2P/핫스폿 네트워크에 묶인 소켓)로 안경 RTSP에 직접 붙어,
 * 127.0.0.1의 임시 포트로 RTSP 요청/응답과 interleaved RTP(TCP)를 그대로 중계한다.
 * MediaPlayer 는 127.0.0.1 로만 붙으므로 네트워크 바인딩이 필요 없다(프로세스 전체를 P2P에 묶지 않아
 * 제미나이 인터넷 연결도 끊기지 않는다).
 */
class LocalRtspRelay(
    private val net: Network,
    private val upstreamHost: String,
    private val upstreamPort: Int,
    private val log: (String) -> Unit
) {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var running: Boolean = false
    private val sockets = CopyOnWriteArrayList<Socket>()

    var localPort: Int = 0
        private set

    fun start(): Int {
        val ss = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        server = ss
        localPort = ss.localPort
        running = true
        daemon("rtsp-relay-accept") {
            while (running) {
                try {
                    val c = ss.accept()
                    c.tcpNoDelay = true
                    sockets.add(c)
                    daemon("rtsp-relay-client") { handle(c) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
        return localPort
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
        for (s in sockets) {
            try {
                s.close()
            } catch (_: Exception) {
            }
        }
        sockets.clear()
    }

    private fun handle(client: Socket) {
        val up = try {
            val s = net.socketFactory.createSocket() as Socket
            s.connect(InetSocketAddress(upstreamHost, upstreamPort), 4_000)
            s.tcpNoDelay = true
            s
        } catch (e: Exception) {
            log("[안경 영상] RTSP 릴레이: 안경 $upstreamHost:$upstreamPort 연결 실패 (${e.javaClass.simpleName} ${e.message ?: ""})")
            try {
                client.close()
            } catch (_: Exception) {
            }
            return
        }
        sockets.add(up)
        log("[안경 영상] RTSP 릴레이: 안경 $upstreamHost:$upstreamPort 연결됨 (앱 프로세스 · 127.0.0.1:$localPort → 안경)")
        daemon("rtsp-relay-c2u") { pumpRequests(client, up) }
        daemon("rtsp-relay-u2c") { pumpResponses(up, client) }
    }

    private fun pumpRequests(client: Socket, up: Socket) {
        try {
            val input = BufferedInputStream(client.getInputStream())
            val out = up.getOutputStream()
            val local = "127.0.0.1:$localPort"
            val upstream = "$upstreamHost:$upstreamPort"
            while (running) {
                input.mark(1)
                val b = input.read()
                if (b < 0) break
                input.reset()
                if (b == 0x24) { // '$' interleaved RTCP/RTP
                    val hdr = readN(input, 3) ?: break
                    val len = ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                    val payload = readN(input, len) ?: break
                    out.write(0x24)
                    out.write(hdr)
                    out.write(payload)
                    out.flush()
                } else {
                    val msg = readMessage(input) ?: break
                    val text = String(msg, Charsets.ISO_8859_1).replace("rtsp://$local", "rtsp://$upstream")
                    out.write(text.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                }
            }
        } catch (_: Exception) {
        } finally {
            closeBoth(client, up)
        }
    }

    private fun pumpResponses(up: Socket, client: Socket) {
        try {
            val input = BufferedInputStream(up.getInputStream())
            val out = client.getOutputStream()
            val local = "127.0.0.1:$localPort"
            val upstream = "$upstreamHost:$upstreamPort"
            while (running) {
                input.mark(1)
                val b = input.read()
                if (b < 0) break
                input.reset()
                if (b == 0x24) { // '$' interleaved RTP/RTCP
                    val hdr = readN(input, 3) ?: break
                    val len = ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                    val payload = readN(input, len) ?: break
                    out.write(0x24)
                    out.write(hdr)
                    out.write(payload)
                    out.flush()
                } else {
                    val msg = readMessage(input) ?: break
                    var text = String(msg, Charsets.ISO_8859_1)
                    text = text.replace("rtsp://$upstream", "rtsp://$local").replace(upstream, local)
                    out.write(text.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                }
            }
        } catch (_: Exception) {
        } finally {
            closeBoth(client, up)
        }
    }

    private fun closeBoth(client: Socket, up: Socket) {
        try {
            client.close()
        } catch (_: Exception) {
        }
        try {
            up.close()
        } catch (_: Exception) {
        }
        sockets.remove(client)
        sockets.remove(up)
    }

    /** RTSP 메시지 하나(헤더 \r\n\r\n + Content-Length 본문)를 읽는다. */
    private fun readMessage(input: InputStream): ByteArray? {
        val header = java.io.ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            header.write(b)
            state = when {
                (state == 0 || state == 2) && b == '\r'.code -> state + 1
                (state == 1 || state == 3) && b == '\n'.code -> state + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
            if (header.size() > 128 * 1024) return null
        }
        val head = header.toByteArray()
        val text = String(head, Charsets.ISO_8859_1)
        var contentLength = 0
        for (line in text.split("\r\n")) {
            if (line.lowercase().startsWith("content-length:")) {
                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                break
            }
        }
        val body = if (contentLength > 0) readN(input, contentLength) ?: return null else ByteArray(0)
        val out = ByteArray(head.size + body.size)
        System.arraycopy(head, 0, out, 0, head.size)
        System.arraycopy(body, 0, out, head.size, body.size)
        return out
    }

    private fun readN(input: InputStream, n: Int): ByteArray? {
        if (n <= 0) return ByteArray(0)
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) return null
            off += r
        }
        return buf
    }

    private fun daemon(name: String, body: () -> Unit): Thread =
        Thread(body, name).apply {
            isDaemon = true
            start()
        }
}
