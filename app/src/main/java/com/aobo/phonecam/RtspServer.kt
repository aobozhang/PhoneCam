package com.aobo.phonecam

import android.util.Base64
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Minimal RTSP 1.0 server: H.264 video track 0 + optional AAC audio track 1. */
class RtspServer(private val hub: StreamHub, private val port: Int = 8554) {
    private val serverSocket = ServerSocket()
    private val nonce = Digest.newNonce()

    @Volatile
    private var running = false
    private val sessions = java.util.concurrent.CopyOnWriteArrayList<Session>()

    fun start() {
        serverSocket.reuseAddress = true
        serverSocket.bind(InetSocketAddress(port))
        running = true
        Thread({ acceptLoop() }, "rtsp-accept").start()
    }

    fun stop() {
        running = false
        runCatching { serverSocket.close() }
        sessions.forEach { it.close() }
        sessions.clear()
    }

    private fun acceptLoop() {
        while (running) {
            val socket = try {
                serverSocket.accept()
            } catch (e: Exception) {
                if (running) continue else break
            }
            socket.tcpNoDelay = true
            val session = Session(socket)
            sessions.add(session)
            Thread({
                try { session.run() } finally { sessions.remove(session) }
            }, "rtsp-session").apply {
                isDaemon = true
                start()
            }
        }
    }

    private class Request(val method: String, val uri: String, val headers: Map<String, String>)

