package com.aobo.phonecam

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.util.Range
import android.util.Size

/** Active video settings shared by the pipeline and ONVIF profile. */
object StreamConfig {
    @Volatile
    var width: Int = 1280

    @Volatile
    var height: Int = 720

    @Volatile
    var fps: Int = 15

    @Volatile
    var bitrate: Int = 2_000_000

    @Volatile
    var rotation: Int = 0

    @Volatile
    var mirror: Boolean = false
}

data class VideoPreset(
    val width: Int,
    val height: Int,
    val label: String,
    val fpsOptions: List<Int>,
)

/** Detects which resolutions / frame rates this device can actually capture and hardware-encode. */
object Capabilities {
    // shortcut: 4K through SurfaceTexture fails on this qcom HAL (camera error 4), so the GL path stays <=1080p;
    // the direct camera->encoder path supports 4K. Upgrade when a device is verified for 4K on GL.
    private val STANDARD_SIZES = listOf(
        Size(3840, 2160) to "4K",
        Size(1920, 1080) to "1080p",
        Size(1280, 720) to "720p",
        Size(960, 540) to "540p",
        Size(640, 360) to "360p",
    )
    private val FPS_CANDIDATES = listOf(30, 24, 15)

    private val LEVELS = listOf(
        Triple(1620, 40_500, MediaCodecInfo.CodecProfileLevel.AVCLevel3),
        Triple(3600, 108_000, MediaCodecInfo.CodecProfileLevel.AVCLevel31),
        Triple(5120, 216_000, MediaCodecInfo.CodecProfileLevel.AVCLevel32),
        Triple(8192, 245_760, MediaCodecInfo.CodecProfileLevel.AVCLevel4),
        Triple(8192, 245_760, MediaCodecInfo.CodecProfileLevel.AVCLevel41),
        Triple(8704, 522_240, MediaCodecInfo.CodecProfileLevel.AVCLevel42),
        Triple(22_080, 589_824, MediaCodecInfo.CodecProfileLevel.AVCLevel5),
        Triple(36_864, 983_040, MediaCodecInfo.CodecProfileLevel.AVCLevel51),
        Triple(36_864, 2_073_600, MediaCodecInfo.CodecProfileLevel.AVCLevel52),
    )

    private class CameraInfo(val sizes: Set<Size>, val fpsRanges: List<Range<Int>>)

    @Volatile
    private var cachedCaps: MediaCodecInfo.CodecCapabilities? = null

    @Volatile
    private var cachedBitrateMax: Int? = null

    /** Output dimensions after applying rotation (90/270 swap width and height). */
    fun outputSize(width: Int, height: Int, rotation: Int): Size =
        if (((rotation % 360) + 360) % 360 == 90 || ((rotation % 360) + 360) % 360 == 270) Size(height, width) else Size(width, height)

    /** True when the frame needs OpenGL (rotation, mirror or OSD); otherwise camera can feed the encoder directly. */
    fun needsGl(rotation: Int, mirror: Boolean, osdActive: Boolean): Boolean =
        (((rotation % 360) + 360) % 360 != 0) || mirror || osdActive

    /** Presets ordered high→low that both the selected camera and a hardware AVC encoder support. */
    fun presets(context: Context, preferFront: Boolean, rotation: Int = 0, useGl: Boolean = true): List<VideoPreset> {
        val camera = cameraInfo(context, preferFront) ?: return emptyList()
        val caps = encoderCapabilities() ?: return emptyList()
        val video = caps.videoCapabilities ?: return emptyList()
        val profiles = caps.profileLevels ?: emptyArray()
        return STANDARD_SIZES.mapNotNull { (size, label) ->
            if (size !in camera.sizes) return@mapNotNull null
            if (useGl && size.width > 1920) return@mapNotNull null
            val out = outputSize(size.width, size.height, rotation)
            if (!video.isSizeSupported(out.width, out.height)) return@mapNotNull null
            val encoderFps = video.getSupportedFrameRatesFor(out.width, out.height) ?: return@mapNotNull null
            val fpsOptions = FPS_CANDIDATES.filter { fps ->
                camera.fpsRanges.any { fps >= it.lower && fps <= it.upper } &&
                    fps >= encoderFps.lower && fps <= encoderFps.upper &&
                    levelSupported(profiles, out.width, out.height, fps)
            }
            if (fpsOptions.isEmpty()) null else VideoPreset(size.width, size.height, label, fpsOptions)
        }
    }

