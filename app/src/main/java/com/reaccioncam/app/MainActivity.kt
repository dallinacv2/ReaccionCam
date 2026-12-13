package com.reaccioncam.app

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import kotlin.math.abs
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.reaccioncam.app.databinding.ActivityMainBinding
import java.util.Locale

class MainActivity : AppCompatActivity(), RecorderService.Listener {

    companion object {
        private const val EXTRA_AUTO_OVERLAY = "auto_overlay"
        private const val EXTRA_AUTO_PRESET = "auto_preset"
    }

    private lateinit var binding: ActivityMainBinding

    private val timerHandler = Handler(Looper.getMainLooper())

    private var service: RecorderService? = null
    private var isBound = false
    private var bindingRequested = false
    private var permissionsRequested = false
    private var pendingOverlayStart = false
    private var overlayShown = false
    private var lastState: RecorderService.State = RecorderService.State.IDLE
    private var pendingPreset: RecorderService.CameraPreset? = null
    private var autoOverlayTest = false

    private val timerRunnable = object : Runnable {
        override fun run() {
            val svc = service ?: return
            when (svc.state) {
                RecorderService.State.RECORDING,
                RecorderService.State.PAUSED -> {
                    renderState(svc.state)
                    timerHandler.postDelayed(this, 500L)
                }

                else -> Unit
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val camera = result[Manifest.permission.CAMERA]
            ?: hasPermission(Manifest.permission.CAMERA)
        val audio = result[Manifest.permission.RECORD_AUDIO]
            ?: hasPermission(Manifest.permission.RECORD_AUDIO)
        if (camera && audio) {
            continuePendingOverlayStart()
        } else {
            Toast.makeText(this, R.string.permission_needed, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * El permiso de captura se pide UNA vez, al activar la cámara flotante. La
     * sesión queda abierta y el botón flotante solo inicia, pausa y detiene.
     */
    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            startOverlayWithProjection(result.resultCode, data)
        } else {
            pendingOverlayStart = false
            renderOverlay(false)
            Toast.makeText(this, R.string.projection_denied, Toast.LENGTH_LONG).show()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as? RecorderService.LocalBinder ?: return
            val svc = local.getService()
            service = svc
            isBound = true
            bindingRequested = false
            svc.addListener(this@MainActivity)
            applyOptionsToService(svc)
            overlayShown = svc.overlayVisible
            renderOverlay(overlayShown)
            renderState(svc.state)
            pendingPreset?.let { preset ->
                pendingPreset = null
                binding.root.postDelayed({ svc.applyCameraPreset(preset) }, 800L)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyWindowInsets()
        setupControls()
        renderOverlay(false)
        renderState(RecorderService.State.IDLE)
        // Permite iniciar el overlay por ADB para pruebas:
        // adb shell am start -n com.reaccioncam.app/.MainActivity --ez auto_overlay true
        if (intent?.getBooleanExtra(EXTRA_AUTO_OVERLAY, false) == true) {
            autoOverlayTest = true
            when (intent.getStringExtra(EXTRA_AUTO_PRESET)) {
                "top" -> pendingPreset = RecorderService.CameraPreset.WIDE_TOP
                "large" -> pendingPreset = RecorderService.CameraPreset.LARGE
            }
            binding.root.post { requestOverlayStart() }
        }
    }

    override fun onStart() {
        super.onStart()
        bindService()
        if (!hasCameraAndAudio() && !permissionsRequested) {
            permissionsRequested = true
            requestPermissions()
        }
    }

    override fun onStop() {
        super.onStop()
        timerHandler.removeCallbacks(timerRunnable)
        if (isBound) {
            service?.removeListener(this)
            try {
                unbindService(connection)
            } catch (_: Throwable) {
                // Ignorar.
            }
            isBound = false
        }
        service = null
        bindingRequested = false
    }

    override fun onResume() {
        super.onResume()
        if (pendingOverlayStart && Settings.canDrawOverlays(this)) {
            continuePendingOverlayStart()
        }
    }

    // ---------------------------------------------------------------------
    // Configuración de la UI
    // ---------------------------------------------------------------------

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.rootScroll)
    }

    private fun setupControls() {
        binding.toggleOverlayButton.setOnClickListener {
            if (overlayShown) {
                hideOverlay()
            } else {
                requestOverlayStart()
            }
        }

        binding.flipButton.setOnClickListener {
            service?.flipCamera()
        }

        binding.sizeSlider.addOnChangeListener { _, value, fromUser ->
            binding.sizeValue.text = String.format(Locale.US, "%d %%", (value * 100).toInt())
            if (fromUser) {
                service?.setCameraWidthFraction(value)
            }
        }

        binding.presetTopButton.setOnClickListener {
            val svc = service
            if (svc == null || !overlayShown) {
                Toast.makeText(this, R.string.preset_needs_overlay, Toast.LENGTH_SHORT)
                    .show()
            } else {
                svc.applyCameraPreset(RecorderService.CameraPreset.WIDE_TOP)
            }
        }

        binding.zoomSlider.addOnChangeListener { _, value, fromUser ->
            binding.zoomValue.text = formatZoom(value)
            if (fromUser) {
                service?.setZoom(value)
            }
        }

        binding.micSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && binding.internalAudioSwitch.isChecked) {
                binding.internalAudioSwitch.isChecked = false
            }
            pushAudioOptions()
        }

        binding.internalAudioSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && binding.micSwitch.isChecked) {
                binding.micSwitch.isChecked = false
            }
            pushAudioOptions()
        }

