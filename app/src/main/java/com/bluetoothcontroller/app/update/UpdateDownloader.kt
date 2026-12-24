package com.bluetoothcontroller.app.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class UpdateDownloader(private val context: Context) {

    data class Progress(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val progressFraction: Float
    )

    suspend fun downloadApk(
        releaseInfo: ReleaseInfo,
        onProgress: (Progress) -> Unit
    ): DownloadResult = withContext(Dispatchers.IO) {
        val targetDir = File(context.cacheDir, "updates")
        if (!targetDir.exists()) {
            targetDir.mkdirs()
        }

        if (!UpdateChecker.isTrustedGitHubUrl(releaseInfo.downloadUrl)) {
            return@withContext DownloadResult.Error("Недопустимый адрес загрузки обновления")
        }

        // Clean name (prevent path traversal from remote asset name)
        val rawName = File(releaseInfo.apkFileName).name
        val safeFileName = if (rawName.isNotBlank() && rawName.endsWith(".apk", ignoreCase = true)) {
            rawName
        } else {
            "BTController-${releaseInfo.versionName}.apk"
        }
        val targetFile = File(targetDir, safeFileName)
        val tempFile = File(targetDir, "$safeFileName.download")

        // Reuse cached file only if integrity and signing certificate match
        if (targetFile.exists()) {
            if (verifyApkFile(targetFile, releaseInfo)) {
                Log.d(TAG, "Verified cached APK reused: ${targetFile.absolutePath}")
                onProgress(Progress(targetFile.length(), targetFile.length(), 1.0f))
                return@withContext DownloadResult.Success(targetFile)
            } else {
                targetFile.delete()
            }
        }

        var connection: HttpURLConnection? = null
        var inputStream: InputStream? = null
        var outputStream: FileOutputStream? = null

        try {
            var currentUrl = releaseInfo.downloadUrl
            var redirectsCount = 0
            val maxRedirects = 10
            var finalConnection: HttpURLConnection? = null

            // Follow HTTP redirects manually (Github Release Assets redirect to S3/Azure with 302)
            while (redirectsCount < maxRedirects) {
                val url = URL(currentUrl)
                if (!url.protocol.equals("https", ignoreCase = true)) {
                    throw IllegalStateException("Разрешена загрузка только по HTTPS")
                }
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "BTController-Android")
                }
                connection = conn

                val status = conn.responseCode
                if (status == HttpURLConnection.HTTP_MOVED_TEMP ||
                    status == HttpURLConnection.HTTP_MOVED_PERM ||
                    status == HttpURLConnection.HTTP_SEE_OTHER ||
                    status == 307 || status == 308
                ) {
                    val newUrl = conn.getHeaderField("Location")
                    conn.disconnect()
                    connection = null
                    if (newUrl.isNullOrEmpty()) {
                        throw IllegalStateException("Редирект без заголовка Location")
                    }
                    currentUrl = URL(url, newUrl).toString()
                    redirectsCount++
                } else if (status == HttpURLConnection.HTTP_OK) {
                    finalConnection = conn
                    break
                } else {
                    throw IllegalStateException("Ошибка сервера: HTTP $status")
                }
            }

            if (finalConnection == null) {
                throw IllegalStateException("Слишком много перенаправлений при загрузке")
            }
            val totalBytes = if (releaseInfo.apkSize > 0) {
                releaseInfo.apkSize
            } else {
                finalConnection.contentLength.toLong()
            }

            inputStream = finalConnection.inputStream
            outputStream = FileOutputStream(tempFile)

            val buffer = ByteArray(8 * 1024)
            var downloadedBytes = 0L
            var bytesRead: Int

            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                if (!coroutineContext.isActive) {
                    tempFile.delete()
                    return@withContext DownloadResult.Cancelled
                }

                outputStream.write(buffer, 0, bytesRead)
                downloadedBytes += bytesRead

                val fraction = if (totalBytes > 0) {
                    (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
                } else {
                    0f
                }
                onProgress(Progress(downloadedBytes, totalBytes, fraction))
            }

            outputStream.flush()
            outputStream.close()
            outputStream = null

            if (!verifyApkFile(tempFile, releaseInfo)) {
                tempFile.delete()
                return@withContext DownloadResult.Error("Проверка подписи или целостности APK не пройдена")
            }

            // Rename temp to target
            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }

            // Remove stale APK/download files from cache directory
            targetDir.listFiles()?.forEach { file ->
                if (file.absolutePath != targetFile.absolutePath &&
                    (file.name.endsWith(".apk", ignoreCase = true) ||
                     file.name.endsWith(".download", ignoreCase = true))
                ) {
                    file.delete()
                }
            }

            Log.d(TAG, "Download finished and verified successfully: ${targetFile.absolutePath}")
            DownloadResult.Success(targetFile)
        } catch (e: Exception) {
            Log.e(TAG, "Download error", e)
            tempFile.delete()
            if (!coroutineContext.isActive) {
                DownloadResult.Cancelled
            } else {
                DownloadResult.Error(e.localizedMessage ?: "Ошибка скачивания файла обновления")
            }
        } finally {
            try {
                outputStream?.close()
                inputStream?.close()
                connection?.disconnect()
            } catch (_: Exception) {}
        }
    }

    private fun verifyApkFile(file: File, releaseInfo: ReleaseInfo): Boolean {
        if (!file.exists() || file.length() <= 0L) return false
        if (releaseInfo.apkSize > 0L && file.length() != releaseInfo.apkSize) {
            Log.w(TAG, "APK size mismatch: actual=${file.length()}, expected=${releaseInfo.apkSize}")
            return false
        }

        val expectedSha256 = releaseInfo.sha256Digest
        if (!expectedSha256.isNullOrBlank()) {
            val actualSha256 = computeSha256Hex(file)
            if (actualSha256 == null ||
                !MessageDigest.isEqual(
                    actualSha256.toByteArray(Charsets.US_ASCII),
                    expectedSha256.lowercase().toByteArray(Charsets.US_ASCII)
                )
            ) {
                Log.w(TAG, "APK SHA-256 mismatch")
                return false
            }
        }

        return verifyApkSignature(file)
    }

    private fun computeSha256Hex(file: File): String? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(8 * 1024)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to compute SHA-256", e)
            null
        }
    }

    private fun verifyApkSignature(apkFile: File): Boolean {
        return try {
            val pm = context.packageManager
            val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
            }
            if (archiveInfo == null) return false

            if (archiveInfo.packageName != context.packageName) {
                Log.w(TAG, "APK package name mismatch: ${archiveInfo.packageName}")
                return false
            }

            val installedInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            }

            val archiveDigests = getSignerDigests(archiveInfo)
            val installedDigests = getSignerDigests(installedInfo)
            val matches = archiveDigests.isNotEmpty() &&
                installedDigests.isNotEmpty() &&
                archiveDigests.any { installedDigests.contains(it) }
            if (!matches) {
                Log.w(TAG, "APK signing certificate mismatch")
            }
            matches
        } catch (e: Exception) {
            Log.e(TAG, "Failed to verify APK signature", e)
            false
        }
    }

    private fun getSignerDigests(packageInfo: android.content.pm.PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = packageInfo.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    sealed interface DownloadResult {
        data class Success(val file: File) : DownloadResult
        data class Error(val message: String) : DownloadResult
        object Cancelled : DownloadResult
    }

    companion object {
        private const val TAG = "UpdateDownloader"
    }
}
