package com.reaccioncam.app.gl

import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Motor de composición: recibe la cámara y la pantalla como texturas OES,
 * las dibuja en un mismo cuadro (cámara arriba/abajo + pantalla) y lo envía
 * a la superficie de vista previa y/o a la superficie del codificador.
 */
class Compositor(private val callbacks: Callbacks? = null) {

    interface Callbacks {
        fun onError(t: Throwable)
    }

    private val glThread = HandlerThread("ReaccionCamGL")
    private var glHandler: Handler? = null

    private lateinit var eglCore: EglCore
    private lateinit var program: TextureProgram

    private var cameraTexId = 0
    private var screenTexId = 0
    private var cameraTexture: SurfaceTexture? = null
    private var screenTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private var screenSurface: Surface? = null

    @Volatile private var cameraFrameAvailable = false
    @Volatile private var screenFrameAvailable = false
    @Volatile private var cameraHasFrame = false
    @Volatile private var screenHasFrame = false

    @Volatile private var cameraTexWidth = 1280
    @Volatile private var cameraTexHeight = 720
    @Volatile private var screenTexWidth = 1080
    @Volatile private var screenTexHeight = 1920

    private val cameraMatrix = FloatArray(16)
    private val screenMatrix = FloatArray(16)

    private var previewSurface: WindowSurface? = null
    @Volatile private var previewWidth = 0
    @Volatile private var previewHeight = 0
    private var encoderSurface: WindowSurface? = null

    @Volatile private var outWidth = 1080
    @Volatile private var outHeight = 1920
    @Volatile private var cameraFraction = 0.34f
    @Volatile private var cameraOnTop = true
    @Volatile private var fillScreen = false
    @Volatile private var mirrorCamera = true

    @Volatile private var previewEnabled = false
    @Volatile private var encodingEnabled = false
    @Volatile private var paused = false
    @Volatile private var cameraOnly = false
    @Volatile private var encodeFromScreen = false
    @Volatile private var cornerRadiusPx = 0f
    @Volatile private var presentationTimeProvider: (() -> Long)? = null
    private var lastPresentationTimeNs = 0L

    @Volatile private var running = false
    private var initError: Throwable? = null
    private var loggedCameraMatrix = false
    private var loggedScreenMatrix = false
    private var firstPreviewFrameLogged = false

    /**
     * Bucle propio de render a ~30 fps. No usa Choreographer porque el vsync
     * puede dejar de llegar cuando la app está en segundo plano, y la
     * grabación debe continuar mientras el usuario usa otra app.
     */
    private var frameErrors = 0