        binding.openFolderButton.setOnClickListener {
            openRecordings()
        }

        binding.closeAppButton.setOnClickListener {
            closeApp()
        }
    }

    /** Cierra la grabación, retira la cámara flotante y termina la app. */
    private fun closeApp() {
        try {
            startService(
                Intent(this, RecorderService::class.java)
                    .setAction(RecorderService.ACTION_HIDE_OVERLAY)
            )
        } catch (t: Throwable) {
            Log.w("MainActivity", "No se pudo cerrar el servicio", t)
        }
        if (isBound) {
            try {
                service?.removeListener(this)
                unbindService(connection)
            } catch (_: Throwable) {
                // Ignorar.
            }
            isBound = false
            service = null
        }
        try {
            stopService(Intent(this, RecorderService::class.java))
        } catch (_: Throwable) {
            // Ignorar.
        }
        finishAndRemoveTask()
    }

    private fun pushAudioOptions() {
        service?.setAudioOptions(
            binding.micSwitch.isChecked,
            binding.internalAudioSwitch.isChecked
        )
    }

    private fun applyOptionsToService(svc: RecorderService) {
        svc.setAudioOptions(
            binding.micSwitch.isChecked,
            binding.internalAudioSwitch.isChecked
        )
        // El tamaño lo controla el usuario desde la cámara flotante: no se
        // reinicia al abrir la app para no deshacer sus ajustes.
        // El zoom sí se reaplica para que la cámara arranque como se dejó.
        svc.setZoom(binding.zoomSlider.value)
    }

    private fun renderOverlay(visible: Boolean) {
        overlayShown = visible
        binding.flipButton.isEnabled = visible
        if (visible) {
            binding.toggleOverlayButton.text = getString(R.string.btn_disable_overlay)
            binding.toggleOverlayButton.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.surface_high)
            )
        } else {
            binding.toggleOverlayButton.text = getString(R.string.btn_enable_overlay)
            binding.toggleOverlayButton.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.accent)
            )
        }
    }

    private fun renderState(state: RecorderService.State) {
        lastState = state
        val time = formatDuration(service?.elapsedMs() ?: 0L)
        binding.statusText.text = when (state) {
            RecorderService.State.IDLE ->
                getString(if (overlayShown) R.string.status_on else R.string.status_off)

            RecorderService.State.PREPARING -> getString(R.string.status_preparing)
            RecorderService.State.RECORDING ->
                getString(R.string.status_with_time, getString(R.string.status_recording), time)

            RecorderService.State.PAUSED ->
                getString(R.string.status_with_time, getString(R.string.status_paused), time)

            RecorderService.State.STOPPING -> getString(R.string.status_stopping)
        }

        binding.statusHint.text = when (state) {
            RecorderService.State.IDLE -> getString(
                if (overlayShown) R.string.status_hint_on else R.string.status_hint_off
            )

            RecorderService.State.PREPARING,
            RecorderService.State.STOPPING -> getString(R.string.notification_bubble_hint)

            else -> getString(R.string.status_hint_on)
        }

        timerHandler.removeCallbacks(timerRunnable)
        if (state == RecorderService.State.RECORDING ||
            state == RecorderService.State.PAUSED
        ) {
            timerHandler.post(timerRunnable)
        }
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = ms / 1000L
        return String.format(
            Locale.US,
            "%02d:%02d",
            totalSeconds / 60L,
            totalSeconds % 60L
        )
    }

    // ---------------------------------------------------------------------
    // Cámara flotante y permisos
    // ---------------------------------------------------------------------

    private fun requestOverlayStart() {
        if (!hasCameraAndAudio()) {
            pendingOverlayStart = true
            requestPermissions()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            pendingOverlayStart = true
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (t: Throwable) {
                Toast.makeText(this, R.string.overlay_permission_needed, Toast.LENGTH_LONG)
                    .show()
            }
            return
        }
        startOverlay()
    }

    private fun continuePendingOverlayStart() {
        if (!pendingOverlayStart) return
        if (!hasCameraAndAudio()) return
        if (!Settings.canDrawOverlays(this)) return
        pendingOverlayStart = false
        startOverlay()
    }

    private fun startOverlay() {
        if (autoOverlayTest) {
            // Modo de prueba por ADB: el overlay se abre sin pedir captura.
            startOverlayWithoutProjection()
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.projection_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(
                MediaProjectionConfig.createConfigForDefaultDisplay()
            )
        } else {
            manager.createScreenCaptureIntent()
        }
        try {
            projectionLauncher.launch(intent)
        } catch (t: Throwable) {
            Log.e("MainActivity", "No se pudo pedir el permiso de captura", t)
            Toast.makeText(this, R.string.projection_denied, Toast.LENGTH_LONG).show()
        }
    }

    private fun startOverlayWithProjection(resultCode: Int, data: Intent) {
        val intent = Intent(this, RecorderService::class.java)
            .setAction(RecorderService.ACTION_PREPARE_PROJECTION)
            .putExtra(RecorderService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(RecorderService.EXTRA_RESULT_DATA, data)
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (t: Throwable) {
            Log.e("MainActivity", "No se pudo iniciar el servicio", t)
            Toast.makeText(this, R.string.overlay_permission_needed, Toast.LENGTH_LONG).show()
            return
        }
        pendingOverlayStart = false
        bindService()
        renderOverlay(true)
    }

    private fun startOverlayWithoutProjection() {
        val intent = Intent(this, RecorderService::class.java)
            .setAction(RecorderService.ACTION_SHOW_OVERLAY)
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (t: Throwable) {
            Log.e("MainActivity", "No se pudo iniciar el servicio", t)
            Toast.makeText(this, R.string.overlay_permission_needed, Toast.LENGTH_LONG).show()
            return
        }
        pendingOverlayStart = false
        bindService()
        renderOverlay(true)
    }

    private fun hideOverlay() {
        val intent = Intent(this, RecorderService::class.java)
            .setAction(RecorderService.ACTION_HIDE_OVERLAY)
        try {
            startService(intent)
        } catch (t: Throwable) {
            Log.e("MainActivity", "No se pudo ocultar la cámara", t)
        }
        renderOverlay(false)
    }

    private fun bindService() {
        if (isBound || bindingRequested) return
        bindingRequested = true
        try {
            val ok = bindService(
                Intent(this, RecorderService::class.java),
                connection,
                Context.BIND_AUTO_CREATE
            )
            if (!ok) bindingRequested = false
        } catch (t: Throwable) {
            Log.w("MainActivity", "No se pudo vincular el servicio", t)
            bindingRequested = false
        }
    }

    private fun requestPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= 33 &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(permissions.toTypedArray())
    }

    private fun openRecordings() {
        try {
            val projection = arrayOf(MediaStore.Video.Media._ID)
            val selection = "${MediaStore.Video.Media.BUCKET_DISPLAY_NAME}=?"
            val cursor = contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                arrayOf("ReaccionCam"),
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )
            cursor?.use {
                if (it.moveToFirst()) {
                    val id = it.getLong(0)
                    val uri: Uri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    val view = Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "video/mp4")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(view)
                    return
                }
            }
            Toast.makeText(this, "Aún no hay grabaciones", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "No se pudo abrir la galería", Toast.LENGTH_SHORT).show()
        }
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun hasCameraAndAudio(): Boolean {
        return hasPermission(Manifest.permission.CAMERA) &&
            hasPermission(Manifest.permission.RECORD_AUDIO)
    }

    // ---------------------------------------------------------------------
    // Callbacks del servicio
    // ---------------------------------------------------------------------

    override fun onStateChanged(state: RecorderService.State) {
        renderState(state)
    }

    override fun onOverlayChanged(visible: Boolean) {
        renderOverlay(visible)
        if (lastState == RecorderService.State.IDLE) {
            renderState(lastState)
        }
    }

    override fun onError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onZoomChanged(maxZoom: Float, current: Float) {
        val slider = binding.zoomSlider
        val max = maxZoom.coerceAtLeast(1f)
        // El máximo real lo decide la cámara (y cambia al voltearla).
        if (slider.valueTo != max && max > slider.valueFrom) {
            slider.valueTo = max
        }
        val value = current.coerceIn(slider.valueFrom, slider.valueTo)
        if (abs(slider.value - value) > 0.01f) {
            slider.value = value
        }
        binding.zoomValue.text = formatZoom(value)
    }

    private fun formatZoom(value: Float): String {
        return String.format(Locale.getDefault(), "%.1f×", value)
    }
}
