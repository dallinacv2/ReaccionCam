package com.reaccioncam.app.encode

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.view.Surface

/**
 * Codificador H.264. En el modo de cámara flotante recibe directamente los
 * cuadros de la captura de pantalla (VirtualDisplay) y ajusta las marcas de
 * tiempo para que las pausas no dejen huecos.
 */
class VideoEncoder(
    width: Int,
    height: Int,
    fps: Int,
    bitrate: Int,
    private val muxer: Muxer,
    private val clock: RecordingClock? = null,
    private val onError: (Throwable) -> Unit
) {

    private val codec: MediaCodec
    val inputSurface: Surface

    private var trackIndex = -1
    @Volatile private var running = true
    private var eosSignaled = false
    private var firstPtsUs = -1L
    private var lastWrittenPtsUs = -1L
    private var loggedFirstSample = false

    private val thread = Thread({ drainLoop() }, "ReaccionCamVideo")

    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEYFRAME_SECONDS)
        }

        // Se busca un codificador H.264 que acepte la superficie y, si puede,
        // se activa el modo de tasa variable: en pantallas con poco movimiento
        // gasta bastante menos que el CBR sin perder calidad visible.
        val encoderInfo = findAvcEncoder()
        val vbr = encoderInfo != null && supportsVbr(encoderInfo)
        if (vbr) {
            format.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
        }

        codec = if (encoderInfo != null) {
            MediaCodec.createByCodecName(encoderInfo.name)
        } else {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()
        android.util.Log.d(
            TAG,
            "Video $width x $height @${bitrate / 1000} kbps, " +
                "modo ${if (vbr) "VBR" else "CBR"}, keyframe ${KEYFRAME_SECONDS}s"
        )
        thread.start()
    }

    private fun findAvcEncoder(): MediaCodecInfo? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (info in list.codecInfos) {
            if (!info.isEncoder) continue
            val avc = info.supportedTypes.firstOrNull {
                it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
            } ?: continue
            val caps = try {
                info.getCapabilitiesForType(avc)
            } catch (_: Throwable) {
                continue
            }
            if (caps.colorFormats.contains(
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
            ) {
                return info
            }
        }
        return null
    }

    private fun supportsVbr(info: MediaCodecInfo): Boolean {
        return try {
            info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                .encoderCapabilities
                .isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
        } catch (_: Throwable) {
            false
        }
    }

    fun stop() {
        running = false
        try {
            thread.join(6000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            codec.stop()
        } catch (_: Throwable) {
            // Ignorar.
        }
        try {
            codec.release()
        } catch (_: Throwable) {
            // Ignorar.
        }
        try {
            inputSurface.release()
        } catch (_: Throwable) {
            // Ignorar.
        }
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        var eosReceived = false
        var eosDeadline = 0L
        try {
            while (!eosReceived) {
                if (!running && !eosSignaled) {
                    try {
                        codec.signalEndOfInputStream()
                    } catch (_: Throwable) {
                        // Puede fallar si el códec ya se detuvo.
                    }
                    eosSignaled = true
                    eosDeadline = System.nanoTime() + EOS_TIMEOUT_NS
                }

                val index = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        trackIndex = muxer.addTrack(codec.outputFormat, true)
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 && trackIndex >= 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            val recClock = clock
                            if (recClock != null) {
                                if (firstPtsUs < 0) firstPtsUs = info.presentationTimeUs
                                // Las marcas ya vienen del reloj de grabación,
                                // que descuenta el tiempo en pausa; aquí solo se
                                // normaliza el origen.
                                info.presentationTimeUs = (
                                    info.presentationTimeUs - firstPtsUs
                                    ).coerceAtLeast(0L)
                            }
                            muxer.writeSampleData(trackIndex, buffer, info)
                            if (!loggedFirstSample) {
                                loggedFirstSample = true
                                android.util.Log.d(
                                    TAG,
                                    "Primer cuadro de video: pts=" +
                                        "${info.presentationTimeUs} us"
                                )
                            }
                            if (lastWrittenPtsUs >= 0L) {
                                val delta = info.presentationTimeUs - lastWrittenPtsUs
                                if (delta in 1..999L) {
                                    android.util.Log.w(
                                        TAG,
                                        "Los cuadros llegan cada $delta us: " +
                                            "las marcas de tiempo parecen estar " +
                                            "en microsegundos en vez de nanosegundos"
                                    )
                                }
                            }
                            lastWrittenPtsUs = info.presentationTimeUs
                        }
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            eosReceived = true
                        }
                    }
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (eosSignaled && System.nanoTime() > eosDeadline) {
                            break
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            onError(t)
        }
    }

    companion object {
        private const val TAG = "VideoEncoder"
        private const val EOS_TIMEOUT_NS = 5_000_000_000L
        private const val KEYFRAME_SECONDS = 5
    }
}
