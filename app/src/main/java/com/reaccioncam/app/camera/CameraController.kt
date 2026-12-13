package com.reaccioncam.app.camera

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Size
import android.view.Display
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.reaccioncam.app.gl.Compositor

/**
 * Controla la cámara con CameraX y entrega sus cuadros al compositor OpenGL.
 */
class CameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val compositor: Compositor,
    private val onReady: (maxZoom: Float, currentZoom: Float) -> Unit,
    private val onError: (Throwable) -> Unit
) {

    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val resolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(
            ResolutionStrategy(
                Size(1280, 720),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
            )
        )
        .build()
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var useFront = true
    private var started = false

    fun start() {
        if (started) return
        started = true
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                provider = future.get()
                android.util.Log.d(TAG, "ProcessCameraProvider listo")
                bind()
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "No se pudo obtener el proveedor de cámara", t)
                onError(t)
            }
        }, mainExecutor)
    }

    fun flip() {
        useFront = !useFront
        bind()
    }

    fun isFrontCamera(): Boolean = useFront

    fun setZoom(ratio: Float) {
        camera?.cameraControl?.setZoomRatio(ratio)
    }

    /** Orienta la imagen de la cámara según la rotación actual de la pantalla. */
    fun setTargetRotation(rotation: Int) {
        preview?.targetRotation = rotation
    }

    fun stop() {
        try {
            provider?.unbindAll()
        } catch (_: Throwable) {
            // Ignorar.
        }
        camera = null
        preview = null
        provider = null
        started = false
    }

    private fun bind() {
        val cameraProvider = provider ?: return
        try {
            cameraProvider.unbindAll()
            val selector = if (useFront) {
                CameraSelector.DEFAULT_FRONT_CAMERA
            } else {
                CameraSelector.DEFAULT_BACK_CAMERA
            }
            val previewUseCase = Preview.Builder()
                .setResolutionSelector(resolutionSelector)
                .build()
            previewUseCase.targetRotation = currentRotation()
            previewUseCase.setSurfaceProvider { request ->
                // El tamaño real lo decide CameraX; hay que fijarlo antes de
                // entregar la superficie para que el recorte sea correcto.
                val resolution = request.resolution
                android.util.Log.d(
                    TAG,
                    "Solicitud de superficie ${resolution.width}x${resolution.height} " +
                        "rotación=${currentRotation()}"
                )
                compositor.setCameraSize(resolution.width, resolution.height)
                val surface = compositor.getCameraSurface()
                if (surface == null) {
                    android.util.Log.e(TAG, "El compositor no tiene superficie de cámara")
                    request.willNotProvideSurface()
                } else {
                    request.provideSurface(surface, mainExecutor) {
                        android.util.Log.d(TAG, "La cámara liberó su superficie")
                    }
                }
            }

            preview = previewUseCase
            camera = cameraProvider.bindToLifecycle(lifecycleOwner, selector, previewUseCase)
            compositor.setMirror(useFront)
            android.util.Log.d(
                TAG,
                "Cámara enlazada (frontal=$useFront, " +
                    "estado=${camera?.cameraInfo?.cameraState?.value})"
            )
            camera?.cameraInfo?.cameraState?.observe(lifecycleOwner) { state ->
                android.util.Log.d(TAG, "Estado de cámara: $state")
            }

            camera?.cameraControl?.setZoomRatio(1f)
            camera?.cameraInfo?.zoomState?.removeObservers(lifecycleOwner)
            camera?.cameraInfo?.zoomState?.observe(lifecycleOwner) { zoomState ->
                onReady(zoomState.maxZoomRatio, zoomState.zoomRatio)
            }
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "Fallo enlazando la cámara (frontal=$useFront)", t)
            if (useFront) {
                // Puede que el dispositivo no tenga cámara frontal.
                useFront = false
                bind()
            } else {
                onError(t)
            }
        }
    }

    private fun currentRotation(): Int {
        val displayManager = context.getSystemService(DisplayManager::class.java)
            ?: return Surface.ROTATION_0
        return displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
            ?: Surface.ROTATION_0
    }

    companion object {
        private const val TAG = "CameraController"
    }
}
