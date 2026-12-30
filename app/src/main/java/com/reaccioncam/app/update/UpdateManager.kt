package com.reaccioncam.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.reaccioncam.app.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Actualizador propio: consulta la última release del repositorio en GitHub,
 * descarga el APK y abre el instalador del sistema.
 *
 * Es lo mismo que hacen las apps que se actualizan solas fuera de Play Store:
 * Android siempre muestra una confirmación antes de instalar.
 */
class UpdateManager(private val context: Context) {

    data class Release(
        val version: String,
        val downloadUrl: String,
        val sha256: String?,
        val sizeBytes: Long
    )

    private val executor = Executors.newSingleThreadExecutor()

    fun currentVersion(): String = BuildConfig.VERSION_NAME

    /** Busca una versión más nueva que la instalada. `null` = ya está al día. */
    fun check(onResult: (Result<Release?>) -> Unit) {
        executor.execute {
            val result = try {
                Result.success(fetchLatestRelease())
            } catch (t: Throwable) {
                Result.failure(t)
            }
            onResult(result)
        }
    }

    private fun fetchLatestRelease(): Release? {
        val connection = URL(API_URL).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 12_000
            connection.readTimeout = 12_000
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "ReaccionCam-Updater")
            val code = connection.responseCode
            if (code != 200) {
                throw IOException("GitHub respondió $code")
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").removePrefix("v").trim()
            if (tag.isEmpty()) return null

            val assets = json.optJSONArray("assets") ?: return null
            var url: String? = null
            var digest: String? = null
            var size = 0L
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name") != APK_ASSET_NAME) continue
                url = asset.optString("browser_download_url")
                digest = asset.optString("digest").removePrefix("sha256:").ifBlank { null }
                size = asset.optLong("size", 0L)
                break
            }
            if (url.isNullOrBlank()) return null

            return if (compareVersions(tag, currentVersion()) > 0) {
                Release(tag, url, digest, size)
            } else {
                null
            }
        } finally {
            connection.disconnect()
        }
    }

    /** Descarga y verifica el APK. Devuelve el archivo listo para instalar. */
    fun download(
        release: Release,
        onProgress: (Int) -> Unit,
        onResult: (Result<File>) -> Unit
    ) {
        executor.execute {
            val result = try {
                Result.success(downloadInternal(release, onProgress))
            } catch (t: Throwable) {
                Result.failure(t)
            }
            onResult(result)
        }
    }

    private fun downloadInternal(release: Release, onProgress: (Int) -> Unit): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "ReaccionCam-${release.version}.apk")

        val connection = URL(release.downloadUrl).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "ReaccionCam-Updater")
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("Descarga falló con $code")
            }
            val total = connection.contentLengthLong.takeIf { it > 0 }
                ?: release.sizeBytes.takeIf { it > 0 }
                ?: 0L
            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            var lastPercent = -1
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        copied += read
                        if (total > 0) {
                            val percent = (copied * 100 / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            }
            if (total > 0 && copied < total) {
                throw IOException("Descarga incompleta ($copied de $total bytes)")
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val expected = release.sha256?.lowercase()
            if (!expected.isNullOrBlank() && expected != hash) {
                target.delete()
                throw IOException("El archivo descargado no coincide con el esperado")
            }
            return target
        } catch (t: Throwable) {
            target.delete()
            throw t
        } finally {
            connection.disconnect()
        }
    }

    fun canInstallPackages(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return context.packageManager.canRequestPackageInstalls()
    }

    fun openInstallPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            context.startActivity(
                Intent(Settings.ACTION_SECURITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun install(file: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.updates",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    companion object {
        private const val API_URL =
            "https://api.github.com/repos/dallinacv2/ReaccionCam/releases/latest"
        private const val APK_ASSET_NAME = "ReaccionCam.apk"

        /** Compara versiones tipo "1.10" > "1.9". */
        fun compareVersions(a: String, b: String): Int {
            val pa = a.split('.', '-', '+')
            val pb = b.split('.', '-', '+')
            val count = maxOf(pa.size, pb.size)
            for (i in 0 until count) {
                val va = pa.getOrNull(i)?.toIntOrNull() ?: 0
                val vb = pb.getOrNull(i)?.toIntOrNull() ?: 0
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }
    }
}