    private val renderRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            val frameStartNs = System.nanoTime()
            try {
                render()
                frameErrors = 0
            } catch (t: Throwable) {
                // Un fallo puntual (por ejemplo al cambiar el tamaño de la
                // ventana) no debe matar el bucle: si el bucle se detiene, la
                // imagen de la cámara queda congelada hasta reiniciar todo.
                frameErrors++
                android.util.Log.w(
                    TAG,
                    "Fallo dibujando el cuadro ($frameErrors)",
                    t
                )
                if (frameErrors >= 120) {
                    running = false
                    callbacks?.onError(t)
                    return
                }
            }
            val elapsedMs = (System.nanoTime() - frameStartNs) / 1_000_000L
            glHandler?.postDelayed(this, (FRAME_INTERVAL_MS - elapsedMs).coerceAtLeast(1L))
        }
    }

    fun start() {
        val startNs = System.nanoTime()
        glThread.start()
        val handler = Handler(glThread.looper)
        glHandler = handler
        val latch = CountDownLatch(1)
        handler.post {
            try {
                eglCore = EglCore()
                android.util.Log.d(TAG, "EGL listo")
                eglCore.makeSetupCurrent()
                program = TextureProgram()
                android.util.Log.d(TAG, "Shader listo")
                cameraTexId = GlUtil.createOesTexture()
                cameraTexture = SurfaceTexture(cameraTexId).apply {
                    setDefaultBufferSize(cameraTexWidth, cameraTexHeight)
                    setOnFrameAvailableListener {
                        cameraFrameAvailable = true
                    }
                }
                cameraSurface = Surface(cameraTexture)
                running = true
                handler.post(renderRunnable)
                android.util.Log.d(
                    TAG,
                    "Motor listo en ${(System.nanoTime() - startNs) / 1_000_000} ms"
                )
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "Fallo inicializando OpenGL", t)
                initError = t
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(4, TimeUnit.SECONDS)) {
            android.util.Log.e(TAG, "Tiempo de espera agotado iniciando OpenGL")
            glThread.quitSafely()
            throw RuntimeException("Tiempo de espera agotado iniciando OpenGL")
        }
        initError?.let {
            glThread.quitSafely()
            throw it
        }
    }

    fun getCameraSurface(): Surface? {
        val handler = glHandler ?: return null
        if (Looper.myLooper() == handler.looper) return cameraSurface
        val latch = CountDownLatch(1)
        var surface: Surface? = null
        handler.post {
            surface = cameraSurface
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        return surface
    }

    fun setCameraSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        cameraTexWidth = width
        cameraTexHeight = height
        // Debe fijarse antes de que la cámara conecte su productor.
        runOnGlAndWait {
            try {
                cameraTexture?.setDefaultBufferSize(width, height)
            } catch (_: Throwable) {
                // La textura puede no existir todavía.
            }
        }
    }

    fun createScreenCapture(width: Int, height: Int): Surface? {
        val handler = glHandler ?: return null
        val latch = CountDownLatch(1)
        var result: Surface? = null
        handler.post {
            try {
                releaseScreenCaptureInternal()
                eglCore.makeSetupCurrent()
                screenTexId = GlUtil.createOesTexture()
                screenTexture = SurfaceTexture(screenTexId).apply {
                    setDefaultBufferSize(width, height)
                    setOnFrameAvailableListener { screenFrameAvailable = true }
                }
                screenSurface = Surface(screenTexture)
                screenTexWidth = width
                screenTexHeight = height
                screenHasFrame = false
                result = screenSurface
            } catch (t: Throwable) {
                callbacks?.onError(t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        return result
    }

    fun releaseScreenCapture() {
        runOnGl { releaseScreenCaptureInternal() }
    }

    /** Ajusta el tamaño de la captura de pantalla sin recrear la textura. */
    fun updateScreenCaptureSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        screenTexWidth = width
        screenTexHeight = height
        runOnGl {
            try {
                screenTexture?.setDefaultBufferSize(width, height)
            } catch (_: Throwable) {
                // La captura puede estar cerrándose.
            }
        }
    }

    private fun releaseScreenCaptureInternal() {
        // La Surface la libera el servicio; aquí solo soltamos la textura.
        screenSurface = null
        screenTexture?.release()
        screenTexture = null
        screenTexId = 0
        screenHasFrame = false
        screenFrameAvailable = false
    }

    fun attachPreview(surface: Surface, viewWidth: Int, viewHeight: Int) {
        runOnGlAndWait {
            try {
                previewSurface?.release()
                previewSurface = WindowSurface(eglCore, surface)
                previewWidth = viewWidth.coerceAtLeast(2)
                previewHeight = viewHeight.coerceAtLeast(2)
                previewEnabled = true
                firstPreviewFrameLogged = false
                android.util.Log.d(
                    TAG,
                    "Vista previa adjuntada ${previewWidth}x${previewHeight} " +
                        "camera=${cameraTexWidth}x$cameraTexHeight"
                )
            } catch (t: Throwable) {
                // Un fallo de vista previa no debe interrumpir una grabación.
                android.util.Log.e(TAG, "No se pudo adjuntar la vista previa", t)
            }
        }
    }

    fun detachPreview() {
        runOnGlAndWait {
            previewEnabled = false
            try {
                previewSurface?.release()
            } catch (_: Throwable) {
                // Ignorar.
            }
            previewSurface = null
        }
    }

    /**
     * Actualiza el tamaño lógico de la vista previa sin recrear la superficie
     * EGL. Recrearla en cada cambio de tamaño (al arrastrar el tirador) hacía
     * que la imagen se congelara.
     */
    fun updatePreviewSize(width: Int, height: Int) {
        previewWidth = width.coerceAtLeast(2)
        previewHeight = height.coerceAtLeast(2)
    }

    fun startEncoding(surface: Surface, width: Int, height: Int, ptsProvider: () -> Long) {
        runOnGlAndWait {
            try {
                outWidth = width
                outHeight = height
                encoderSurface = WindowSurface(eglCore, surface)
                presentationTimeProvider = ptsProvider
                lastPresentationTimeNs = 0L
                encodingEnabled = true
            } catch (t: Throwable) {
                callbacks?.onError(t)
            }
        }
    }

    fun stopEncoding() {
        runOnGlAndWait {
            encodingEnabled = false
            presentationTimeProvider = null
            encoderSurface?.release()
            encoderSurface = null
        }
    }

    fun setPaused(value: Boolean) {
        paused = value
    }

    fun setLayout(cameraTop: Boolean, fraction: Float, fill: Boolean) {
        runOnGl {
            cameraOnTop = cameraTop
            cameraFraction = fraction.coerceIn(0.15f, 0.6f)
            fillScreen = fill
        }
    }

    fun setMirror(mirror: Boolean) {
        runOnGl { mirrorCamera = mirror }
    }

    /** Modo cámara flotante: dibuja solo la cámara llenando la vista. */
    fun setCameraOnly(enabled: Boolean) {
        runOnGl { cameraOnly = enabled }
    }

    /**
     * Modo de grabación de pantalla completa: la captura del sistema ya incluye
     * la cámara flotante, así que el video se toma directamente de ella.
     */
    fun setEncodeFromScreen(enabled: Boolean) {
        runOnGl { encodeFromScreen = enabled }
    }

    /** Radio de las esquinas redondeadas de la cámara flotante, en píxeles. */
    fun setCornerRadius(px: Float) {
        runOnGl { cornerRadiusPx = px }
    }

    fun release() {
        running = false
        glHandler?.post {
            try {
                previewEnabled = false
                encodingEnabled = false
                previewSurface?.release()
                previewSurface = null
                encoderSurface?.release()
                encoderSurface = null
                releaseScreenCaptureInternal()
                cameraSurface?.release()
                cameraSurface = null
                cameraTexture?.release()
                cameraTexture = null
                eglCore.release()
            } catch (_: Throwable) {
                // Ignorar errores al liberar.
            } finally {
                glThread.quitSafely()
            }
        }
    }

    private fun runOnGl(block: () -> Unit) {
        val handler = glHandler ?: return
        if (Looper.myLooper() == handler.looper) {
            block()
            return
        }
        handler.post {
            try {
                block()
            } catch (t: Throwable) {
                callbacks?.onError(t)
            }
        }
    }

    private fun runOnGlAndWait(block: () -> Unit) {
        val handler = glHandler ?: return
        if (Looper.myLooper() == handler.looper) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                block()
            } catch (t: Throwable) {
                callbacks?.onError(t)
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun render() {
        eglCore.makeSetupCurrent()
        if (cameraFrameAvailable) {
            try {
                cameraTexture?.updateTexImage()
                cameraTexture?.getTransformMatrix(cameraMatrix)
                cameraHasFrame = true
                if (!loggedCameraMatrix) {
                    loggedCameraMatrix = true
                    android.util.Log.d(
                        "Compositor",
                        "cam size=${cameraTexWidth}x${cameraTexHeight} matrix=" +
                            cameraMatrix.joinToString(",")
                    )
                }
            } catch (_: Throwable) {
                // El productor puede estar detenido.
            }
            cameraFrameAvailable = false
        }
        if (screenFrameAvailable) {
            try {
                screenTexture?.updateTexImage()
                screenTexture?.getTransformMatrix(screenMatrix)
                screenHasFrame = true
                if (!loggedScreenMatrix) {
                    loggedScreenMatrix = true
                    android.util.Log.d(
                        "Compositor",
                        "screen size=${screenTexWidth}x${screenTexHeight} matrix=" +
                            screenMatrix.joinToString(",")
                    )
                }
            } catch (_: Throwable) {
                // El productor puede estar detenido.
            }
            screenFrameAvailable = false
        }

        if (!previewEnabled && !encodingEnabled) return

        if (encodingEnabled && !paused) {
            val target = encoderSurface
            if (target != null) {
                // eglPresentationTimeANDROID trabaja en NANOSEGUNDOS. Si se
                // pasan microsegundos, todos los cuadros quedan amontonados al
                // inicio y el video se ve como una sola foto congelada.
                val ptsNs = presentationTimeProvider?.invoke() ?: 0L
                val safePtsNs = if (ptsNs > lastPresentationTimeNs) {
                    ptsNs
                } else {
                    lastPresentationTimeNs + 1_000_000L
                }
                lastPresentationTimeNs = safePtsNs
                if (encodeFromScreen) {
                    drawScreenCapture(target, outWidth, outHeight)
                } else {
                    drawScene(target, outWidth, outHeight, letterbox = false)
                }
                target.setPresentationTime(safePtsNs)
                target.swapBuffers()
            }
        }

        if (previewEnabled) {
            val target = previewSurface
            if (target != null && previewWidth > 0 && previewHeight > 0) {
                drawScene(target, previewWidth, previewHeight, letterbox = !cameraOnly)
                target.swapBuffers()
                if (!firstPreviewFrameLogged) {
                    firstPreviewFrameLogged = true
                    android.util.Log.d(
                        TAG,
                        "Primer cuadro de vista previa (cameraHasFrame=$cameraHasFrame)"
                    )
                }
            }
        }
    }

    private fun drawScene(
        surface: WindowSurface,
        viewportWidth: Int,
        viewportHeight: Int,
        letterbox: Boolean
    ) {
        surface.makeCurrent()
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
        GLES20.glClearColor(0f, 0f, 0f, if (cameraOnly) 0f else 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        if (cameraOnly) {
            drawCameraOnly(viewportWidth, viewportHeight)
            return
        }

        if (letterbox) {
            val scale = min(
                viewportWidth.toFloat() / outWidth,
                viewportHeight.toFloat() / outHeight
            )
            val width = (outWidth * scale).toInt().coerceAtLeast(2)
            val height = (outHeight * scale).toInt().coerceAtLeast(2)
            val x = (viewportWidth - width) / 2
            val y = (viewportHeight - height) / 2
            GLES20.glViewport(x, y, width, height)
        }

        drawLayout(outWidth, outHeight)
    }

    /**
     * Dibuja la captura de pantalla completa tal cual: el sistema ya incluye la
     * cámara flotante en ella, así que es lo único que necesita el video.
     */
    private fun drawScreenCapture(surface: WindowSurface, width: Int, height: Int) {
        surface.makeCurrent()
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (!screenHasFrame || screenTexId == 0) return
        val shown = shownSize(screenMatrix, screenTexWidth, screenTexHeight)
        drawCover(
            screenTexId,
            screenMatrix,
            RectF(0f, 0f, width.toFloat(), height.toFloat()),
            shown.first,
            shown.second,
            false,
            width,
            height
        )
    }

    private fun drawCameraOnly(width: Int, height: Int) {
        if (!cameraHasFrame || cameraTexId == 0) return
        val shown = shownSize(cameraMatrix, cameraTexWidth, cameraTexHeight)
        drawCover(
            cameraTexId,
            cameraMatrix,
            RectF(0f, 0f, width.toFloat(), height.toFloat()),
            shown.first,
            shown.second,
            mirrorCamera,
            width,
            height,
            cornerRadiusPx
        )
    }

    private fun drawLayout(width: Int, height: Int) {
        val cameraHeight = (height * cameraFraction).toInt().coerceAtLeast(2)
        val cameraRect: RectF
        val screenRect: RectF
        if (cameraOnTop) {
            cameraRect = RectF(0f, 0f, width.toFloat(), cameraHeight.toFloat())
            screenRect = RectF(
                0f,
                cameraHeight.toFloat(),
                width.toFloat(),
                height.toFloat()
            )
        } else {
            screenRect = RectF(
                0f,
                0f,
                width.toFloat(),
                (height - cameraHeight).toFloat()
            )
            cameraRect = RectF(
                0f,
                (height - cameraHeight).toFloat(),
                width.toFloat(),
                height.toFloat()
            )
        }

        if (screenHasFrame && screenTexId != 0) {
            val shown = shownSize(screenMatrix, screenTexWidth, screenTexHeight)
            if (fillScreen) {
                drawCover(
                    screenTexId,
                    screenMatrix,
                    screenRect,
                    shown.first,
                    shown.second,
                    false,
                    width,
                    height
                )
            } else {
                val fitted = fitRect(screenRect, shown.first, shown.second)
                program.draw(
                    screenTexId,
                    screenMatrix,
                    fitted,
                    1f,
                    1f,
                    width,
                    height
                )
            }
        }

        if (cameraHasFrame && cameraTexId != 0) {
            val shown = shownSize(cameraMatrix, cameraTexWidth, cameraTexHeight)
            if (fillScreen) {
                drawCover(
                    cameraTexId,
                    cameraMatrix,
                    cameraRect,
                    shown.first,
                    shown.second,
                    mirrorCamera,
                    width,
                    height
                )
            } else {
                // Sin recorte: se ve el encuadre completo de la cámara.
                val fitted = fitRect(cameraRect, shown.first, shown.second)
                program.draw(
                    cameraTexId,
                    cameraMatrix,
                    fitted,
                    if (mirrorCamera) -1f else 1f,
                    1f,
                    width,
                    height
                )
            }
        }
    }

    /** Tamaño que ocupa la imagen ya orientada por la matriz de la SurfaceTexture. */
    private fun shownSize(matrix: FloatArray, width: Int, height: Int): Pair<Int, Int> {
        return if (axesSwapped(matrix)) {
            Pair(height, width)
        } else {
            Pair(width, height)
        }
    }

    /**
     * La matriz de la SurfaceTexture puede rotar la imagen 90°. En ese caso el
     * ancho del búfer corresponde a la altura mostrada: hay que intercambiar
     * los ejes al recortar y al espejar.
     */
    private fun axesSwapped(matrix: FloatArray): Boolean {
        return kotlin.math.abs(matrix[4]) > kotlin.math.abs(matrix[0])
    }

    private fun drawCover(
        textureId: Int,
        matrix: FloatArray,
        rect: RectF,
        sourceWidth: Int,
        sourceHeight: Int,
        mirror: Boolean,
        viewportWidth: Int,
        viewportHeight: Int,
        cornerRadiusPx: Float = 0f
    ) {
        val rectAspect = rect.width() / rect.height()
        val sourceAspect = sourceWidth.toFloat() / sourceHeight.toFloat()

        var uvX: Float
        val uvY: Float
        if (rectAspect > sourceAspect) {
            // El destino es más ancho: se recorta arriba y abajo.
            uvX = 1f
            uvY = sourceAspect / rectAspect
        } else {
            // El destino es más alto: se recorta a los lados.
            uvX = rectAspect / sourceAspect
            uvY = 1f
        }
        // Espejo horizontal (selfie): se niega el eje X de la pantalla.
        if (mirror) uvX = -uvX

        program.draw(
            textureId,
            matrix,
            rect,
            uvX,
            uvY,
            viewportWidth,
            viewportHeight,
            cornerRadiusPx
        )
    }

    private fun fitRect(rect: RectF, sourceWidth: Int, sourceHeight: Int): RectF {
        val sourceAspect = sourceWidth.toFloat() / sourceHeight.toFloat()
        val rectAspect = rect.width() / rect.height()
        return if (rectAspect > sourceAspect) {
            val width = rect.height() * sourceAspect
            RectF(
                rect.centerX() - width / 2f,
                rect.top,
                rect.centerX() + width / 2f,
                rect.bottom
            )
        } else {
            val height = rect.width() / sourceAspect
            RectF(
                rect.left,
                rect.centerY() - height / 2f,
                rect.right,
                rect.centerY() + height / 2f
            )
        }
    }

    companion object {
        private const val TAG = "Compositor"
        private const val FRAME_INTERVAL_MS = 33L
    }
}
