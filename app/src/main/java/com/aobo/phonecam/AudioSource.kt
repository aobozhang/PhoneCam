package com.aobo.phonecam

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log

/** Microphone -> AAC-LC encoder pushing audio access units to [hub]. */
class AudioSource(private val hub: StreamHub) {
    private var record: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @SuppressLint("MissingPermission")
    fun start() {
        val sampleRate = hub.audioSampleRate
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) throw IllegalStateException("AudioRecord not supported")
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer, 4096) * 2,
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("AudioRecord init failed")
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        rec.startRecording()
        c.start()
        record = rec
        codec = c
        running = true
        thread = Thread({ loop(rec, c, sampleRate) }, "audio-source").apply { start() }
    }

    private fun loop(rec: AudioRecord, c: MediaCodec, sampleRate: Int) {
        val pcm = ByteArray(4096)
        val info = MediaCodec.BufferInfo()
        var baseUs = -1L
        var samples = 0L
        try {
            while (running) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n <= 0) continue
                if (baseUs < 0) baseUs = System.nanoTime() / 1000
                var offset = 0
                while (offset < n) {
                    val inIndex = c.dequeueInputBuffer(10_000)
                    if (inIndex < 0) break
                    val buffer = c.getInputBuffer(inIndex) ?: break
                    buffer.clear()
                    val size = minOf(buffer.remaining(), n - offset)
                    buffer.put(pcm, offset, size)
                    val chunkPts = baseUs + ((samples + offset / 2) * 1_000_000L / sampleRate)
                    c.queueInputBuffer(inIndex, 0, size, chunkPts, 0)
                    offset += size
                }
                samples += n / 2
                while (true) {
                    val outIndex = c.dequeueOutputBuffer(info, 0)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val csd = c.outputFormat.getByteBuffer("csd-0")
                            if (csd != null) {
                                val config = ByteArray(csd.remaining())
                                csd.get(config)
                                hub.setAudioConfig(config)
                            }
                        }
                        outIndex >= 0 -> {
                            val buffer = c.getOutputBuffer(outIndex)
                            if (buffer != null && info.size > 0) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                val data = ByteArray(info.size)
                                buffer.get(data)
                                c.releaseOutputBuffer(outIndex, false)
                                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    hub.pushAudio(Frame(data, false, info.presentationTimeUs))
                                }
                            } else {
                                c.releaseOutputBuffer(outIndex, false)
                            }
                        }
                        else -> break
                    }
                }
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "audio loop failed", e)
        }
    }

    fun stop() {
        running = false
        runCatching { record?.stop() }
        thread?.join(500)
        runCatching { record?.release() }
        runCatching {
            codec?.stop()
            codec?.release()
        }
        record = null
        codec = null
    }

    companion object {
        private const val TAG = "PhoneCam"
        private const val BITRATE = 64_000
    }
}
