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
import kotlin.math.min

/**
 * Captura audio del micrófono o del sistema (Android 10+) y lo codifica en AAC.
 */
@SuppressLint("MissingPermission")
class AudioEncoder(
    mediaProjection: MediaProjection?,
    useInternalAudio: Boolean,
    private val muxer: Muxer,
    private val clock: RecordingClock,
    private val onError: (Throwable) -> Unit
) {

    private val codec: MediaCodec
    private val audioRecord: AudioRecord
    private var trackIndex = -1

    @Volatile private var running = true

    private val thread = Thread({ loop() }, "ReaccionCamAudio")

    init {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            SAMPLE_RATE,
            CHANNELS
        ).apply {
            setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = (minBuffer * 2).coerceAtLeast(8192)

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val builder = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufferSize)

        if (useInternalAudio && mediaProjection != null) {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            builder.setAudioPlaybackCaptureConfig(captureConfig)
        } else {
            builder.setAudioSource(MediaRecorder.AudioSource.MIC)
        }

        audioRecord = builder.build()
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            abortInit()
            throw IllegalStateException("No se pudo iniciar la captura de audio")
        }

        // Se inicia aquí para detectar fallos (p. ej. audio del sistema bloqueado)
        // de forma síncrona y poder cambiar a micrófono o grabar sin audio.
        try {
            audioRecord.startRecording()
        } catch (t: Throwable) {
            abortInit()
            throw t
        }
        if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            abortInit()
            throw IllegalStateException("No se pudo iniciar la captura de audio")
        }

        thread.start()
    }

    private fun abortInit() {
        try {
            audioRecord.release()
        } catch (_: Throwable) {
            // Ignorar.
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

    fun stop() {
        running = false
        try {
            audioRecord.stop()
        } catch (_: Throwable) {
            // Puede no estar grabando.
        }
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

    private fun loop() {
        val pcm = ByteArray(READ_SIZE)
        val info = MediaCodec.BufferInfo()
        var lastPtsUs = 0L
        try {
            while (running) {
                val read = audioRecord.read(pcm, 0, pcm.size)
                if (read < 0) {
                    if (running) {
                        onError(IllegalStateException("AudioRecord devolvió error $read"))
                    }
                    break
                }
                if (read == 0) {
                    Thread.sleep(5)
                    continue
                }
                val now = System.nanoTime()
                if (clock.isPaused) continue
                val basePtsUs = clock.presentationTimeUs(now)
                feed(pcm, read, basePtsUs)
                drain(info, 0L)
                lastPtsUs = basePtsUs
            }

            val eosIndex = codec.dequeueInputBuffer(10_000L)
            if (eosIndex >= 0) {
                codec.queueInputBuffer(
                    eosIndex,
                    0,
                    0,
                    lastPtsUs,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            drainUntilEos(info)
        } catch (t: Throwable) {
            if (running) onError(t)
        } finally {
            try {
                audioRecord.stop()
            } catch (_: Throwable) {
                // Ignorar.
            }
            try {
                audioRecord.release()
            } catch (_: Throwable) {
                // Ignorar.
            }
        }
    }

    private fun feed(pcm: ByteArray, length: Int, basePtsUs: Long) {
        var offset = 0
        while (offset < length && running) {
            val index = codec.dequeueInputBuffer(10_000L)
            if (index < 0) return
            val buffer = codec.getInputBuffer(index) ?: return
            buffer.clear()
            val chunk = min(buffer.remaining(), length - offset)
            buffer.put(pcm, offset, chunk)
            val pts = basePtsUs + offset.toLong() * 1_000_000L / BYTES_PER_SECOND
            codec.queueInputBuffer(index, 0, chunk, pts, 0)
            offset += chunk
        }
    }

    @SuppressLint("WrongConstant")
    private fun drain(info: MediaCodec.BufferInfo, waitUs: Long): Boolean {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, waitUs)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    trackIndex = muxer.addTrack(codec.outputFormat, false)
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
        private const val SAMPLE_RATE = 44_100
        private const val CHANNELS = 1
        private const val BIT_RATE = 128_000
        private const val MAX_INPUT_SIZE = 16384
        private const val READ_SIZE = 4096
        private const val BYTES_PER_SECOND = SAMPLE_RATE * CHANNELS * 2
    }
}
