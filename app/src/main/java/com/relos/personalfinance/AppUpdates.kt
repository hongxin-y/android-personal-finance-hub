package com.relos.personalfinance

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

class UpdateFileProvider : FileProvider()

internal data class AppRelease(
    val versionCode: Long,
    val versionName: String,
    val minSdk: Int,
    val sizeBytes: Long,
    val sha256: String,
    val signerSha256: String,
) {
    val apkPath get() = "apk/android-fin-app-$versionCode-$sha256.apk"

    companion object {
        const val MAX_APK_BYTES = 256L * 1024 * 1024
        private val digestPattern = Regex("[0-9a-f]{64}")
        private val versionPattern = Regex("[0-9A-Za-z][0-9A-Za-z.+_-]{0,63}")

        fun parse(body: String, packageName: String): AppRelease {
            try {
                val json = JSONObject(body)
                val release = AppRelease(
                    versionCode = json.getLong("versionCode"),
                    versionName = json.getString("versionName"),
                    minSdk = json.getInt("minSdk"),
                    sizeBytes = json.getLong("sizeBytes"),
                    sha256 = json.getString("sha256"),
                    signerSha256 = json.getString("signerSha256"),
                )
                require(json.getInt("schemaVersion") == 1 && json.getString("applicationId") == packageName)
                require(release.versionCode > 0 && release.minSdk > 0)
                require(release.sizeBytes in 1..MAX_APK_BYTES && versionPattern.matches(release.versionName))
                require(digestPattern.matches(release.sha256) && digestPattern.matches(release.signerSha256))
                require(json.getString("apkUrl") == release.apkPath)
                return release
            } catch (e: Exception) {
                throw UpdateRejected("NAS 返回的版本信息无效。", e)
            }
        }
    }
}

internal class UpdateRejected(message: String, cause: Throwable? = null) : IOException(message, cause)

internal class AppUpdateClient(private val context: Context) {
    private val packageManager = context.packageManager
    private val packageName = context.packageName

    /** Called on Dispatchers.IO. A stale manifest also leaves the installed version in place. */
    fun check(): AppRelease? {
        val release = get("latest.json") { connection ->
            connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    if (output.size() + count > MAX_MANIFEST_BYTES) {
                        throw UpdateRejected("NAS 返回的版本信息过大。")
                    }
                    output.write(buffer, 0, count)
                }
                AppRelease.parse(output.toString(Charsets.UTF_8.name()), packageName)
            }
        }
        return release.takeIf { validateCandidate(it) }
    }

    suspend fun download(release: AppRelease, onProgress: (Int, Boolean) -> Unit): File {
        try {
            return downloadOnce(release) { onProgress(it, false) }
        } catch (rejected: UpdateRejected) {
            throw rejected
        } catch (failure: IOException) {
            if (context.cacheDir.usableSpace < release.sizeBytes) {
                throw UpdateRejected("手机空间不足，请清理存储空间后重试。", failure)
            }
            // One fresh transfer of this exact release after an interrupted connection.
            onProgress(0, true)
            delay(1_000)
            return downloadOnce(release) { onProgress(it, true) }
        }
    }

    /** Download to a private temporary file. Share only after all checks have passed. */
    private suspend fun downloadOnce(release: AppRelease, onProgress: (Int) -> Unit): File {
        if (!validateCandidate(release)) throw UpdateRejected("此版本已安装，请重新检查更新。")
        val cache = context.cacheDir
        val verified = File(cache, "verified-update")
        if (!verified.isDirectory && !verified.mkdirs()) throw IOException("Cannot create update directory")
        val partial = File(cache, "ledger-update-in-progress.apk")
        val target = File(verified, "本地账本-${release.versionName}.apk")
        val coroutine = currentCoroutineContext()
        try {
            get(release.apkPath) { connection ->
                val length = connection.contentLengthLong
                if (length >= 0 && length != release.sizeBytes) {
                    throw UpdateRejected("安装包长度异常，请重新检查更新。")
                }
                val hash = MessageDigest.getInstance("SHA-256")
                var received = 0L
                var progress = -1
                connection.inputStream.use { input ->
                    partial.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            coroutine.ensureActive()
                            val count = input.read(buffer)
                            if (count == -1) break
                            received += count
                            if (received > release.sizeBytes) {
                                throw UpdateRejected("安装包长度异常，请重新检查更新。")
                            }
                            output.write(buffer, 0, count)
                            hash.update(buffer, 0, count)
                            val percent = (received * 100 / release.sizeBytes).toInt()
                            if (percent != progress) {
                                progress = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
                if (received < release.sizeBytes) throw IOException("Incomplete APK transfer")
                if (hash.digest().hex() != release.sha256) {
                    throw UpdateRejected("安装包校验失败，请重新检查更新。")
                }
            }
            // Android's archive parser reads the signing certificate and version from the APK itself.
            // The system installer independently verifies the update when the user confirms.
            @Suppress("DEPRECATION")
            val archive = packageManager.getPackageArchiveInfo(partial.absolutePath, signingFlags())
            if (archive == null || archive.packageName != packageName ||
                archive.code() != release.versionCode || archive.versionName != release.versionName ||
                archive.applicationInfo?.minSdkVersion?.let { it > Build.VERSION.SDK_INT } != false ||
                archive.signers() != setOf(release.signerSha256)
            ) {
                throw UpdateRejected("安装包的应用、版本或签名与当前账本不匹配。")
            }
            coroutine.ensureActive()
            verified.listFiles()?.filter { it.extension == "apk" }?.forEach { it.delete() }
            if (!partial.renameTo(target)) throw IOException("Cannot save verified update")
            return target
        } finally {
            partial.delete()
        }
    }

    private fun validateCandidate(release: AppRelease): Boolean {
        @Suppress("DEPRECATION")
        val installed = packageManager.getPackageInfo(packageName, signingFlags())
        if (release.versionCode <= installed.code()) return false
        if (release.minSdk > Build.VERSION.SDK_INT) throw UpdateRejected("新版要求更高的 Android 版本。")
        if (installed.signers() != setOf(release.signerSha256)) {
            throw UpdateRejected("NAS 上的新版与当前账本签名不一致。")
        }
        return true
    }

    private inline fun <T> get(path: String, read: (HttpURLConnection) -> T): T {
        val connection = URL("$UPDATE_ORIGIN/$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 8_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw UpdateRejected("NAS 暂时无法提供此更新，请稍后重试。")
            }
            return read(connection)
        } finally {
            connection.disconnect()
        }
    }

    @Suppress("DEPRECATION")
    private fun signingFlags() = if (Build.VERSION.SDK_INT >= 28) {
        PackageManager.GET_SIGNING_CERTIFICATES
    } else {
        PackageManager.GET_SIGNATURES
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun PackageInfo.signers(): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures
        return signatures.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).hex()
        }.toSet()
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    companion object {
        private const val UPDATE_ORIGIN = "http://100.117.33.27:8768"
        private const val MAX_MANIFEST_BYTES = 16 * 1024
    }
}
