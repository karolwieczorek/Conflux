package hypnagogia.conflux.node

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer

/**
 * One stream: a hardware H.264 encoder that takes the pictures of a screen of
 * [screenWidth] by [screenHeight] from its [surface] and hands them to [feed].
 * Its callbacks run on [handler], which is also where it is made and released.
 */
class ScreenEncoder(
    screenWidth: Int,
    screenHeight: Int,
    request: ImageRequest,
    private val feed: ImageFeed,
    private val handler: Handler,
    private val onFailure: (String) -> Unit,
) {
    private var codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val size: PictureSize
    val surface: Surface

    private var released = false
    private var begun = false
    private var firstPictureUs = -1L
    private val startedMs = SystemClock.elapsedRealtime()

    /** How long the pictures since the last report took from the screen to the end of the encoder. */
    private val delaysMs = ArrayList<Int>()

    init {
        val name = codec.name
        val video = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val limits = checkNotNull(video.videoCapabilities) { "the encoder $name takes no video" }
        // H.264 as it is used here takes only even sizes.
        val step = maxOf(2, limits.widthAlignment, limits.heightAlignment)
        size = PictureSize.fit(screenWidth, screenHeight, step, limits::isSizeSupported)
            ?: run {
                codec.release()
                throw IllegalStateException("the encoder $name takes no picture in the shape ${screenWidth}x$screenHeight")
            }
        val high = video.profileLevels.any { it.profile == CodecProfileLevel.AVCProfileHigh }

        var made: Surface? = null
        // The second round leaves out what an encoder may refuse and the image can do without.
        for (extras in listOf(true, false)) {
            try {
                codec.setCallback(Output(), handler)
                codec.configure(format(request, extras, high), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                made = codec.createInputSurface()
                codec.start()
                NodeLog.log(
                    "ENCODER",
                    "started name=\"$name\" screen=${screenWidth}x$screenHeight picture=${size.width}x${size.height} " +
                        "fps=${request.fps} kbps=${request.bitrateKbps} high_profile=$high extras=$extras",
                )
                break
            } catch (e: Exception) {
                // IllegalArgumentException and CodecException from the encoder.
                NodeLog.log("ENCODER", "failed name=\"$name\" picture=${size.width}x${size.height} extras=$extras error=\"$e\"")
                made?.release()
                made = null
                codec.release()
                if (!extras) throw e
                codec = MediaCodec.createByCodecName(name)
            }
        }
        surface = made!!
    }

    private fun format(request: ImageRequest, extras: Boolean, high: Boolean) =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, request.bitrateKbps * 1_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, request.fps)
            // One keyframe a second, as the node for Windows sends, so that a
            // remote that dropped pictures recovers quickly.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // B-frames would delay the picture.
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            // The screen gives up to 120 pictures a second.
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, request.fps.toFloat())
            // When the screen comes to rest, its last picture is encoded a few
            // times more and then no longer. That sharpens it, and it brings
            // the last picture also when the limit above had left it out.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, maxOf(100_000L, 1_500_000L / request.fps))
            if (extras) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                // Real-time priority, and no pictures held back.
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_LATENCY, 1)
                if (high) setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.AVCProfileHigh)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
        }

    val hasPicture: Boolean get() = firstPictureUs >= 0

    fun requestKeyframe() {
        if (released) return
        codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
    }

    /** The middle and the largest delay since the last call, for the log. */
    fun delays(): String {
        if (delaysMs.isEmpty()) return "none"
        delaysMs.sort()
        val text = "median=${delaysMs[delaysMs.size / 2]} max=${delaysMs.last()}"
        delaysMs.clear()
        return text
    }

    fun release() {
        if (released) return
        released = true
        try {
            codec.stop()
        } catch (_: IllegalStateException) {
        }
        codec.release()
        surface.release()
    }

    private inner class Output : MediaCodec.Callback() {
        override fun onInputBufferAvailable(from: MediaCodec, index: Int) = Unit

        override fun onOutputFormatChanged(from: MediaCodec, format: MediaFormat) {
            if (released || from !== codec) return
            NodeLog.log("ENCODER", "format=$format")
            val sets = listOf("csd-0", "csd-1").mapNotNull { format.getByteBuffer(it) }
            if (sets.isEmpty()) return
            val bytes = ByteArray(sets.sumOf { it.remaining() })
            var at = 0
            for (set in sets) {
                val length = set.remaining()
                set.duplicate().get(bytes, at, length)
                at += length
            }
            begin(bytes)
        }

        override fun onOutputBufferAvailable(from: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            // What was on its way when the encoder was released is of no use.
            if (released || from !== codec) return
            try {
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        // The parameter sets once more, or for the first time
                        // from an encoder that does not put them in the format.
                        begin(ByteArray(info.size).also { buffer.get(it) })
                    } else {
                        picture(buffer, info)
                    }
                }
                codec.releaseOutputBuffer(index, false)
            } catch (e: IllegalStateException) {
                fail("$e")
            }
        }

        override fun onError(from: MediaCodec, e: MediaCodec.CodecException) {
            if (released || from !== codec) return
            fail("${e.diagnosticInfo} ($e)")
        }
    }

    private fun begin(config: ByteArray) {
        if (begun) return
        begun = true
        feed.begin(size.width, size.height, config)
    }

    private fun picture(data: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (firstPictureUs < 0) {
            firstPictureUs = info.presentationTimeUs
            NodeLog.log("ENCODER", "first picture after_ms=${SystemClock.elapsedRealtime() - startedMs} bytes=${info.size}")
        }
        delaysMs += ((System.nanoTime() / 1_000 - info.presentationTimeUs) / 1_000).toInt()
        val keyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        val timestampMs = ((info.presentationTimeUs - firstPictureUs) / 1_000).toInt()
        feed.picture(Packet.Picture(keyframe, ImageProtocol.picture(keyframe, timestampMs, data)))
    }

    private fun fail(reason: String) {
        NodeLog.log("ENCODER", "ended error=\"$reason\"")
        onFailure(reason)
    }
}
