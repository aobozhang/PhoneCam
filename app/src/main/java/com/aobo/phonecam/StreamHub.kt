package com.aobo.phonecam

import java.util.concurrent.BlockingQueue

class Frame(val data: ByteArray, val key: Boolean, val ptsUs: Long) {
    var sps: ByteArray? = null
    var pps: ByteArray? = null
}

/** Fan-out of encoded access units to RTSP sessions, with a GOP cache for instant start. */
class StreamHub {
    /** Shared CLOCK_MONOTONIC origin (µs) so video and audio RTP timestamps share a timebase. */
    val baseUs: Long = System.nanoTime() / 1000
    val audioSampleRate = 48_000

    @Volatile
    var audioEnabled = false

    private val lock = java.lang.Object()

    @Volatile
    var sps: ByteArray? = null
        private set

    @Volatile
    var pps: ByteArray? = null
        private set

    private val gop = ArrayDeque<Frame>()
    private val clients = ArrayList<BlockingQueue<Frame>>()

    @Volatile
    var audioConfig: ByteArray? = null
        private set

    private val audioCache = ArrayDeque<Frame>()
    private val audioClients = ArrayList<BlockingQueue<Frame>>()

    fun setParameterSets(sps: ByteArray?, pps: ByteArray?) = synchronized(lock) {
        if (sps != null) this.sps = sps
        if (pps != null) this.pps = pps
        lock.notifyAll()
    }

    fun awaitParameterSets(timeoutMs: Long): Boolean = synchronized(lock) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while ((sps == null || pps == null) && System.currentTimeMillis() < deadline) {
            lock.wait((deadline - System.currentTimeMillis()).coerceAtLeast(1))
        }
        sps != null && pps != null
    }

    fun reset() = synchronized(lock) {
        sps = null
        pps = null
        audioConfig = null
        gop.clear()
        audioCache.clear()
    }

    fun push(frame: Frame) = synchronized(lock) {
        if (frame.key) {
            frame.sps = sps
            frame.pps = pps
            gop.clear()
        }
        gop.addLast(frame)
        while (gop.size > 120) gop.removeFirst()
        val it = clients.iterator()
        while (it.hasNext()) {
            if (!it.next().offer(frame)) it.remove()
        }
    }

    fun join(queue: BlockingQueue<Frame>): List<Frame> = synchronized(lock) {
        clients.add(queue)
        gop.toList()
    }

    fun leave(queue: BlockingQueue<Frame>) = synchronized(lock) {
        clients.remove(queue)
    }

    fun setAudioConfig(config: ByteArray?) = synchronized(lock) {
        audioConfig = config
        lock.notifyAll()
    }

    fun awaitAudioConfig(timeoutMs: Long): ByteArray? = synchronized(lock) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (audioConfig == null && System.currentTimeMillis() < deadline) {
            lock.wait((deadline - System.currentTimeMillis()).coerceAtLeast(1))
        }
        audioConfig
    }

    fun pushAudio(frame: Frame) = synchronized(lock) {
        audioCache.addLast(frame)
        while (audioCache.size > 4) audioCache.removeFirst()
        val it = audioClients.iterator()
        while (it.hasNext()) {
            if (!it.next().offer(frame)) it.remove()
        }
    }

    fun joinAudio(queue: BlockingQueue<Frame>): List<Frame> = synchronized(lock) {
        audioClients.add(queue)
        audioCache.toList()
    }

    fun leaveAudio(queue: BlockingQueue<Frame>) = synchronized(lock) {
        audioClients.remove(queue)
    }
}

object H264 {
    /** Splits an Annex-B access unit into NAL units (start codes removed). */
    fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        var start = -1
        var i = 0
        while (i + 2 < data.size) {
            val scLen = when {
                data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte() -> 3
                i + 3 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                else -> 0
            }
            if (scLen > 0) {
                if (start >= 0) result.add(data.copyOfRange(start, i))
                i += scLen
                start = i
            } else {
                i++
            }
        }
        if (start in 0 until data.size) result.add(data.copyOfRange(start, data.size))
        return result.filter { it.isNotEmpty() }
    }
}
