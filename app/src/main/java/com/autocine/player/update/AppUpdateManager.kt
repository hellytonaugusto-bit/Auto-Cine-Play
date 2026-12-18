package com.autocine.player.update

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import com.autocine.player.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

@Immutable
data class UpdateReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val notes: String,
    val apkUrl: String,
    val abi: String
)

@Immutable
sealed class UpdateStatus {
    data object Idle : UpdateStatus()
    data object Checking : UpdateStatus()
    data object UpToDate : UpdateStatus()
    data class Available(val info: UpdateReleaseInfo) : UpdateStatus()
    data class Downloading(val info: UpdateReleaseInfo, val progress: Float) : UpdateStatus()
    data class ReadyToInstall(val info: UpdateReleaseInfo, val apkFile: File) : UpdateStatus()
    data class Error(val message: String) : UpdateStatus()
}

/**
 * Gerenciador leve de atualização automática in-app (sem bibliotecas externas).
 * Consulta `update-manifest.json` publicado no GitHub Releases, escolhe automaticamente
 * a arquitetura exata da multimídia (armeabi-v7a / arm64-v8a / x86_64) e aciona o
 * instalador nativo do Android preservando todos os dados do usuário.
 */
object AppUpdateManager {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val MAX_REDIRECTS = 6

    private fun openFollowingRedirects(
        urlString: String,
        accept: String? = null,
        identityEncoding: Boolean = false
    ): HttpURLConnection {
        var currentUrl = urlString
        for (hop in 0..MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "VIDEON/${BuildConfig.VERSION_NAME}")
                if (accept != null) {
                    setRequestProperty("Accept", accept)
                }
                if (identityEncoding) {
                    setRequestProperty("Accept-Encoding", "identity")
                }
            }
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Redirecionamento inválido (HTTP $code)")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                continue
            }
            return conn
        }
        throw IllegalStateException("Muitos redirecionamentos ao conectar ao servidor.")
    }

    fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return runCatching {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(false)
    }

    suspend fun checkForUpdate(context: Context): UpdateStatus = withContext(Dispatchers.IO) {
        if (!isNetworkAvailable(context)) {
            return@withContext UpdateStatus.Error("Sem conexão com a internet.")
        }

        val rawJson = runCatching {
            val conn = openFollowingRedirects(
                urlString = BuildConfig.UPDATE_MANIFEST_URL,
                accept = "application/json",
                identityEncoding = false
            )
            try {
                if (conn.responseCode !in 200..299) {
                    return@withContext UpdateStatus.Error("Nenhuma atualização publicada ainda (HTTP ${conn.responseCode}).")
                }
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }.getOrElse { err ->
            return@withContext UpdateStatus.Error("Falha ao verificar: ${err.message ?: "rede indisponível"}")
        }

        runCatching {
            val root = JSONObject(rawJson)
            val remoteCode = root.optInt("versionCode", 0)
            val remoteName = root.optString("versionName", "")
            val notes = root.optString("notes", "Melhorias de velocidade e estabilidade.")
            val apksObj = root.optJSONObject("apks") ?: JSONObject()

            if (remoteCode <= BuildConfig.VERSION_CODE) {
                return@withContext UpdateStatus.UpToDate
            }

            // Seleciona automaticamente o APK compatível com a CPU do aparelho
            val supportedAbis = Build.SUPPORTED_ABIS.toList()
            var chosenAbi = ""
            var chosenUrl = ""
            for (abi in supportedAbis) {
                val url = apksObj.optString(abi, "")
                if (url.startsWith("http")) {
                    chosenAbi = abi
                    chosenUrl = url
                    break
                }
            }
            if (chosenUrl.isEmpty()) {
                val fallback = apksObj.optString("armeabi-v7a", "")
                if (fallback.startsWith("http")) {
                    chosenAbi = "armeabi-v7a"
                    chosenUrl = fallback
                }
            }
            if (chosenUrl.isEmpty()) {
                return@withContext UpdateStatus.Error("APK compatível (${supportedAbis.joinToString()}) não encontrado.")
            }

            UpdateStatus.Available(
                UpdateReleaseInfo(
                    versionCode = remoteCode,
                    versionName = remoteName.ifBlank { "v$remoteCode" },
                    notes = notes,
                    apkUrl = chosenUrl,
                    abi = chosenAbi
                )
            )
        }.getOrElse {
            UpdateStatus.Error("Manifesto de atualização inválido.")
        }
    }

    suspend fun downloadUpdate(
        context: Context,
        info: UpdateReleaseInfo,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.applicationContext.cacheDir, "updates").apply {
                if (!exists()) mkdirs()
            }
            // Limpa APKs antigos em cache para não ocupar armazenamento interno da central
            updatesDir.listFiles()?.forEach { it.delete() }

            val outFile = File(updatesDir, "videon-${info.versionCode}-${info.abi}.apk")
            val conn = openFollowingRedirects(
                urlString = info.apkUrl,
                accept = "application/octet-stream",
                identityEncoding = true
            )
            try {
                if (conn.responseCode !in 200..299) {
                    throw IllegalStateException("Erro no download (HTTP ${conn.responseCode})")
                }
                val totalBytes = conn.contentLengthLong
                var downloaded = 0L
                var lastReportedPct = -1

                conn.inputStream.use { input ->
                    BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastReportedPct) {
                                    lastReportedPct = pct
                                    onProgress(pct / 100f)
                                }
                            }
                        }
                        output.flush()
                    }
                }
                if (outFile.length() < 100_000L) {
                    outFile.delete()
                    throw IllegalStateException("Arquivo APK incompleto.")
                }
                onProgress(1f)
                outFile
            } finally {
                conn.disconnect()
            }
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): Boolean {
        val apkUri = runCatching {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
        }.getOrNull() ?: return false

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launchedView = runCatching {
            context.startActivity(viewIntent)
            true
        }.getOrDefault(false)
        if (launchedView) return true

        @Suppress("DEPRECATION")
        val legacyIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            data = apkUri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }
        return runCatching {
            context.startActivity(legacyIntent)
            true
        }.getOrDefault(false)
    }
}
