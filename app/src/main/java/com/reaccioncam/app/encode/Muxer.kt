package com.reaccioncam.app.encode

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * Envoltura de MediaMuxer segura para escritura desde varios hilos.
 * Guarda muestras hasta que estén disponibles todas las pistas necesarias.
 */
class Muxer(fd: FileDescriptor, expectAudio: Boolean) {

    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var videoTrack = -1
    private var audioTrack = -1
    private var needsAudio = expectAudio
    private var started = false
    private var released = false

    private class PendingSample(
        val trackIndex: Int,
        val data: ByteArray,
        val info: MediaCodec.BufferInfo
    )

    private val pending = ArrayDeque<PendingSample>()

    @Synchronized
    fun addTrack(format: MediaFormat, isVideo: Boolean): Int {
        if (released) return -1
        val index = muxer.addTrack(format)
        if (isVideo) {
            videoTrack = index
        } else {
            audioTrack = index
        }
        maybeStart()
        return index
    }

    /** Permite continuar sin audio si el micrófono o la captura fallaron. */
    @Synchronized
    fun skipAudio() {
        needsAudio = false
        maybeStart()
    }

    @Synchronized
    fun writeSampleData(trackIndex: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (released || trackIndex < 0) return
        if (!started) {
            if (pending.size >= MAX_PENDING) pending.removeFirst()
            val copy = ByteArray(info.size)
            val duplicate = buffer.duplicate()
            duplicate.position(info.offset)
            duplicate.limit(info.offset + info.size)
            duplicate.get(copy)
            val infoCopy = MediaCodec.BufferInfo()
            infoCopy.set(0, info.size, info.presentationTimeUs, info.flags)
            pending.addLast(PendingSample(trackIndex, copy, infoCopy))
            return
        }
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        muxer.writeSampleData(trackIndex, buffer, info)
    }

    /** Detiene el muxer. Devuelve true si llegó a escribir un MP4 válido. */
    @Synchronized
    fun stop(): Boolean {
        if (released) return started
        released = true
        val wasStarted = started
        if (started) {
            try {
                muxer.stop()
            } catch (_: Throwable) {
                // Archivo incompleto o ya detenido.
            }
        }
        try {
            muxer.release()
        } catch (_: Throwable) {
            // Ignorar.
        }
        return wasStarted
    }

    private fun maybeStart() {
        if (started || released) return
        if (videoTrack < 0) return
        if (needsAudio && audioTrack < 0) return
        muxer.start()
        started = true
        while (pending.isNotEmpty()) {
            val sample = pending.removeFirst()
            val buffer = ByteBuffer.wrap(sample.data)
            muxer.writeSampleData(sample.trackIndex, buffer, sample.info)
        }
    }

    companion object {
        private const val MAX_PENDING = 120
    }
}
