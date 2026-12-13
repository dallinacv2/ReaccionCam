package com.reaccioncam.app.encode

/**
 * Reloj de grabación que descuenta el tiempo en pausa, de modo que el video
 * final no tenga huecos cuando el usuario pausa.
 *
 * Guarda los intervalos de pausa para poder corregir las marcas de tiempo de
 * los cuadros capturados por MediaProjection: cada cuadro sabe cuánto tiempo
 * de pausa había transcurrido cuando se capturó.
 */
class RecordingClock {

    private val lock = Any()
    private var startNs = 0L
    private val pauses = ArrayList<LongArray>()

    @Volatile
    var isPaused = false
        private set

    fun start(now: Long = System.nanoTime()) {
        synchronized(lock) {
            startNs = now
            pauses.clear()
            isPaused = false
        }
    }

    fun pause(now: Long = System.nanoTime()) {
        synchronized(lock) {
            if (!isPaused) {
                isPaused = true
                pauses.add(longArrayOf(now, -1L))
            }
        }
    }

    fun resume(now: Long = System.nanoTime()) {
        synchronized(lock) {
            if (isPaused) {
                isPaused = false
                val last = pauses.lastOrNull()
                if (last != null && last[1] < 0L) {
                    last[1] = now
                }
            }
        }
    }

    /** Tiempo de grabación (sin pausas) para un instante del reloj del sistema. */
    fun presentationTimeNs(now: Long = System.nanoTime()): Long {
        synchronized(lock) {
            return (now - startNs - pausedBeforeLocked(now)).coerceAtLeast(0L)
        }
    }

    fun presentationTimeUs(now: Long = System.nanoTime()): Long {
        return presentationTimeNs(now) / 1000L
    }

    /** Pausa acumulada antes de la marca de tiempo de un cuadro, en microsegundos. */
    fun pausedBeforeUs(rawPtsUs: Long): Long {
        synchronized(lock) {
            return pausedBeforeLocked(rawPtsUs * 1000L) / 1000L
        }
    }

    fun elapsedMs(now: Long = System.nanoTime()): Long {
        synchronized(lock) {
            val elapsed = now - startNs - pausedBeforeLocked(now)
            return (elapsed / 1_000_000L).coerceAtLeast(0L)
        }
    }

    private fun pausedBeforeLocked(now: Long): Long {
        var total = 0L
        for (interval in pauses) {
            val start = interval[0]
            if (start >= now) break
            val end = if (interval[1] < 0L) now else interval[1]
            total += (minOf(end, now) - start).coerceAtLeast(0L)
        }
        return total
    }
}
