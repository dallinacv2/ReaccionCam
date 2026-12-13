package com.reaccioncam.app

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * Actividad invisible que pide el permiso de captura de pantalla y arranca la
 * grabación. Se usa desde el botón flotante para no sacar al usuario de la app
 * que está grabando.
 */
class ProjectionPermissionActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.projection_unavailable, Toast.LENGTH_LONG).show()
            finish()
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
            startActivityForResult(intent, REQUEST_CODE)
        } catch (t: Throwable) {
            Toast.makeText(this, R.string.projection_denied, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CODE) return
        if (resultCode == RESULT_OK && data != null) {
            val intent = Intent(this, RecorderService::class.java).apply {
                action = RecorderService.ACTION_START_RECORDING
                putExtra(RecorderService.EXTRA_RESULT_CODE, resultCode)
                putExtra(RecorderService.EXTRA_RESULT_DATA, data)
            }
            try {
                ContextCompat.startForegroundService(this, intent)
            } catch (t: Throwable) {
                Toast.makeText(this, R.string.projection_denied, Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, R.string.projection_denied, Toast.LENGTH_LONG).show()
        }
        finish()
    }

    companion object {
        private const val REQUEST_CODE = 1001
    }
}
