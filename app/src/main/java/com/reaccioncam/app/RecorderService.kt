package com.reaccioncam.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.reaccioncam.app.camera.CameraController
import com.reaccioncam.app.encode.AudioEncoder
import com.reaccioncam.app.encode.AudioNotice
import com.reaccioncam.app.encode.Muxer
import com.reaccioncam.app.encode.RecordingClock
import com.reaccioncam.app.encode.VideoEncoder
import com.reaccioncam.app.gl.Compositor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Servicio en primer plano que muestra la cámara flotante y el botón de control
 * sobre otras apps, y graba la pantalla con el audio elegido.
 *
 * El video se graba capturando la pantalla tal cual: la cámara flotante aparece
 * en la grabación en la misma posición y tamaño en que el usuario la coloca.
 */
class RecorderService : LifecycleService() {

    companion object {
        private const val TAG = "RecorderService"

        const val ACTION_SHOW_OVERLAY = "com.reaccioncam.app.SHOW_OVERLAY"
        const val ACTION_HIDE_OVERLAY = "com.reaccioncam.app.HIDE_OVERLAY"
        const val ACTION_PREPARE_PROJECTION = "com.reaccioncam.app.PREPARE_PROJECTION"
        const val ACTION_START_RECORDING = "com.reaccioncam.app.START_RECORDING"
        const val ACTION_TOGGLE_PAUSE = "com.reaccioncam.app.TOGGLE_PAUSE"
        const val ACTION_STOP = "com.reaccioncam.app.STOP"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        /** Preferencias compartidas con la interfaz (audio elegido, etc.). */
        const val PREFS_NAME = "reaccioncam"
        const val PREF_AUDIO_MIC = "audio_mic"
        const val PREF_AUDIO_INTERNAL = "audio_internal"

        private const val CHANNEL_ID = "floating"
        private const val NOTIFICATION_ID = 42
        private const val FPS = 30

        /**
         * 5 Mbps: el texto de las apps se ve nítido pero el archivo pesa un
         * tercio menos que a 8 Mbps. Con el modo VBR de los codificadores
         * actuales, una pantalla con poco movimiento gasta todavía menos.
         */
        private const val BITRATE = 5_000_000

        private const val DOT_DP = 42
        private const val ACTION_DP = 40
        private const val GAP_DP = 6

        /** Intervalo mínimo entre actualizaciones de la ventana (~60 Hz). */
        private const val LAYOUT_INTERVAL_NS = 16_000_000L
    }

    enum class State { IDLE, PREPARING, RECORDING, PAUSED, STOPPING }

    /** Tamaños predefinidos de la cámara flotante. */
    enum class CameraPreset { SMALL, LARGE, WIDE_TOP }

    interface Listener {
        fun onStateChanged(state: State)
        fun onOverlayChanged(visible: Boolean)
        fun onError(message: String)

        /** Avisa del zoom máximo que permite la cámara activa. */
        fun onZoomChanged(maxZoom: Float, current: Float) = Unit
    }

