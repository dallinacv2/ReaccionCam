package com.reaccioncam.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
import com.reaccioncam.app.update.UpdateManager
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

    private val updateManager by lazy { UpdateManager(this) }
    private var pendingUpdate: UpdateManager.Release? = null
    private var autoUpdateChecked = false

    private val prefs by lazy {
        getSharedPreferences(RecorderService.PREFS_NAME, MODE_PRIVATE)
    }
    private var audioDeviceCallback: AudioDeviceCallback? = null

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
        binding.micSwitch.isChecked = prefs.getBoolean(RecorderService.PREF_AUDIO_MIC, true)
        binding.internalAudioSwitch.isChecked =
            prefs.getBoolean(RecorderService.PREF_AUDIO_INTERNAL, false)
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
        registerAudioDeviceCallback()
        if (!hasCameraAndAudio() && !permissionsRequested) {
            permissionsRequested = true
            requestPermissions()
        }
    }

    override fun onStop() {
        super.onStop()
        unregisterAudioDeviceCallback()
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

        binding.updateStatus.text = getString(
            R.string.update_status_idle,
            updateManager.currentVersion()
        )
        binding.updateButton.setOnClickListener {
            val pending = pendingUpdate
            if (pending != null) {
                downloadUpdate(pending)
            } else {
                checkUpdates(manual = true)
            }
        }
        if (!autoUpdateChecked) {
            autoUpdateChecked = true
            binding.root.post { checkUpdates(manual = false) }
        }

        // Micrófono y audio del sistema son independientes: se puede usar
        // cualquiera de los dos o los dos a la vez (mezclados en el video).
        binding.micSwitch.setOnCheckedChangeListener { _, _ ->
            pushAudioOptions()
        }

        binding.internalAudioSwitch.setOnCheckedChangeListener { _, _ ->
            pushAudioOptions()
        }
        updateAudioNote()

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
        val mic = binding.micSwitch.isChecked
        val internal = binding.internalAudioSwitch.isChecked
        prefs.edit()
            .putBoolean(RecorderService.PREF_AUDIO_MIC, mic)
            .putBoolean(RecorderService.PREF_AUDIO_INTERNAL, internal)
            .apply()
        service?.setAudioOptions(mic, internal)
        updateAudioNote()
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
        updateAudioNote()
    }

    // ---------------------------------------------------------------------
    // Estado del audio (texto de ayuda y detección de audífonos)
    // ---------------------------------------------------------------------

    private fun registerAudioDeviceCallback() {
        if (audioDeviceCallback != null) return
        val manager = getSystemService(AudioManager::class.java) ?: return
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                updateAudioNote()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                updateAudioNote()
            }
        }
        audioDeviceCallback = callback
        try {
            manager.registerAudioDeviceCallback(callback, timerHandler)
        } catch (t: Throwable) {
            Log.w("MainActivity", "No se pudo vigilar los dispositivos de audio", t)
            audioDeviceCallback = null
        }
    }

    private fun unregisterAudioDeviceCallback() {
        val callback = audioDeviceCallback ?: return
        audioDeviceCallback = null
        try {
            getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(callback)
        } catch (_: Throwable) {
            // Ignorar.
        }
    }

    private fun hasHeadphones(): Boolean {
        val manager = getSystemService(AudioManager::class.java) ?: return false
        return try {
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

    private fun updateAudioNote() {
        if (!::binding.isInitialized) return
        val mic = binding.micSwitch.isChecked
        val internal = binding.internalAudioSwitch.isChecked
        val text = when {
            !mic && !internal -> getString(R.string.audio_status_none)
            mic && internal -> {
                if (hasHeadphones()) {
                    getString(R.string.audio_status_mix_headphones)
                } else {
                    getString(R.string.audio_status_mix_no_headphones)
                }
            }

            internal -> getString(R.string.audio_status_internal)
            else -> getString(R.string.audio_status_mic)
        }
        val warning = (!mic && !internal) ||
            (mic && internal && !hasHeadphones())
        binding.audioNote.text = text
        binding.audioNote.setTextColor(
            ContextCompat.getColor(this, if (warning) R.color.warning else R.color.text_secondary)
        )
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

    // ---------------------------------------------------------------------
    // Actualizaciones
    // ---------------------------------------------------------------------

    private fun checkUpdates(manual: Boolean) {
        if (manual) {
            binding.updateButton.isEnabled = false
            binding.updateStatus.text = getString(R.string.update_checking)
        }
        updateManager.check { result ->
            runOnUiThread {
                binding.updateButton.isEnabled = true
                result.onSuccess { release ->
                    if (release == null) {
                        Log.d(
                            "Updater",
                            "Al día: versión instalada ${updateManager.currentVersion()}"
                        )
                        pendingUpdate = null
                        binding.updateButton.text = getString(R.string.btn_check_updates)
                        binding.updateStatus.text = getString(
                            R.string.update_latest,
                            updateManager.currentVersion()
                        )
                        if (manual) {
                            Toast.makeText(
                                this,
                                getString(
                                    R.string.update_latest,
                                    updateManager.currentVersion()
                                ),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } else {
                        Log.d("Updater", "Versión nueva disponible: ${release.version}")
                        pendingUpdate = release
                        val version = "v" + release.version
                        binding.updateButton.text =
                            getString(R.string.btn_update_now, version)
                        binding.updateStatus.text =
                            getString(R.string.update_found, version)
                        if (manual) showUpdateDialog(release)
                    }
                }.onFailure {
                    binding.updateStatus.text = getString(
                        R.string.update_status_idle,
                        updateManager.currentVersion()
                    )
                    if (manual) {
                        Toast.makeText(
                            this,
                            R.string.update_no_network,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun showUpdateDialog(release: UpdateManager.Release) {
        AlertDialog.Builder(this)
            .setTitle(R.string.update_dialog_title)
            .setMessage(
                getString(
                    R.string.update_dialog_message,
                    "v" + release.version,
                    updateManager.currentVersion()
                )
            )
            .setPositiveButton(getString(R.string.btn_update_now, "v" + release.version)) { _, _ ->
                downloadUpdate(release)
            }
            .setNegativeButton(R.string.btn_later, null)
            .show()
    }

    private fun downloadUpdate(release: UpdateManager.Release) {
        if (!updateManager.canInstallPackages()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.update_install_permission_title)
                .setMessage(R.string.update_install_permission_message)
                .setPositiveButton(R.string.btn_open_settings) { _, _ ->
                    updateManager.openInstallPermissionSettings()
                }
                .setNegativeButton(R.string.btn_later, null)
                .show()
            return
        }
        binding.updateButton.isEnabled = false
        binding.updateStatus.text = getString(R.string.update_downloading, 0)
        updateManager.download(
            release,
            onProgress = { percent ->
                runOnUiThread {
                    binding.updateStatus.text =
                        getString(R.string.update_downloading, percent)
                }
            },
            onResult = { result ->
                runOnUiThread {
                    binding.updateButton.isEnabled = true
                    result.onSuccess { file ->
                        binding.updateStatus.text = getString(R.string.update_ready)
                        try {
                            updateManager.install(file)
                        } catch (t: Throwable) {
                            Log.e("MainActivity", "No se pudo abrir el instalador", t)
                            binding.updateStatus.text =
                                getString(R.string.update_download_error)
                            Toast.makeText(
                                this,
                                R.string.update_download_error,
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }.onFailure { error ->
                        Log.e("MainActivity", "Fallo descargando la actualización", error)
                        binding.updateStatus.text =
                            getString(R.string.update_download_error)
                        Toast.makeText(
                            this,
                            R.string.update_download_error,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        )
    }
}
