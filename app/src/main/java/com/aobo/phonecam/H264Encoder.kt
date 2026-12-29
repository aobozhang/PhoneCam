package com.aobo.phonecam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import android.view.Surface

/** Hardware H.264 encoder fed by a camera Surface; pushes access units to [hub]. */
class H264Encoder(
    private val hub: StreamHub,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
) {
    private var codec: MediaCodec? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    lateinit var inputSurface: Surface
        private set

    fun start() {
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, Capabilities.requiredLevel(width, height, fps))
        }
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = c.createInputSurface()
        c.start()
        codec = c
        running = true
        thread = Thread({ drain(c) }, "encoder-drain").apply { start() }
    }

    private fun getByteArray(format: MediaFormat, key: String): ByteArray? {
        val buffer = format.getByteBuffer(key) ?: return null
        val data = ByteArray(buffer.remaining())
        buffer.get(data)
        return data
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val index = c.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = c.outputFormat
                        hub.setParameterSets(getByteArray(f, "csd-0"), getByteArray(f, "csd-1"))
                    }
                    index >= 0 -> {
                        val buffer = c.getOutputBuffer(index)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val data = ByteArray(info.size)
                            buffer.get(data)
                            c.releaseOutputBuffer(index, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                val nals = H264.splitAnnexB(data)
                                hub.setParameterSets(
                                    nals.firstOrNull { (it[0].toInt() and 0x1f) == 7 },
                                    nals.firstOrNull { (it[0].toInt() and 0x1f) == 8 },
                                )
                            } else {
                                hub.push(Frame(data, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0, info.presentationTimeUs))
                            }
                        } else {
                            c.releaseOutputBuffer(index, false)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "encoder drain failed", e)
        }
    }

    fun stop() {
        running = false
        thread?.join(500)
        runCatching {
            codec?.stop()
            codec?.release()
        }
        codec = null
    }

    companion object {
        private const val TAG = "PhoneCam"
    }
}