    inner class LocalBinder : Binder() {
        fun getService(): RecorderService = this@RecorderService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()

    private var compositor: Compositor? = null
    private var cameraController: CameraController? = null
    private var maxZoom = 1f

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var overlayVisible = false
        private set

    private var useMic = true
    private var useInternalAudio = false
    private var cameraWidthFraction = 0.32f
    private var zoomRatio = 1f
    private var cameraReady = false

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var projectionActive = false
    private var projectionSize: Pair<Int, Int>? = null
    private var screenSpaceSurface: Surface? = null
    private var muxer: Muxer? = null
    private var videoEncoder: VideoEncoder? = null
    private var audioEncoder: AudioEncoder? = null
    private var clock: RecordingClock? = null
    /** Aviso de audio de la grabación en curso, visible en la notificación. */
    private var recordingNotice: String? = null
    private var encoderOutputSize: Pair<Int, Int>? = null
    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var foregroundStarted = false
    private var foregroundTypes = 0
    private var tearingDown = false

    private var windowManager: WindowManager? = null
    private var cameraRoot: FrameLayout? = null
    private var cameraTexture: TextureView? = null
    private var cameraGrip: View? = null
    private var cameraParams: WindowManager.LayoutParams? = null
    private var cameraJavaSurface: Surface? = null
    private var bubbleRoot: LinearLayout? = null
    private var bubbleDot: FrameLayout? = null
    private var bubbleIcon: ImageView? = null
    private var bubblePauseIcon: ImageView? = null
    private var bubblePauseButton: View? = null
    private var bubbleStopButton: View? = null
    private var bubbleCloseButton: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleExpanded = false

    private var lastLayoutAtNs = 0L
    private var lastAppliedRadius = -1f

    private val collapseRunnable = Runnable { setBubbleExpanded(false) }
    private val gripHideRunnable = Runnable { cameraGrip?.animate()?.alpha(0f)?.setDuration(250) }

    private val density: Float
        get() = resources.displayMetrics.density

    private fun dp(value: Int): Int = (value * density).roundToInt()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Recupera el audio elegido si el servicio se vuelve a crear.
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        useMic = prefs.getBoolean(PREF_AUDIO_MIC, true)
        useInternalAudio = prefs.getBoolean(PREF_AUDIO_INTERNAL, false)
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_SHOW_OVERLAY -> {
                startForegroundNow(projection = false, mic = false)
                showOverlayInternal()
            }

            ACTION_HIDE_OVERLAY -> hideOverlayInternal()

            // Pide el permiso de captura UNA vez (al activar la cámara) y deja
            // la sesión abierta para que el botón flotante solo grabe.
            ACTION_PREPARE_PROJECTION -> {
                startForegroundNow(projection = true, mic = wantsAudio())
                if (!foregroundStarted) return START_NOT_STICKY
                val data = getProjectionData(intent)
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                if (!overlayVisible) showOverlayInternal()
                if (data == null) {
                    notifyError(getString(R.string.projection_denied))
                    return START_NOT_STICKY
                }
                if (!prepareProjection(resultCode, data)) {
                    notifyError(getString(R.string.projection_denied))
                }
            }

            ACTION_START_RECORDING -> {
                startForegroundNow(projection = true, mic = wantsAudio())
                if (!foregroundStarted) return START_NOT_STICKY
                // Si la sesión ya está preparada, se graba de inmediato; si no,
                // se usa el permiso que acompañe a esta orden.
                if (!projectionActive) {
                    if (!overlayVisible) showOverlayInternal()
                    val data = getProjectionData(intent)
                    if (data == null) {
                        notifyError(getString(R.string.projection_denied))
                        stopRecordingInternal()
                        return START_NOT_STICKY
                    }
                    val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                    if (!prepareProjection(resultCode, data)) {
                        notifyError(getString(R.string.projection_denied))
                        return START_NOT_STICKY
                    }
                }
                beginRecordingSession()
            }

            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_STOP -> stopRecordingInternal()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        overlayVisible = false
        if (state != State.IDLE) {
            teardown(keepFile = true)
        }
        tearDownOverlay()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // API para la interfaz
    // ---------------------------------------------------------------------

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onStateChanged(state)
        listener.onOverlayChanged(overlayVisible)
        listener.onZoomChanged(maxZoom, zoomRatio)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun isRecording(): Boolean {
        return state == State.PREPARING || state == State.RECORDING || state == State.PAUSED
    }

    fun elapsedMs(): Long = clock?.elapsedMs() ?: 0L

    fun flipCamera() {
        cameraController?.flip()
    }

    /** Zoom digital de la cámara activa (1x = sin recorte). */
    fun setZoom(ratio: Float) {
        val requested = if (ratio.isFinite()) {
            ratio.coerceAtLeast(1f)
        } else {
            1f
        }
        // Antes de que la cámara esté lista no se conoce el máximo; se guarda
        // el valor y se aplica (ya recortado) cuando arranque.
        zoomRatio = if (cameraReady) {
            requested.coerceAtMost(maxZoom.coerceAtLeast(1f))
        } else {
            requested.coerceAtMost(10f)
        }
        if (cameraReady) {
            cameraController?.setZoom(zoomRatio)
        }
        notifyZoomChanged()
    }

    val maxZoomRatio: Float
        get() = maxZoom

    private fun notifyZoomChanged() {
        val max = maxZoom
        val current = zoomRatio
        Log.d(TAG, "Zoom máximo %.2f, actual %.2f".format(max, current))
        mainHandler.post {
            listeners.forEach { listener ->
                try {
                    listener.onZoomChanged(max, current)
                } catch (t: Throwable) {
                    Log.w(TAG, "Fallo avisando del zoom", t)
                }
            }
        }
    }

    fun setCameraWidthFraction(fraction: Float) {
        cameraWidthFraction = fraction.coerceIn(0.2f, 1f)
        val root = cameraRoot ?: return
        val params = cameraParams ?: return
        val (screenW, screenH) = screenSize()
        // Se conserva la proporción actual de la ventana; así una franja
        // ancha sigue siendo ancha al cambiar el ancho.
        val aspect = if (params.width > 0 && params.height > 0) {
            params.height.toFloat() / params.width.toFloat()
        } else {
            16f / 9f
        }
        var width = (screenW * cameraWidthFraction).toInt()
        var height = (width * aspect).roundToInt()
        val maxHeight = (screenH * 0.95f).toInt()
        if (height > maxHeight) {
            height = maxHeight
            width = (height / aspect).roundToInt()
        }
        params.width = width
        params.height = height
        clampPosition(params, screenW, screenH)
        flushWindowLayout(root, params)
        updateCornerRadius(width, height)
    }

    /** Aplica un tamaño predefinido a la cámara flotante. */
    fun applyCameraPreset(preset: CameraPreset) {
        val root = cameraRoot ?: return
        val params = cameraParams ?: return
        val (screenW, screenH) = screenSize()
        applyPresetInternal(root, params, preset, screenW, screenH)
    }

    /**
     * Mueve y redimensiona la ventana limitando la frecuencia de
     * actualizaciones: con muchos eventos de arrastre, actualizar la ventana
     * en cada uno saturaba el compositor y congelaba la vista previa.
     */
    private fun requestWindowLayout(root: View, params: WindowManager.LayoutParams) {
        val wm = windowManager ?: return
        val now = System.nanoTime()
        if (now - lastLayoutAtNs < LAYOUT_INTERVAL_NS) return
        lastLayoutAtNs = now
        try {
            wm.updateViewLayout(root, params)
        } catch (_: Throwable) {
            // La ventana puede estar siendo retirada.
        }
    }

    private fun flushWindowLayout(root: View, params: WindowManager.LayoutParams) {
        val wm = windowManager ?: return
        lastLayoutAtNs = System.nanoTime()
        try {
            wm.updateViewLayout(root, params)
        } catch (_: Throwable) {
            // La ventana puede estar siendo retirada.
        }
    }

    /** Micrófono, audio del sistema o los dos a la vez. */
    private fun wantsAudio(): Boolean = useMic || useInternalAudio

    fun setAudioOptions(mic: Boolean, internal: Boolean) {
        val changed = useMic != mic || useInternalAudio != internal
        useMic = mic
        useInternalAudio = internal
        // El tipo de servicio en primer plano debe incluir micrófono cuando se
        // va a usar AudioRecord (también para la captura del audio interno).
        if (changed && foregroundStarted) {
            startForegroundNow(projection = projectionActive, mic = wantsAudio())
        }
    }

    fun togglePause() {
        when (state) {
            State.RECORDING -> {
                // La captura sigue activa; solo se dejan de enviar cuadros y el
                // reloj descuenta la pausa. Así no hace falta volver a pedir el
                // permiso de pantalla (una sola vez por sesión).
                clock?.pause()
                compositor?.setPaused(true)
                setState(State.PAUSED)
            }

            State.PAUSED -> {
                clock?.resume()
                compositor?.setPaused(false)
                setState(State.RECORDING)
            }

            else -> Unit
        }
        updateBubble()
        updateNotification()
    }

    fun stopRecording() {
        stopRecordingInternal()
    }

    // ---------------------------------------------------------------------
    // Cámara flotante y botón
    // ---------------------------------------------------------------------

    private fun showOverlayInternal() {
        if (overlayVisible) return
        if (!Settings.canDrawOverlays(this)) {
            notifyError(getString(R.string.overlay_permission_needed))
            stopForegroundAndMaybeStop()
            return
        }
        overlayVisible = true
        startCameraPipeline()
        addCameraOverlay()
        addBubble()
        notifyOverlayChanged()
        updateBubble()
        updateNotification()
    }

    private fun hideOverlayInternal() {
        if (state != State.IDLE) {
            teardown(keepFile = true)
        }
        overlayVisible = false
        tearDownOverlay()
        notifyOverlayChanged()
        stopForegroundAndMaybeStop()
    }

    private fun tearDownOverlay() {
        // Primero se suelta la captura de pantalla: el display virtual deja de
        // escribir en la textura antes de que el compositor desaparezca.
        releaseProjectionSession()
        // Se suelta la superficie EGL antes de que la vista destruya la textura.
        compositor?.detachPreview()
        removeOverlays()
        cameraController?.stop()
        cameraController = null
        cameraReady = false
        maxZoom = 1f
        compositor?.release()
        compositor = null
    }

    private fun startCameraPipeline() {
        if (compositor == null) {
            val c = Compositor(object : Compositor.Callbacks {
                override fun onError(t: Throwable) {
                    Log.e(TAG, "Error en el compositor", t)
                }
            })
            try {
                c.start()
                c.setCameraOnly(true)
                c.setEncodeFromScreen(true)
                c.setCornerRadius(22f * density)
                compositor = c
            } catch (t: Throwable) {
                Log.e(TAG, "No se pudo iniciar OpenGL", t)
                notifyError("No se pudo iniciar el motor de video")
                return
            }
        }
        val comp = compositor ?: return
        if (cameraController == null && hasPermission(Manifest.permission.CAMERA)) {
            val controller = CameraController(
                context = this,
                lifecycleOwner = this,
                compositor = comp,
                onReady = { max, current ->
                    // El máximo cambia entre cámara frontal y trasera.
                    maxZoom = if (max.isFinite() && max > 1f) max else 1f
                    cameraReady = true
                    val target = zoomRatio.coerceIn(1f, maxZoom)
                    if (abs(target - zoomRatio) > 0.001f) {
                        zoomRatio = target
                    }
                    // Al voltear la cámara el zoom vuelve a 1x: se reaplica el
                    // valor elegido por el usuario.
                    if (abs(target - current) > 0.01f) {
                        cameraController?.setZoom(target)
                    }
                    notifyZoomChanged()
                },
                onError = { t ->
                    Log.e(TAG, "Error de cámara", t)
                    notifyError("No se pudo abrir la cámara")
                }
            )
            cameraController = controller
            controller.start()
        } else if (!hasPermission(Manifest.permission.CAMERA)) {
            Log.e(TAG, "Falta el permiso de cámara")
        }
    }

    private fun addCameraOverlay() {
        val wm = getSystemService(WindowManager::class.java) ?: return
        windowManager = wm
        val (screenW, screenH) = screenSize()

        var width = (screenW * cameraWidthFraction).toInt()
        var height = (width * 16f / 9f).roundToInt()
        val maxHeight = (screenH * 0.75f).toInt()
        if (height > maxHeight) {
            height = maxHeight
            width = (height * 9f / 16f).roundToInt()
        }

        val root = FrameLayout(this).apply {
            isClickable = true
            setBackgroundColor(Color.TRANSPARENT)
        }
        val radiusPx = min(22f * density, min(width, height) / 2f)
        val texture = TextureView(this).apply {
            isOpaque = false
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val r = min(
                        radiusPx,
                        min(view.width, view.height) / 2f
                    )
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
            }
            clipToOutline = true
        }
        root.addView(
            texture,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        // Tirador de la esquina: se muestra al tocar la cámara.
        val grip = ImageView(this).apply {
            setImageResource(R.drawable.ic_resize)
            setColorFilter(Color.WHITE)
            alpha = 0.9f
            background = circleBackground(0x77000000.toInt(), 0x44FFFFFF, 1)
        }
        val gripSize = dp(34)
        root.addView(
            grip,
            FrameLayout.LayoutParams(
                gripSize,
                gripSize,
                Gravity.BOTTOM or Gravity.END
            ).apply { marginEnd = dp(4); bottomMargin = dp(4) }
        )
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                surfaceTexture: SurfaceTexture,
                w: Int,
                h: Int
            ) {
                attachCameraPreview(surfaceTexture, w, h)
            }

            override fun onSurfaceTextureSizeChanged(
                surfaceTexture: SurfaceTexture,
                w: Int,
                h: Int
            ) {
                // No se vuelve a crear la superficie EGL: solo se actualiza el
                // tamaño lógico de dibujo. Recrearla en cada cambio (al
                // arrastrar el tirador) congelaba la imagen de la cámara.
                if (w <= 0 || h <= 0) return
                compositor?.updatePreviewSize(w, h)
            }

            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                // La superficie EGL ya se suelta antes de retirar la vista; aquí
                // solo queda liberar el envoltorio de la superficie.
                detachCameraPreview()
                // La vista se encarga de liberar su textura.
                return false
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
        }

