package com.reaccioncam.app.encode

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.util.Log

/** Avisos no fatales durante la preparación del audio. */
enum class AudioNotice {
    /** Se pidió audio del sistema pero falló; se graba con el micrófono. */
    INTERNAL_FAILED_USING_MIC,

    /** Se pidió micrófono pero falló; se sigue solo con el audio del sistema. */
    MIC_FAILED_USING_INTERNAL,

    /** No se pudo iniciar ninguna fuente de audio. */
    NO_AUDIO
}

/**
 * Captura audio del micrófono, del sistema (Android 10+) o de ambos a la vez
 * y lo codifica en AAC.
 *
 * - Micrófono: 48 kHz, mono, fuente VOICE_RECOGNITION (evita el procesado
 *   agresivo de MIC) con MIC como respaldo.
 * - Audio del sistema: 48 kHz estéreo con AudioPlaybackCaptureConfiguration.
 * - Mezcla: suma el audio del sistema (estéreo) con el micrófono en el centro.
 *
 * Las marcas de tiempo salen del número de muestras capturadas, no del reloj
 * del sistema, para que el audio no derive ni tiemble respecto al video.
 */
@SuppressLint("MissingPermission")
class AudioEncoder(
    mediaProjection: MediaProjection?,
    captureMic: Boolean,
    captureInternal: Boolean,
    private val muxer: Muxer,
    private val clock: RecordingClock,
    private val onError: (Throwable) -> Unit,
    private val onNotice: (AudioNotice) -> Unit = {}
) {

    private var internalRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var internalStereo = false
    private var outputChannels = 1
    private var trackIndex = -1

    private val codec: MediaCodec

    @Volatile
    private var running = true

    private val thread = Thread({ loop() }, "ReaccionCamAudio")

    init {
        var internalOk = false
        if (captureInternal) {
            val record = try {
                openInternal(mediaProjection)
            } catch (t: Throwable) {
                Log.e(TAG, "No se pudo iniciar la captura del audio del sistema", t)
                null
            }
            if (record != null) {
                internalRecord = record
                internalStereo = record.channelCount >= 2
                internalOk = true
                Log.d(
                    TAG,
                    "Audio del sistema listo: ${record.sampleRate} Hz, " +
                        "${record.channelCount} canales"
                )
            }
        }

        var micOk = false
        if (captureMic) {
            val record = try {
                openMic()
            } catch (t: Throwable) {
                Log.e(TAG, "No se pudo iniciar el micrófono", t)
                null
            }
            if (record != null) {
                micRecord = record
                micOk = true
            }
        }

        // Si el usuario pidió solo audio del sistema y este falla, se intenta
        // el micrófono para no quedarse sin sonido, pero se avisa siempre.
        var usedMicFallback = false
        if (captureInternal && !internalOk && !captureMic) {
            val record = try {
                openMic()
            } catch (t: Throwable) {
                Log.e(TAG, "Respaldo de micrófono no disponible", t)
                null
            }
            if (record != null) {
                micRecord = record
                micOk = true
                usedMicFallback = true
            }
        }

        val notice = when {
            captureInternal && !internalOk && (usedMicFallback || (captureMic && micOk)) ->
                AudioNotice.INTERNAL_FAILED_USING_MIC

            captureInternal && internalOk && captureMic && !micOk ->
                AudioNotice.MIC_FAILED_USING_INTERNAL

            !internalOk && !micOk -> AudioNotice.NO_AUDIO

            else -> null
        }

        if (!internalOk && !micOk) {
            onNotice(AudioNotice.NO_AUDIO)
            throw IllegalStateException("No se pudo iniciar ninguna fuente de audio")
        }
        if (notice != null) {
            onNotice(notice)
        }

        outputChannels = if (internalOk && internalStereo) 2 else 1
        val bitRate = if (outputChannels == 2) STEREO_BIT_RATE else MONO_BIT_RATE
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            SAMPLE_RATE,
            outputChannels
        ).apply {
            setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
        }

        val encoder = try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        } catch (t: Throwable) {
            stopAndReleaseRecords()
            throw t
        }
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
        } catch (t: Throwable) {
            try {
                encoder.release()
            } catch (_: Throwable) {
                // Ignorar.
            }
            stopAndReleaseRecords()
            throw t
        }
        codec = encoder

        val sources = buildList {
            if (internalOk) add("sistema")
            if (micOk) add("micrófono")
        }.joinToString("+")
        Log.d(
            TAG,
            "Audio listo: fuentes=$sources, $SAMPLE_RATE Hz, $outputChannels canales, " +
                "$bitRate bps, $internalStereo estéreo interno"
        )

        thread.start()
    }

    private fun openInternal(projection: MediaProjection?): AudioRecord {
        if (projection == null) {
            throw IllegalStateException("Sin sesión de captura de pantalla")
        }
        // Primero estéreo; si el dispositivo no lo permite, mono.
        return try {
            buildInternal(projection, stereo = true)
        } catch (t: Throwable) {
            Log.w(TAG, "Captura interna estéreo no disponible; probando mono", t)
            buildInternal(projection, stereo = false)
        }
    }

    private fun buildInternal(projection: MediaProjection, stereo: Boolean): AudioRecord {
        val channelMask = if (stereo) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        val channelCount = if (stereo) 2 else 1
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            throw IllegalStateException("Captura interna no soporta $SAMPLE_RATE Hz")
        }
        val bufferSize = maxOf(minBuf * 4, SAMPLE_RATE * channelCount * 2 / 5)
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(channelMask)
            .build()
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setAudioPlaybackCaptureConfig(config)
            .build()
        startRecord(record)
        return record
    }

    private fun openMic(): AudioRecord {
        var lastError: Throwable? = null
        for (source in MIC_SOURCES) {
            try {
                val record = buildMic(source)
                Log.d(TAG, "Micrófono listo: fuente=$source, ruta=${describeRoute(record)}")
                return record
            } catch (t: Throwable) {
                Log.w(TAG, "No se pudo abrir el micrófono con fuente $source", t)
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("Micrófono no disponible")
    }

    private fun buildMic(source: Int): AudioRecord {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            throw IllegalStateException("Micrófono no soporta $SAMPLE_RATE Hz")
        }
        val bufferSize = maxOf(minBuf * 4, SAMPLE_RATE * 2 / 5)
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setAudioSource(source)
            .build()
        startRecord(record)
        return record
    }

    private fun startRecord(record: AudioRecord) {
        try {
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("AudioRecord no quedó inicializado")
            }
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord no empezó a grabar")
            }
        } catch (t: Throwable) {
            try {
                record.release()
            } catch (_: Throwable) {
                // Ignorar.
            }
            throw t
        }
    }

    private fun describeRoute(record: AudioRecord): String {
        return try {
            val device = record.routedDevice
            if (device == null) "desconocida" else "tipo ${device.type} (${device.productName})"
        } catch (_: Throwable) {
            "desconocida"
        }
    }

    fun stop() {
        running = false
        stopQuietly(internalRecord)
        stopQuietly(micRecord)
        try {
            thread.join(5000)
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
    }

    private fun stopAndReleaseRecords() {
        stopQuietly(internalRecord)
        stopQuietly(micRecord)
        releaseQuietly(internalRecord)
        releaseQuietly(micRecord)
        internalRecord = null
        micRecord = null
    }

    private fun stopQuietly(record: AudioRecord?) {
        if (record == null) return
        try {
            record.stop()
        } catch (_: Throwable) {
            // Puede no estar grabando.
        }
    }

    private fun releaseQuietly(record: AudioRecord?) {
        if (record == null) return
        try {
            record.release()
        } catch (_: Throwable) {
            // Ignorar.
        }
    }

    private fun loop() {
        val info = MediaCodec.BufferInfo()
        val useInternal = internalRecord != null
        val useMic = micRecord != null
        val channels = outputChannels
        val internalBuf = if (useInternal) {
            ShortArray(CHUNK_FRAMES * if (internalStereo) 2 else 1)
        } else {
            null
        }
        val micBuf = if (useMic) ShortArray(CHUNK_FRAMES) else null
        val mixBuf = ShortArray(CHUNK_FRAMES * channels)
        var firstPtsUs = -1L
        var totalFrames = 0L
        var lastQueuedPtsUs = 0L
        try {
            while (running) {
                if (useInternal) {
                    readFully(internalRecord!!, internalBuf!!, internalBuf.size)
                }
                if (useMic) {
                    readFully(micRecord!!, micBuf!!, micBuf.size)
                }
                if (!running) break
                if (clock.isPaused) continue

                val frames = CHUNK_FRAMES
                if (firstPtsUs < 0L) {
                    val nowUs = clock.presentationTimeUs(System.nanoTime())
                    val chunkUs = frames.toLong() * 1_000_000L / SAMPLE_RATE
                    firstPtsUs = (nowUs - chunkUs).coerceAtLeast(0L)
                }

                when {
                    useInternal && useMic -> {
                        if (internalStereo && channels == 2) {
                            for (i in 0 until frames) {
                                val mic = micBuf!![i] * MIC_MIX_GAIN
                                val left = internalBuf!![i * 2] * INTERNAL_MIX_GAIN + mic
                                val right = internalBuf[i * 2 + 1] * INTERNAL_MIX_GAIN + mic
                                mixBuf[i * 2] = clampSample(left)
                                mixBuf[i * 2 + 1] = clampSample(right)
                            }
                        } else {
                            for (i in 0 until frames) {
                                val value = internalBuf!![i] * INTERNAL_MIX_GAIN +
                                    micBuf!![i] * MIC_MIX_GAIN
                                mixBuf[i] = clampSample(value)
                            }
                        }
                    }

                    useInternal -> {
                        System.arraycopy(internalBuf!!, 0, mixBuf, 0, frames * channels)
                    }

                    else -> {
                        System.arraycopy(micBuf!!, 0, mixBuf, 0, frames)
                    }
                }

                val ptsUs = firstPtsUs + totalFrames * 1_000_000L / SAMPLE_RATE
                feed(mixBuf, frames, ptsUs)
                lastQueuedPtsUs = ptsUs
                totalFrames += frames
                drain(info, 0L)
            }

            val eosIndex = codec.dequeueInputBuffer(10_000L)
            if (eosIndex >= 0) {
                codec.queueInputBuffer(
                    eosIndex,
                    0,
                    0,
                    lastQueuedPtsUs,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            drainUntilEos(info)
        } catch (t: Throwable) {
            if (running) {
                onError(t)
            } else {
                Log.d(TAG, "Captura de audio detenida")
            }
        } finally {
            stopQuietly(internalRecord)
            stopQuietly(micRecord)
            releaseQuietly(internalRecord)
            releaseQuietly(micRecord)
        }
    }

    private fun readFully(record: AudioRecord, buf: ShortArray, samples: Int) {
        var got = 0
        while (got < samples && running) {
            val read = record.read(buf, got, samples - got)
            if (read < 0) {
                throw IllegalStateException("AudioRecord devolvió error $read")
            }
            if (read == 0) {
                Thread.sleep(2)
                continue
            }
            got += read
        }
    }

    private fun clampSample(value: Float): Short {
        return when {
            value >= 32767f -> Short.MAX_VALUE
            value <= -32768f -> Short.MIN_VALUE
            else -> value.toInt().toShort()
        }
    }

    private fun feed(samples: ShortArray, frames: Int, basePtsUs: Long) {
        val channels = outputChannels
        var frameOffset = 0
        while (frameOffset < frames && running) {
            val index = codec.dequeueInputBuffer(10_000L)
            if (index < 0) return
            val buffer = codec.getInputBuffer(index) ?: return
            buffer.clear()
            val capacityFrames = buffer.remaining() / (channels * 2)
            val count = minOf(capacityFrames, frames - frameOffset)
            if (count <= 0) return
            val start = frameOffset * channels
            val sampleCount = count * channels
            for (i in 0 until sampleCount) {
                val value = samples[start + i].toInt()
                buffer.put((value and 0xFF).toByte())
                buffer.put(((value shr 8) and 0xFF).toByte())
            }
            val bytes = sampleCount * 2
            val pts = basePtsUs + frameOffset.toLong() * 1_000_000L / SAMPLE_RATE
            codec.queueInputBuffer(index, 0, bytes, pts, 0)
            frameOffset += count
        }
    }

    @SuppressLint("WrongConstant")
    private fun drain(info: MediaCodec.BufferInfo, waitUs: Long): Boolean {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, waitUs)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFormat = codec.outputFormat
                    Log.d(
                        TAG,
                        "AAC listo: ${outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)} Hz, " +
                            "${outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)} canales"
                    )
                    trackIndex = muxer.addTrack(outFormat, false)
                }

                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && info.size > 0 && trackIndex >= 0 &&
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    ) {
                        muxer.writeSampleData(trackIndex, buffer, info)
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        return true
                    }
                }
            }
        }
    }

    private fun drainUntilEos(info: MediaCodec.BufferInfo) {
        val deadline = System.nanoTime() + 4_000_000_000L
        while (System.nanoTime() < deadline) {
            if (drain(info, 10_000L)) return
        }
    }

    companion object {
        private const val TAG = "AudioEncoder"
        private const val SAMPLE_RATE = 48_000
        private const val CHUNK_FRAMES = 960 // 20 ms
        private const val STEREO_BIT_RATE = 160_000
        private const val MONO_BIT_RATE = 128_000
        private const val MAX_INPUT_SIZE = 32_768

        /** En la mezcla se baja un poco cada fuente para dejar margen sin clipping. */
        private const val INTERNAL_MIX_GAIN = 0.80f
        private const val MIC_MIX_GAIN = 0.85f

        /** VOICE_RECOGNITION suele evitar el procesado agresivo de MIC. */
        private val MIC_SOURCES = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
    }
}