    private inner class Session(private val socket: Socket) {
        fun close() {
            runCatching { socket.close() }
        }
        private val input = BufferedInputStream(socket.getInputStream())
        private val output = BufferedOutputStream(socket.getOutputStream())
        private val writeLock = Any()
        private val sessionId = "%08x".format(Random.nextInt())
        private val videoTrack = Track(false)
        private var audioTrack: Track? = null
        private var videoSetup = false

        private inner class Track(val isAudio: Boolean) {
            val ssrc = Random.nextInt()
            var tcp = true
            var udpSocket: DatagramSocket? = null
            var udpRtcpSocket: DatagramSocket? = null
            var clientAddress: InetAddress? = null
            var clientRtpPort = 0
            var queue: ArrayBlockingQueue<Frame>? = null
            var thread: Thread? = null
            var seq = 1
            var packetCount = 0
            var octetCount = 0
            var lastPtsUs = 0L
            var lastRtpTs = 0

            @Volatile
            var playing = false

            fun rtpChannel(): Int = if (isAudio) 2 else 0
            fun rtcpChannel(): Int = if (isAudio) 3 else 1

            fun closeSockets() {
                runCatching { udpSocket?.close() }
                runCatching { udpRtcpSocket?.close() }
                udpSocket = null
                udpRtcpSocket = null
            }
        }

        fun run() {
            try {
                while (true) {
                    val request = readRequest() ?: break
                    handle(request)
                }
            } catch (e: Exception) {
                // client disconnected
            } finally {
                cleanup()
            }
        }

        private fun readLine(): String {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c == -1) throw EOFException()
                if (c == '\n'.code) break
                if (c != '\r'.code) sb.append(c.toChar())
            }
            return sb.toString()
        }

        private fun readRequest(): Request? {
            while (true) {
                val b = input.read()
                if (b == -1) return null
                if (b == '$'.code) {
                    // Incoming RTCP interleaved frame; discard.
                    val hi = input.read()
                    val lo = input.read()
                    if (hi < 0 || lo < 0) return null
                    var left = (hi shl 8) or lo
                    while (left > 0) {
                        val skipped = input.skip(left.toLong()).toInt()
                        if (skipped <= 0) return null
                        left -= skipped
                    }
                    continue
                }
                val line = b.toChar() + readLine()
                val parts = line.trim().split(" ")
                if (parts.size < 3) return null
                val headers = HashMap<String, String>()
                while (true) {
                    val header = readLine()
                    if (header.isEmpty()) break
                    val colon = header.indexOf(':')
                    if (colon > 0) headers[header.substring(0, colon).trim().lowercase()] = header.substring(colon + 1).trim()
                }
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                if (length > 0) {
                    val body = ByteArray(length)
                    var off = 0
                    while (off < length) {
                        val n = input.read(body, off, length - off)
                        if (n < 0) return null
                        off += n
                    }
                }
                return Request(parts[0], parts[1], headers)
            }
        }

        private fun handle(request: Request) {
            if (request.method != "OPTIONS" && Auth.enabled &&
                !Digest.verify(request.method, request.uri, request.headers["authorization"], nonce)
            ) {
                respond(request, 401, "Unauthorized", mapOf("WWW-Authenticate" to Digest.challenge(nonce)))
                return
            }
            when (request.method) {
                "OPTIONS" -> respond(
                    request, 200, "OK",
                    mapOf("Public" to "OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER, SET_PARAMETER"),
                )
                "DESCRIBE" -> handleDescribe(request)
                "SETUP" -> handleSetup(request)
                "PLAY" -> handlePlay(request)
                "TEARDOWN" -> {
                    respond(request, 200, "OK", emptyMap())
                    cleanup()
                }
                "GET_PARAMETER", "SET_PARAMETER" -> respond(request, 200, "OK", emptyMap())
                else -> respond(request, 501, "Not Implemented", emptyMap())
            }
        }

        private fun handleDescribe(request: Request) {
            if (!hub.awaitParameterSets(5000)) {
                respond(request, 503, "Service Unavailable", emptyMap())
                return
            }
            val sps = hub.sps ?: return
            val pps = hub.pps ?: return
            val audioConfig = if (hub.audioEnabled) hub.awaitAudioConfig(500) else null
            val body = buildString {
                append("v=0\r\n")
                append("o=- 0 0 IN IP4 0.0.0.0\r\n")
                append("s=PhoneCam\r\n")
                append("c=IN IP4 0.0.0.0\r\n")
                append("t=0 0\r\n")
                append("m=video 0 RTP/AVP 96\r\n")
                append("a=rtpmap:96 H264/90000\r\n")
                append("a=fmtp:96 packetization-mode=1;profile-level-id=")
                append(profileLevelId(sps))
                append(";sprop-parameter-sets=")
                append(Base64.encodeToString(sps, Base64.NO_WRAP))
                append(",")
                append(Base64.encodeToString(pps, Base64.NO_WRAP))
                append("\r\n")
                append("a=control:trackID=0\r\n")
                if (audioConfig != null) {
                    append("m=audio 0 RTP/AVP 97\r\n")
                    append("a=rtpmap:97 MPEG4-GENERIC/").append(hub.audioSampleRate).append("/1\r\n")
                    append("a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;config=")
                    append(audioConfig.joinToString("") { "%02X".format(it) })
                    append(";sizelength=13;indexlength=3;indexdeltalength=3\r\n")
                    append("a=control:trackID=1\r\n")
                }
            }
            respond(
                request, 200, "OK",
                mapOf("Content-Base" to baseUri(request.uri) + "/", "Content-Type" to "application/sdp"),
                body,
            )
        }

        private fun handleSetup(request: Request) {
            val isAudio = request.uri.contains("trackID=1")
            if (isAudio && !hub.audioEnabled) {
                respond(request, 404, "Not Found", emptyMap())
                return
            }
            val track = if (isAudio) (audioTrack ?: Track(true).also { audioTrack = it }) else videoTrack
            track.closeSockets()
            val transport = request.headers["transport"] ?: ""
            if (transport.contains("TCP", ignoreCase = true)) {
                track.tcp = true
            } else {
                val clientPort = Regex("client_port=(\\d+)").find(transport)?.groupValues?.get(1)?.toIntOrNull()
                if (clientPort == null) {
                    respond(request, 461, "Unsupported Transport", emptyMap())
                    return
                }
                track.tcp = false
                track.clientRtpPort = clientPort
                track.clientAddress = socket.inetAddress
                track.udpSocket = DatagramSocket()
                track.udpRtcpSocket = DatagramSocket()
            }
            if (!isAudio) videoSetup = true
            val transportHeader = if (track.tcp) {
                "RTP/AVP/TCP;unicast;interleaved=${track.rtpChannel()}-${track.rtcpChannel()};ssrc=${"%08X".format(track.ssrc)};mode=\"PLAY\""
            } else {
                "RTP/AVP;unicast;client_port=${track.clientRtpPort}-${track.clientRtpPort + 1};" +
                    "server_port=${track.udpSocket!!.localPort}-${track.udpRtcpSocket!!.localPort};" +
                    "ssrc=${"%08X".format(track.ssrc)};mode=\"PLAY\""
            }
            respond(
                request, 200, "OK",
                mapOf("Transport" to transportHeader, "Session" to "$sessionId;timeout=60"),
            )
        }

        private fun handlePlay(request: Request) {
            if (!videoSetup) {
                respond(request, 455, "Method Not Valid in This State", emptyMap())
                return
            }
            if (videoTrack.playing) {
                respond(request, 200, "OK", mapOf("Session" to sessionId))
                return
            }
            val base = baseUri(request.uri)
            val rtpInfo = buildString {
                append("url=$base/trackID=0;seq=1;rtptime=0")
                if (audioTrack != null) append(",url=$base/trackID=1;seq=1;rtptime=0")
            }
            respond(
                request, 200, "OK",
                mapOf("Session" to sessionId, "Range" to "npt=0.000-", "RTP-Info" to rtpInfo),
            )
            val videoQueue = ArrayBlockingQueue<Frame>(120)
            videoTrack.queue = videoQueue
            startTrack(videoTrack, hub.join(videoQueue))
            audioTrack?.let { track ->
                val q = ArrayBlockingQueue<Frame>(60)
                track.queue = q
                startTrack(track, hub.joinAudio(q))
            }
        }

        private fun startTrack(track: Track, initial: List<Frame>) {
            track.playing = true
            track.seq = 1
            track.packetCount = 0
            track.octetCount = 0
            track.thread = Thread({
                try {
                    sendRtcpSr(track)
                    for (frame in initial) sendFrame(track, frame)
                    var lastSr = System.currentTimeMillis()
                    while (track.playing) {
                        val frame = track.queue?.poll(200, TimeUnit.MILLISECONDS)
                        if (frame != null) sendFrame(track, frame)
                        val now = System.currentTimeMillis()
                        if (now - lastSr >= 5000) {
                            sendRtcpSr(track)
                            lastSr = now
                        }
                    }
                } catch (e: Exception) {
                    cleanup()
                }
            }, "rtp-send-${if (track.isAudio) "audio" else "video"}").apply {
                isDaemon = true
                start()
            }
        }

        private fun sendFrame(track: Track, frame: Frame) {
            if (track.isAudio) sendAudioFrame(track, frame) else sendVideoFrame(track, frame)
            if (track.tcp) synchronized(writeLock) { output.flush() }
        }

        private fun sendVideoFrame(track: Track, frame: Frame) {
            val nals = H264.splitAnnexB(frame.data)
            if (nals.isEmpty()) return
            val out = if (frame.key) {
                val types = nals.map { it[0].toInt() and 0x1F }
                val list = ArrayList<ByteArray>(nals.size + 2)
                if (7 !in types) frame.sps?.let { if (it.isNotEmpty()) list.add(it) }
                if (8 !in types) frame.pps?.let { if (it.isNotEmpty()) list.add(it) }
                list.addAll(nals)
                list
            } else nals
            val timestamp = ((frame.ptsUs - hub.baseUs) * 9 / 100).toInt()
            track.lastPtsUs = frame.ptsUs
            track.lastRtpTs = timestamp
            for ((i, nal) in out.withIndex()) {
                if (nal.isEmpty()) continue
                sendNal(track, nal, timestamp, i == out.size - 1)
            }
        }

        private fun sendNal(track: Track, nal: ByteArray, timestamp: Int, marker: Boolean) {
            val maxPayload = 1400
            if (nal.size <= maxPayload) {
                val packet = ByteArray(12 + nal.size)
                writeRtpHeader(packet, 96, timestamp, marker, track.seq++, track.ssrc)
                System.arraycopy(nal, 0, packet, 12, nal.size)
                sendPacket(track, packet)
            } else {
                val nalHeader = nal[0].toInt() and 0xff
                val indicator = (nalHeader and 0xE0) or 28
                val type = nalHeader and 0x1F
                val step = maxPayload - 2
                var offset = 1
                while (offset < nal.size) {
                    val end = minOf(offset + step, nal.size)
                    val last = end == nal.size
                    val packet = ByteArray(12 + 2 + (end - offset))
                    writeRtpHeader(packet, 96, timestamp, marker && last, track.seq++, track.ssrc)
                    packet[12] = indicator.toByte()
                    packet[13] = ((if (offset == 1) 0x80 else 0) or (if (last) 0x40 else 0) or type).toByte()
                    System.arraycopy(nal, offset, packet, 14, end - offset)
                    sendPacket(track, packet)
                    offset = end
                }
            }
        }

        /** RFC 3640 AAC: one AU per RTP packet (16-bit AU header with 13-bit size + 3-bit index). */
        private fun sendAudioFrame(track: Track, frame: Frame) {
            val au = frame.data
            if (au.isEmpty() || au.size > 1400) return
            val timestamp = ((frame.ptsUs - hub.baseUs) * hub.audioSampleRate / 1_000_000L).toInt()
            track.lastPtsUs = frame.ptsUs
            track.lastRtpTs = timestamp
            val packet = ByteArray(12 + 4 + au.size)
            writeRtpHeader(packet, 97, timestamp, true, track.seq++, track.ssrc)
            packet[12] = 0
            packet[13] = 16
            val auHeader = au.size shl 3
            packet[14] = (auHeader shr 8).toByte()
            packet[15] = auHeader.toByte()
            System.arraycopy(au, 0, packet, 16, au.size)
            sendPacket(track, packet)
        }

        private fun writeRtpHeader(packet: ByteArray, payloadType: Int, timestamp: Int, marker: Boolean, seq: Int, ssrc: Int) {
            packet[0] = 0x80.toByte()
            packet[1] = ((if (marker) 0x80 else 0) or payloadType).toByte()
            packet[2] = (seq shr 8).toByte()
            packet[3] = seq.toByte()
            packet[4] = (timestamp shr 24).toByte()
            packet[5] = (timestamp shr 16).toByte()
            packet[6] = (timestamp shr 8).toByte()
            packet[7] = timestamp.toByte()
            packet[8] = (ssrc shr 24).toByte()
            packet[9] = (ssrc shr 16).toByte()
            packet[10] = (ssrc shr 8).toByte()
            packet[11] = ssrc.toByte()
        }

        private fun sendPacket(track: Track, packet: ByteArray) {
            track.packetCount++
            track.octetCount += packet.size - 12
            if (track.tcp) {
                synchronized(writeLock) {
                    output.write(0x24)
                    output.write(track.rtpChannel())
                    output.write((packet.size shr 8) and 0xff)
                    output.write(packet.size and 0xff)
                    output.write(packet)
                }
            } else {
                track.udpSocket?.send(DatagramPacket(packet, packet.size, track.clientAddress, track.clientRtpPort))
            }
        }

        private fun sendRtcpSr(track: Track) {
            val nowUs = System.nanoTime() / 1000
            val clockRate = if (track.isAudio) hub.audioSampleRate else 90_000
            val wallMs = if (track.lastPtsUs > 0) {
                System.currentTimeMillis() - (nowUs - track.lastPtsUs) / 1000
            } else {
                System.currentTimeMillis()
            }
            val rtpTs = if (track.lastPtsUs > 0) track.lastRtpTs else ((nowUs - hub.baseUs) * clockRate / 1_000_000L).toInt()
            val ntpSec = wallMs / 1000 + 2_208_988_800L
            val ntpFrac = ((wallMs % 1000) * 4_294_967_296L) / 1000
            val packet = ByteArray(28)
            packet[0] = 0x80.toByte()
            packet[1] = 200.toByte() // SR
            packet[3] = 6 // length in 32-bit words minus one
            writeInt(packet, 4, track.ssrc)
            writeInt(packet, 8, ntpSec.toInt())
            writeInt(packet, 12, ntpFrac.toInt())
            writeInt(packet, 16, rtpTs)
            writeInt(packet, 20, track.packetCount)
            writeInt(packet, 24, track.octetCount)
            if (track.tcp) {
                synchronized(writeLock) {
                    output.write(0x24)
                    output.write(track.rtcpChannel())
                    output.write(0)
                    output.write(28)
                    output.write(packet)
                    output.flush()
                }
            } else {
                track.udpRtcpSocket?.send(
                    DatagramPacket(packet, packet.size, track.clientAddress, track.clientRtpPort + 1),
                )
            }
        }

        private fun writeInt(buffer: ByteArray, offset: Int, value: Int) {
            buffer[offset] = (value shr 24).toByte()
            buffer[offset + 1] = (value shr 16).toByte()
            buffer[offset + 2] = (value shr 8).toByte()
            buffer[offset + 3] = value.toByte()
        }

        private fun respond(
            request: Request,
            code: Int,
            reason: String,
            headers: Map<String, String>,
            body: String = "",
        ) {
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val sb = StringBuilder()
            sb.append("RTSP/1.0 ").append(code).append(" ").append(reason).append("\r\n")
            sb.append("CSeq: ").append(request.headers["cseq"] ?: "0").append("\r\n")
            sb.append("Server: PhoneCam\r\n")
            for ((key, value) in headers) sb.append(key).append(": ").append(value).append("\r\n")
            sb.append("Content-Length: ").append(bodyBytes.size).append("\r\n\r\n")
            synchronized(writeLock) {
                output.write(sb.toString().toByteArray(Charsets.UTF_8))
                output.write(bodyBytes)
                output.flush()
            }
        }

        private fun cleanup() {
            for (track in listOfNotNull(videoTrack, audioTrack)) {
                track.playing = false
                track.queue?.let { if (track.isAudio) hub.leaveAudio(it) else hub.leave(it) }
                track.queue = null
                track.closeSockets()
            }
            runCatching { socket.close() }
        }
    }

    private fun baseUri(uri: String): String {
        val trimmed = uri.trimEnd('/')
        val idx = trimmed.lastIndexOf("/trackID=")
        return if (idx > 0) trimmed.substring(0, idx) else trimmed
    }

    private fun profileLevelId(sps: ByteArray): String {
        if (sps.size < 4) return "42c01f"
        return "%02x%02x%02x".format(sps[1], sps[2], sps[3])
    }

    companion object {
        private const val TAG = "PhoneCam"
    }
}