        val params = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - width - dp(16)
            y = statusBarHeight() + dp(16)
        }

        setupCameraGestures(root, params)

        try {
            wm.addView(root, params)
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo mostrar la cámara flotante", t)
            notifyError("No se pudo mostrar la cámara flotante")
            return
        }
        cameraRoot = root
        cameraTexture = texture
        cameraGrip = grip
        cameraParams = params
        lastAppliedRadius = -1f
        updateCornerRadius(width, height)
        // El tirador se muestra unos segundos para dar a conocer la función.
        mainHandler.removeCallbacks(gripHideRunnable)
        mainHandler.postDelayed(gripHideRunnable, 6000L)
    }

    private fun updateCornerRadius(width: Int, height: Int) {
        val radius = min(22f * density, min(width, height) / 2f)
        if (abs(radius - lastAppliedRadius) < 1f) return
        lastAppliedRadius = radius
        compositor?.setCornerRadius(radius)
    }

    private fun attachCameraPreview(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        val comp = compositor ?: run {
            Log.e(TAG, "Vista previa disponible pero el compositor no existe")
            return
        }
        if (width <= 0 || height <= 0) return
        if (cameraJavaSurface != null) {
            // Ya está adjunta: solo se ajusta el tamaño de dibujo.
            comp.updatePreviewSize(width, height)
            return
        }
        Log.d(TAG, "Superficie de vista previa ${width}x$height")
        surfaceTexture.setDefaultBufferSize(width, height)
        if (cameraJavaSurface == null) {
            cameraJavaSurface = Surface(surfaceTexture)
        }
        val surface = cameraJavaSurface ?: return
        comp.attachPreview(surface, width, height)
    }

    private fun detachCameraPreview() {
        compositor?.detachPreview()
        val surface = cameraJavaSurface
        cameraJavaSurface = null
        if (surface != null) {
            try {
                surface.release()
            } catch (_: Throwable) {
                // Ignorar.
            }
        }
    }

    private fun setupCameraGestures(root: FrameLayout, params: WindowManager.LayoutParams) {
        // --- Pellizco: escala manteniendo la forma actual de la ventana ---
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                private var startWidth = 0
                private var startHeight = 0
                private var startSpan = 0f
                private var focusRawX = 0f
                private var focusRawY = 0f
                private var relX = 0.5f
                private var relY = 0.5f

                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (detector.currentSpan <= 0f) return false
                    startWidth = params.width.coerceAtLeast(1)
                    startHeight = params.height.coerceAtLeast(1)
                    startSpan = detector.currentSpan
                    // Punto de la ventana que queda bajo los dedos.
                    relX = (detector.focusX / startWidth).coerceIn(0f, 1f)
                    relY = (detector.focusY / startHeight).coerceIn(0f, 1f)
                    focusRawX = params.x + detector.focusX
                    focusRawY = params.y + detector.focusY
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (startSpan <= 0f || startWidth <= 0) return true
                    val (screenW, screenH) = screenSize()
                    // El pellizco se mide desde que empezó el gesto, no entre
                    // dos eventos consecutivos: así el tamaño sigue a los dedos.
                    val ratio = (detector.currentSpan / startSpan)
                        .coerceIn(0.1f, 8f)
                    val width = (startWidth * ratio)
                        .toInt()
                        .coerceIn(dp(80), screenW)
                    val height = (startHeight * ratio)
                        .toInt()
                        .coerceIn(dp(60), (screenH * 0.95f).toInt())
                    params.width = width
                    params.height = height
                    // Se crece alrededor del punto pellizcado.
                    params.x = (focusRawX - relX * width).roundToInt()
                    params.y = (focusRawY - relY * height).roundToInt()
                    clampPosition(params, screenW, screenH)
                    requestWindowLayout(root, params)
                    updateCornerRadius(width, height)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    // Aplica el tamaño final (las actualizaciones se limitan
                    // para no saturar el compositor durante el gesto).
                    flushWindowLayout(root, params)
                }
            }
        )

        val doubleTapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    toggleCameraSize()
                    return true
                }
            }
        )

        var lastX = 0f
        var lastY = 0f
        var dragging = false
        var resizing = false
        var resizeStartWidth = 0
        var resizeStartHeight = 0
        var resizeLastRawX = 0f
        var resizeLastRawY = 0f
        val touchSlop = 8 * density

        fun showGrip() {
            mainHandler.removeCallbacks(gripHideRunnable)
            cameraGrip?.animate()?.alpha(0.95f)?.setDuration(120)
        }

        root.setOnTouchListener { view, event ->
            scaleDetector.onTouchEvent(event)
            doubleTapDetector.onTouchEvent(event)
            if (scaleDetector.isInProgress) {
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    dragging = false
                    showGrip()
                    // Esquina inferior derecha: redimensionar en lugar de mover.
                    val zone = min(dp(64).toFloat(), min(view.width, view.height) / 3f)
                    resizing = event.x > view.width - zone &&
                        event.y > view.height - zone
                    if (resizing) {
                        resizeStartWidth = params.width
                        resizeStartHeight = params.height
                        resizeLastRawX = event.rawX
                        resizeLastRawY = event.rawY
                    }
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    // El dedo que queda debe seguir arrastrando sin saltos.
                    val index = event.actionIndex
                    lastX = event.getRawX(if (index == 0) 1 else 0)
                    lastY = event.getRawY(if (index == 0) 1 else 0)
                    dragging = false
                    resizing = false
                }

                MotionEvent.ACTION_MOVE -> {
                    if (resizing) {
                        // Ancho y alto libres: permite, por ejemplo, ocupar
                        // toda la parte superior de la pantalla.
                        val dx = event.rawX - resizeLastRawX
                        val dy = event.rawY - resizeLastRawY
                        val (screenW, screenH) = screenSize()
                        params.width = (resizeStartWidth + dx)
                            .toInt()
                            .coerceIn(dp(80), screenW)
                        params.height = (resizeStartHeight + dy)
                            .toInt()
                            .coerceIn(dp(60), (screenH * 0.95f).toInt())
                        clampPosition(params, screenW, screenH)
                        requestWindowLayout(root, params)
                        updateCornerRadius(params.width, params.height)
                        return@setOnTouchListener true
                    }
                    val dx = event.rawX - lastX
                    val dy = event.rawY - lastY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        params.x += dx.toInt()
                        params.y += dy.toInt()
                        val (screenW, screenH) = screenSize()
                        clampPosition(params, screenW, screenH)
                        requestWindowLayout(root, params)
                    }
                    lastX = event.rawX
                    lastY = event.rawY
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    resizing = false
                    flushWindowLayout(root, params)
                    mainHandler.removeCallbacks(gripHideRunnable)
                    mainHandler.postDelayed(gripHideRunnable, 2500L)
                }
            }
            true
        }
    }

    /**
     * Doble toque: alterna pequeño -> grande -> franja superior (ancho
     * completo) -> pequeño.
     */
    private fun toggleCameraSize() {
        val root = cameraRoot ?: return
        val params = cameraParams ?: return
        val (screenW, screenH) = screenSize()
        val next = when {
            params.width >= screenW * 0.9f -> CameraPreset.SMALL
            params.width > screenW * 0.52f -> CameraPreset.WIDE_TOP
            else -> CameraPreset.LARGE
        }
        applyPresetInternal(root, params, next, screenW, screenH)
    }

    private fun applyPresetInternal(
        root: View,
        params: WindowManager.LayoutParams,
        preset: CameraPreset,
        screenW: Int,
        screenH: Int
    ) {
        val maxHeight = (screenH * 0.95f).toInt()
        var width: Int
        var height: Int
        when (preset) {
            CameraPreset.SMALL, CameraPreset.LARGE -> {
                val fraction = if (preset == CameraPreset.SMALL) 0.34f else 0.72f
                width = (screenW * fraction).toInt()
                height = (width * 16f / 9f).roundToInt()
                if (height > maxHeight) {
                    height = maxHeight
                    width = (height * 9f / 16f).roundToInt()
                }
            }

            CameraPreset.WIDE_TOP -> {
                width = screenW
                height = min((screenH * 0.34f).toInt(), maxHeight)
            }
        }
        when (preset) {
            CameraPreset.WIDE_TOP -> {
                // Franja ancha pegada arriba, sin tapar la barra de estado.
                params.x = 0
                params.y = statusBarHeight()
            }

            else -> {
                // Conserva el centro actual.
                val centerX = params.x + params.width / 2
                val centerY = params.y + params.height / 2
                params.x = centerX - width / 2
                params.y = centerY - height / 2
            }
        }
        params.width = width
        params.height = height
        clampPosition(params, screenW, screenH)
        flushWindowLayout(root, params)
        updateCornerRadius(width, height)
    }

    private fun clampPosition(
        params: WindowManager.LayoutParams,
        screenW: Int,
        screenH: Int
    ) {
        val minY = statusBarHeight()
        params.x = params.x.coerceIn(0, max(0, screenW - params.width))
        params.y = params.y.coerceIn(minY, max(minY, screenH - params.height))
    }

    private fun statusBarHeight(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) resources.getDimensionPixelSize(resId) else 0
    }

    private fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        if (wm != null && Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.currentWindowMetrics.bounds
            return bounds.width() to bounds.height()
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    // ---------------------------------------------------------------------
    // Botón flotante
    // ---------------------------------------------------------------------

    private fun circleBackground(fill: Int, stroke: Int, strokeDp: Int = 2): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (stroke != 0) setStroke(dp(strokeDp), stroke)
        }
    }

    private fun createActionButton(iconRes: Int): Pair<FrameLayout, ImageView> {
        val size = dp(ACTION_DP)
        val holder = FrameLayout(this).apply {
            background = circleBackground(0xCC12141A.toInt(), 0x44FFFFFF)
        }
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(Color.WHITE)
        }
        val iconSize = dp(18)
        holder.addView(
            icon,
            FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
        )
        return holder to icon
    }

    private fun addBubble() {
        val wm = windowManager ?: return
        val dotSize = dp(DOT_DP)
        val actionSize = dp(ACTION_DP)
        val gap = dp(GAP_DP)
        val (screenW, screenH) = screenSize()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
        }

        val (pauseHolder, pauseIcon) = createActionButton(R.drawable.ic_pause)
        val (stopHolder, _) = createActionButton(R.drawable.ic_stop)
        val (closeHolder, _) = createActionButton(R.drawable.ic_close)
        pauseHolder.visibility = View.GONE
        stopHolder.visibility = View.GONE
        closeHolder.visibility = View.GONE
        root.addView(
            pauseHolder,
            LinearLayout.LayoutParams(actionSize, actionSize).apply { marginEnd = gap }
        )
        root.addView(
            stopHolder,
            LinearLayout.LayoutParams(actionSize, actionSize).apply { marginEnd = gap }
        )
        root.addView(
            closeHolder,
            LinearLayout.LayoutParams(actionSize, actionSize).apply { marginEnd = gap }
        )

        val dot = FrameLayout(this).apply {
            background = circleBackground(0xE612141A.toInt(), 0x99FF4D67.toInt())
        }
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_record)
            setColorFilter(Color.parseColor("#FF4D67"))
        }
        val iconSize = dp(22)
        dot.addView(icon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
        root.addView(dot, LinearLayout.LayoutParams(dotSize, dotSize))

        val params = WindowManager.LayoutParams(
            dotSize,
            dotSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - dotSize - dp(18)
            y = (screenH * 0.62f).toInt()
        }

        setupBubbleGestures(root, params)

        try {
            wm.addView(root, params)
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo mostrar el botón flotante", t)
            return
        }
        bubbleRoot = root
        bubbleDot = dot
        bubbleIcon = icon
        bubblePauseButton = pauseHolder
        bubblePauseIcon = pauseIcon
        bubbleStopButton = stopHolder
        bubbleCloseButton = closeHolder
        bubbleParams = params
    }

    private fun expandedBubbleWidth(): Int {
        return dp(ACTION_DP) * 3 + dp(GAP_DP) * 3 + dp(DOT_DP)
    }

    private fun setBubbleExpanded(expanded: Boolean) {
        val root = bubbleRoot ?: return
        val params = bubbleParams ?: return
        if (bubbleExpanded == expanded) return
        bubbleExpanded = expanded
        mainHandler.removeCallbacks(collapseRunnable)

        val oldWidth = params.width
        val newWidth = if (expanded) expandedBubbleWidth() else dp(DOT_DP)
        bubblePauseButton?.visibility = if (expanded) View.VISIBLE else View.GONE
        bubbleStopButton?.visibility = if (expanded) View.VISIBLE else View.GONE
        bubbleCloseButton?.visibility = if (expanded) View.VISIBLE else View.GONE
        params.width = newWidth
        params.height = dp(DOT_DP)
        val (screenW, screenH) = screenSize()
        params.x = (params.x + oldWidth - newWidth)
            .coerceIn(0, max(0, screenW - newWidth))
        params.y = params.y.coerceIn(0, max(0, screenH - params.height))
        try {
            windowManager?.updateViewLayout(root, params)
        } catch (_: Throwable) {
            // Ignorar.
        }

        if (expanded && state == State.RECORDING) {
            mainHandler.postDelayed(collapseRunnable, 5000L)
        }
    }

    private fun setupBubbleGestures(root: LinearLayout, params: WindowManager.LayoutParams) {
        var lastX = 0f
        var lastY = 0f
        var downX = 0f
        var dragging = false
        var longPressPosted = false
        val touchSlop = 8 * density

        val longPress = Runnable {
            longPressPosted = false
            when (state) {
                State.RECORDING, State.PAUSED, State.PREPARING ->
                    stopRecordingInternal()

                State.IDLE -> hideOverlayInternal()
                else -> Unit
            }
        }

        root.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    downX = event.x
                    dragging = false
                    longPressPosted = true
                    mainHandler.postDelayed(longPress, 700L)
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - lastX
                    val dy = event.rawY - lastY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        mainHandler.removeCallbacks(longPress)
                        longPressPosted = false
                    }
                    if (dragging) {
                        params.x += dx.toInt()
                        params.y += dy.toInt()
                        val (screenW, screenH) = screenSize()
                        params.x = params.x.coerceIn(0, max(0, screenW - params.width))
                        params.y = params.y.coerceIn(0, max(0, screenH - params.height))
                        try {
                            windowManager?.updateViewLayout(root, params)
                        } catch (_: Throwable) {
                            // Ignorar.
                        }
                    }
                    lastX = event.rawX
                    lastY = event.rawY
                }

                MotionEvent.ACTION_UP -> {
                    if (longPressPosted) {
                        mainHandler.removeCallbacks(longPress)
                        longPressPosted = false
                    }
                    if (!dragging) {
                        handleBubbleTap(downX)
                    }
                    dragging = false
                }

                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPress)
                    longPressPosted = false
                    dragging = false
                }
            }
            true
        }
    }

    private fun handleBubbleTap(x: Float) {
        if (bubbleExpanded) {
            val action = dp(ACTION_DP).toFloat()
            val gap = dp(GAP_DP).toFloat()
            when {
                x < action + gap -> togglePause()
                x < 2 * (action + gap) -> stopRecordingInternal()
                x < 3 * (action + gap) -> hideOverlayInternal()
                else -> togglePause()
            }
            return
        }
        when (state) {
            State.IDLE -> {
                if (!Settings.canDrawOverlays(this)) {
                    notifyError(getString(R.string.overlay_permission_needed))
                    return
                }
                // Con la sesión ya configurada, graba al instante; si no, pide
                // el permiso de pantalla una vez.
                if (projectionActive) {
                    beginRecordingSession()
                } else {
                    openProjectionPermission()
                }
            }

            State.RECORDING, State.PAUSED -> setBubbleExpanded(true)
            else -> Unit
        }
    }

    private fun openProjectionPermission() {
        val intent = Intent(this, ProjectionPermissionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        try {
            startActivity(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo abrir el permiso de captura", t)
            notifyError("No se pudo pedir permiso para grabar la pantalla")
        }
    }

    private fun updateBubble() {
        val dot = bubbleDot ?: return
        val icon = bubbleIcon ?: return
        when (state) {
            State.IDLE -> {
                setBubbleExpanded(false)
                icon.setImageResource(R.drawable.ic_record)
                icon.setColorFilter(Color.parseColor("#FF4D67"))
                dot.background = circleBackground(0xE612141A.toInt(), 0x99FF4D67.toInt())
                bubbleRoot?.alpha = 1f
            }

            State.PREPARING, State.STOPPING -> {
                setBubbleExpanded(false)
                icon.setImageResource(R.drawable.ic_record)
                icon.setColorFilter(Color.WHITE)
                bubbleRoot?.alpha = 0.3f
            }

            State.RECORDING -> {
                setBubbleExpanded(false)
                icon.setImageResource(R.drawable.ic_record)
                icon.setColorFilter(Color.WHITE)
                dot.background = circleBackground(0xAA12141A.toInt(), 0x55FFFFFF)
                bubbleRoot?.alpha = 0.45f
            }

            State.PAUSED -> {
                icon.setImageResource(R.drawable.ic_play)
                icon.setColorFilter(Color.WHITE)
                dot.background = circleBackground(0xE612141A.toInt(), 0x99FF4D67.toInt())
                bubbleRoot?.alpha = 0.9f
                setBubbleExpanded(true)
            }
        }
        bubblePauseIcon?.setImageResource(
            if (state == State.PAUSED) R.drawable.ic_play else R.drawable.ic_pause
        )
    }

    private fun removeOverlays() {
        val wm = getSystemService(WindowManager::class.java)
        cameraRoot?.let {
            try {
                wm?.removeView(it)
            } catch (_: Throwable) {
                // Ignorar.
            }
        }
        bubbleRoot?.let {
            try {
                wm?.removeView(it)
            } catch (_: Throwable) {
                // Ignorar.
            }
        }
        detachCameraPreview()
        cameraRoot = null
        cameraTexture = null
        cameraGrip = null
        cameraParams = null
        bubbleRoot = null
        bubbleDot = null
        bubbleIcon = null
        bubblePauseButton = null
        bubblePauseIcon = null
        bubbleStopButton = null
        bubbleCloseButton = null
        bubbleParams = null
        bubbleExpanded = false
        mainHandler.removeCallbacks(collapseRunnable)
        mainHandler.removeCallbacks(gripHideRunnable)
    }

    // ---------------------------------------------------------------------
    // Grabación
    // ---------------------------------------------------------------------

    /**
     * Abre la sesión de captura de pantalla y la mantiene viva. El video se
     * graba después dibujando esa captura en la superficie del codificador, así
     * que el usuario solo concede el permiso una vez (al activar la cámara).
     */
    private fun prepareProjection(resultCode: Int, data: Intent): Boolean {
        if (projectionActive) return true
        val comp = compositor
        if (comp == null) {
            Log.e(TAG, "No hay compositor para preparar la captura")
            return false
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            notifyError(getString(R.string.projection_unavailable))
            return false
        }
        val projection = try {
            manager.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo obtener MediaProjection", t)
            null
        }
        if (projection == null) {
            notifyError(getString(R.string.projection_denied))
            return false
        }
        mediaProjection = projection

        // Obligatorio registrarlo antes de crear el display virtual (Android 14+).
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    if (isRecording()) {
                        notifyError(getString(R.string.projection_stopped))
                        teardown(keepFile = true)
                    }
                    releaseProjectionSession()
                    if (overlayVisible) updateNotification()
                }
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                // Al girar el teléfono cambia el tamaño de lo capturado.
                super.onCapturedContentResize(width, height)
                if (Build.VERSION.SDK_INT < 34) return
                mainHandler.post { resizeProjection(width, height) }
            }
        }, mainHandler)

        val display = resolveDefaultDisplay()
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        val size = computeCaptureSize(metrics.widthPixels, metrics.heightPixels)
        val surface = comp.createScreenCapture(size.first, size.second)
        if (surface == null) {
            Log.e(TAG, "No se pudo crear la superficie de captura")
            releaseProjectionSession()
            return false
        }
        screenSpaceSurface = surface
        val created = try {
            projection.createVirtualDisplay(
                "ReaccionCamScreen",
                size.first,
                size.second,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                mainHandler
            )
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo crear el display virtual", t)
            null
        }
        if (created == null) {
            releaseProjectionSession()
            return false
        }
        virtualDisplay = created
        projectionSize = size
        projectionActive = true
        updateNotification()
        Log.d(TAG, "Sesión de captura lista ${size.first}x${size.second}")
        return true
    }

    /** Ajusta la captura cuando cambia el tamaño del contenido (rotación). */
    private fun resizeProjection(contentWidth: Int, contentHeight: Int) {
        if (!projectionActive) return
        if (contentWidth <= 0 || contentHeight <= 0) return
        val display = virtualDisplay ?: return
        val size = computeCaptureSize(contentWidth, contentHeight)
        if (size == projectionSize) return
        val metrics = DisplayMetrics()
        try {
            @Suppress("DEPRECATION")
            resolveDefaultDisplay().getRealMetrics(metrics)
            display.resize(size.first, size.second, metrics.densityDpi)
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo redimensionar la captura", t)
            return
        }
        compositor?.updateScreenCaptureSize(size.first, size.second)
        projectionSize = size
        Log.d(TAG, "Captura redimensionada a ${size.first}x${size.second}")
    }

    private fun releaseProjectionSession() {
        projectionActive = false
        projectionSize = null
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
            // Ignorar.
        }
        virtualDisplay = null
        try {
            mediaProjection?.stop()
        } catch (_: Throwable) {
            // Ignorar.
        }
        mediaProjection = null
        compositor?.releaseScreenCapture()
        val surface = screenSpaceSurface
        screenSpaceSurface = null
        try {
            surface?.release()
        } catch (_: Throwable) {
            // Ignorar.
        }
    }

    private fun stopRecordingInternal() {
        if (state == State.RECORDING || state == State.PAUSED || state == State.PREPARING) {
            teardown(keepFile = true)
        }
    }

    private fun teardown(keepFile: Boolean) {
        if (tearingDown) return
        tearingDown = true
        try {
            setState(State.STOPPING)
            // La sesión de captura sigue viva: solo se cierra la codificación.
            try {
                compositor?.stopEncoding()
            } catch (t: Throwable) {
                Log.e(TAG, "Error soltando la superficie de video", t)
            }

            try {
                videoEncoder?.stop()
            } catch (t: Throwable) {
                Log.e(TAG, "Error cerrando video", t)
            }
            videoEncoder = null
            encoderOutputSize = null

            try {
                audioEncoder?.stop()
            } catch (t: Throwable) {
                Log.e(TAG, "Error cerrando audio", t)
            }
            audioEncoder = null

            val muxStarted = try {
                muxer?.stop() ?: false
            } catch (t: Throwable) {
                Log.e(TAG, "Error cerrando muxer", t)
                false
            }
            muxer = null

            try {
                outputPfd?.close()
            } catch (_: Throwable) {
                // Ignorar.
            }
            outputPfd = null

            val uri = outputUri
            outputUri = null
            if (uri != null) {
                finalizeOutput(uri, keepFile && muxStarted)
            }

            clock = null
            recordingNotice = null
        } finally {
            tearingDown = false
            setState(State.IDLE)
            updateBubble()
            if (overlayVisible) {
                updateNotification()
            } else {
                stopForegroundAndMaybeStop()
            }
        }
    }

    /**
     * Crea los codificadores de una nueva grabación usando la sesión de captura
     * ya abierta. No pide permisos ni abre diálogos.
     */
    private fun beginRecordingSession() {
        if (state != State.IDLE) return
        if (!hasPermission(Manifest.permission.CAMERA) ||
            !hasPermission(Manifest.permission.RECORD_AUDIO)
        ) {
            notifyError(getString(R.string.permission_needed))
            stopRecordingInternal()
            return
        }
        val projection = mediaProjection
        val capture = projectionSize
        val comp = compositor
        if (projection == null || capture == null || comp == null) {
            // Sin sesión preparada: se pide el permiso (solo si el usuario no la
            // configuró al activar la cámara).
            openProjectionPermission()
            return
        }

        setState(State.PREPARING)
        updateBubble()
        recordingNotice = null

        try {
            encoderOutputSize = capture

            val uri = createOutputUri()
            outputUri = uri
            val pfd = contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IllegalStateException("No se pudo abrir el archivo de salida")
            outputPfd = pfd

            val wantsAudio = wantsAudio()
            val mux = Muxer(pfd.fileDescriptor, wantsAudio)
            muxer = mux

            val recClock = RecordingClock()
            recClock.start()
            clock = recClock

            val encoder = VideoEncoder(
                width = capture.first,
                height = capture.second,
                fps = FPS,
                bitrate = BITRATE,
                muxer = mux,
                clock = recClock,
                onError = { t ->
                    Log.e(TAG, "Error de video", t)
                    failRecording(t)
                }
            )
            videoEncoder = encoder

            // La captura del sistema (con la cámara flotante incluida) se
            // dibuja en la superficie del codificador.
            comp.setPaused(false)
            comp.startEncoding(
                encoder.inputSurface,
                capture.first,
                capture.second
            ) { recClock.presentationTimeNs() }

            if (wantsAudio()) {
                val audioError: (Throwable) -> Unit = { t ->
                    Log.e(TAG, "Error de audio, se continúa sin audio", t)
                    recordingNotice = getString(R.string.audio_notice_no_audio)
                    mux.skipAudio()
                    updateNotification()
                }
                try {
                    val encoder = AudioEncoder(
                        mediaProjection = projection,
                        captureMic = useMic,
                        captureInternal = useInternalAudio,
                        muxer = mux,
                        clock = recClock,
                        onError = audioError,
                        onNotice = { notice ->
                            Log.w(TAG, "Aviso de audio: $notice")
                            recordingNotice = when (notice) {
                                AudioNotice.INTERNAL_FAILED_USING_MIC ->
                                    getString(R.string.audio_notice_internal_fallback)

                                AudioNotice.MIC_FAILED_USING_INTERNAL ->
                                    getString(R.string.audio_notice_mic_failed)

                                AudioNotice.NO_AUDIO ->
                                    getString(R.string.audio_notice_no_audio)
                            }
                        }
                    )
                    audioEncoder = encoder
                    if (useMic && useInternalAudio && !hasHeadphones()) {
                        recordingNotice = getString(R.string.audio_notice_headphones_short)
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "No se pudo iniciar el audio, se graba sin sonido", t)
                    recordingNotice = getString(R.string.audio_notice_no_audio)
                    mux.skipAudio()
                }
            } else {
                mux.skipAudio()
            }

            setState(State.RECORDING)
            updateBubble()
            updateNotification()
            Log.d(TAG, "Grabación iniciada ${capture.first}x${capture.second}")
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo iniciar la grabación", t)
            notifyError(t.message ?: "Error al iniciar la grabación")
            teardown(keepFile = false)
        }
    }

    private fun failRecording(t: Throwable) {
        mainHandler.post {
            if (isRecording()) {
                notifyError(t.message ?: "Error durante la grabación")
                teardown(keepFile = false)
            }
        }
    }

    private fun finalizeOutput(uri: Uri, keep: Boolean) {
        try {
            if (keep) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                contentResolver.update(uri, values, null, null)
                Log.d(TAG, "Video guardado: $uri")
            } else {
                contentResolver.delete(uri, null, null)
                Log.d(TAG, "Video descartado: $uri")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo finalizar el archivo", t)
        }
    }

    private fun createOutputUri(): Uri {
        val name = "ReaccionCam_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/ReaccionCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("No se pudo crear el archivo de video")
    }

    private fun computeCaptureSize(width: Int, height: Int): Pair<Int, Int> {
        val longSide = max(width, height)
        val scale = if (longSide > 1920) 1920f / longSide else 1f
        var captureWidth = (width * scale).toInt() and 0xFFFE
        var captureHeight = (height * scale).toInt() and 0xFFFE
        if (captureWidth < 2) captureWidth = 2
        if (captureHeight < 2) captureHeight = 2
        return captureWidth to captureHeight
    }

    private fun resolveDefaultDisplay(): android.view.Display {
        val displayManager = getSystemService(DisplayManager::class.java)
        return displayManager.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            ?: throw IllegalStateException("No se encontró la pantalla")
    }

    // ---------------------------------------------------------------------
    // Notificación y ciclo de vida
    // ---------------------------------------------------------------------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private fun startForegroundNow(projection: Boolean, mic: Boolean) {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (projection) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        if (mic && Build.VERSION.SDK_INT >= 30) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (foregroundStarted && types == foregroundTypes) return
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                types
            )
            foregroundStarted = true
            foregroundTypes = types
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo iniciar el servicio en primer plano", t)
            notifyError("No se pudo iniciar el servicio en primer plano")
            stopSelf()
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val hideIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RecorderService::class.java).setAction(ACTION_HIDE_OVERLAY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val toggleIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, RecorderService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        val recordingText = recordingNotice ?: getString(R.string.notification_bubble_hint)
        when (state) {
            State.RECORDING -> builder
                .setContentTitle(getString(R.string.notification_recording))
                .setContentText(recordingText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(recordingText))
                .addAction(0, getString(R.string.notification_pause), toggleIntent)
                .addAction(0, getString(R.string.notification_stop), stopIntent)

            State.PAUSED -> builder
                .setContentTitle(getString(R.string.notification_paused))
                .setContentText(recordingText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(recordingText))
                .addAction(0, getString(R.string.notification_resume), toggleIntent)
                .addAction(0, getString(R.string.notification_stop), stopIntent)

            State.PREPARING, State.STOPPING -> builder
                .setContentTitle(getString(R.string.notification_busy))
                .setContentText(getString(R.string.notification_bubble_hint))

            State.IDLE -> builder
                .setContentTitle(getString(R.string.notification_overlay_title))
                .setContentText(getString(R.string.notification_overlay_text))
                .addAction(0, getString(R.string.notification_hide), hideIntent)
        }
        return builder.build()
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification())
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo actualizar la notificación", t)
        }
    }

    private fun stopForegroundAndMaybeStop() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
        foregroundTypes = 0
        if (state == State.IDLE) {
            stopSelf()
        }
    }

    private fun setState(newState: State) {
        state = newState
        mainHandler.post {
            listeners.forEach { it.onStateChanged(newState) }
            updateNotification()
        }
    }

    private fun notifyOverlayChanged() {
        mainHandler.post {
            listeners.forEach { it.onOverlayChanged(overlayVisible) }
        }
    }

    private fun notifyError(message: String) {
        mainHandler.post {
            listeners.forEach { it.onError(message) }
        }
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** Audífonos (con cable, USB o inalámbricos) conectados ahora mismo. */
    private fun hasHeadphones(): Boolean {
        return try {
            val manager = getSystemService(AudioManager::class.java) ?: return false
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                when (device.type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> true

                    else -> Build.VERSION.SDK_INT >= 31 && (
                        device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            device.type == AudioDeviceInfo.TYPE_HEARING_AID
                        )
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun getProjectionData(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
    }
}
