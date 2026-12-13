package com.reaccioncam.app.encode

import android.media.MediaCodec
import android.media.MediaCodecInfo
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
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()
        thread.start()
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
    }
}