    fun recommendedBitrate(width: Int, height: Int, fps: Int): Int {
        val pixelsPerSec = width.toLong() * height * fps
        val bpp = if (width >= 3000) 0.05 else 0.12
        val minimum = if (width <= 640) 800_000L else 1_500_000L
        var bitrate = maxOf((pixelsPerSec * bpp).toLong(), minimum).coerceAtMost(12_000_000L)
        bitrate = ((bitrate + 50_000) / 100_000) * 100_000
        val max = encoderMaxBitrate()
        if (max != null) bitrate = bitrate.coerceAtMost(max.toLong())
        return bitrate.toInt()
    }

    /** AVC level constant needed for the given resolution and frame rate. */
    fun requiredLevel(width: Int, height: Int, fps: Int): Int {
        val frameSize = ((width + 15) / 16) * ((height + 15) / 16)
        val macroblocksPerSec = frameSize * fps
        return LEVELS.firstOrNull { frameSize <= it.first && macroblocksPerSec <= it.second }?.third
            ?: MediaCodecInfo.CodecProfileLevel.AVCLevel52
    }

    private fun levelSupported(profiles: Array<MediaCodecInfo.CodecProfileLevel>, width: Int, height: Int, fps: Int): Boolean {
        val need = requiredLevel(width, height, fps)
        val baseline = profiles.filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline }
        return baseline.isEmpty() || baseline.any { it.level >= need }
    }

    private fun cameraInfo(context: Context, preferFront: Boolean): CameraInfo? {
        return try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ids = manager.cameraIdList
            if (ids.isEmpty()) return null
            val targetFacing = if (preferFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val id = ids.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == targetFacing
            } ?: ids.first()
            val characteristics = manager.getCameraCharacteristics(id)
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = (map?.getOutputSizes(SurfaceTexture::class.java)
                ?: map?.getOutputSizes(ImageFormat.JPEG)
                ?: emptyArray()).toSet()
            val fpsRanges = (characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?: emptyArray()).toList()
            CameraInfo(sizes, fpsRanges)
        } catch (e: Exception) {
            null
        }
    }

    @Synchronized
    private fun encoderCapabilities(): MediaCodecInfo.CodecCapabilities? {
        cachedCaps?.let { return it }
        return try {
            val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
                it.isEncoder && it.supportedTypes.any { type -> type.equals("video/avc", ignoreCase = true) }
            }
            val hardware = encoders.firstOrNull {
                !it.name.startsWith("OMX.google") && !it.name.contains("software", ignoreCase = true) &&
                    !it.name.startsWith("c2.android")
            } ?: encoders.firstOrNull()
            val caps = hardware?.getCapabilitiesForType("video/avc")
            cachedCaps = caps
            cachedBitrateMax = caps?.videoCapabilities?.bitrateRange?.upper
            caps
        } catch (e: Exception) {
            null
        }
    }

    private fun encoderMaxBitrate(): Int? {
        if (cachedBitrateMax == null) encoderCapabilities()
        return cachedBitrateMax
    }

    /** Snapshot resolution capped at 1080p, same aspect ratio as the video stream. */
    fun snapshotSize(videoWidth: Int, videoHeight: Int): Size {
        val snapshotWidth = minOf(videoWidth, 1920)
        val snapshotHeight = (snapshotWidth.toLong() * videoHeight / videoWidth).toInt()
        return Size(snapshotWidth, snapshotHeight)
    }
}
