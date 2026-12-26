package com.signalguard.s24.platform.updater

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.signalguard.s24.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

sealed class ApkInspectionResult {
    data class Valid(
        val file: File,
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
        val currentVersionName: String,
        val currentVersionCode: Long
    ) : ApkInspectionResult() {
        val isNewer: Boolean get() = versionCode > currentVersionCode
        val isSameVersion: Boolean get() = versionCode == currentVersionCode
        val isDowngrade: Boolean get() = versionCode < currentVersionCode
    }

    data class Invalid(val reason: String) : ApkInspectionResult()
}

sealed class InstallLaunchResult {
    data object Launched : InstallLaunchResult()
    data object RequiresInstallPermission : InstallLaunchResult()
    data class Error(val reason: String) : InstallLaunchResult()
}

sealed class GitHubUpdateResult {
    data class UpdateAvailable(
        val tagName: String,
        val versionName: String,
        val downloadUrl: String,
        val releaseNotes: String,
        val assetSizeBytes: Long
    ) : GitHubUpdateResult()

    data class UpToDate(val latestTag: String) : GitHubUpdateResult()
    data class Error(val reason: String) : GitHubUpdateResult()
}

/**
 * In-place APK updater supporting GitHub Releases and local APK files.
 *
 * - Local flow: copies the selected APK to `cacheDir/updates/update.apk`.
 * - GitHub flow: queries `https://api.github.com/repos/4NTx/CellWatch/releases/latest`
 *   (HTTPS only, `HttpURLConnection` + `org.json.JSONObject`, zero extra dependencies) and
 *   downloads the `*-release.apk` asset to `cacheDir/updates/github-update.apk` after clearing
 *   previous staged files.
 * - Both flows strictly enforce `packageName == "com.signalguard.s24"`, compare `versionCode`,
 *   and launch the Android package installer via `FileProvider`.
 */
class AppUpdateManager(private val context: Context) {

    private val appContext = context.applicationContext

    private val updatesDir: File
        get() = File(appContext.cacheDir, UPDATES_DIR_NAME)

    private val stagedApkFile: File
        get() = File(updatesDir, STAGED_APK_NAME)

    suspend fun checkLatestGitHubRelease(
        currentVersionName: String,
        repoSlug: String = REPO_SLUG
    ): GitHubUpdateResult = withContext(Dispatchers.IO) {
        if (!REPO_SLUG_REGEX.matches(repoSlug)) {
            return@withContext GitHubUpdateResult.Error("Invalid GitHub repository slug.")
        }

        val apiUrl = "https://api.github.com/repos/$repoSlug/releases/latest"
        var connection: HttpURLConnection? = null
        try {
            val url = URL(apiUrl)
            if (!isHttpsUrl(url)) {
                return@withContext GitHubUpdateResult.Error("Connection blocked: URL is not HTTPS.")
            }

            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = GITHUB_API_TIMEOUT_MS
                readTimeout = GITHUB_API_TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("X-GitHub-Api-Version", GITHUB_API_VERSION)
            }

            val code = connection.responseCode
            when (code) {
                HttpURLConnection.HTTP_OK -> Unit
                HttpURLConnection.HTTP_NOT_FOUND ->
                    return@withContext GitHubUpdateResult.Error(
                        "No published releases found in $repoSlug."
                    )
                HttpURLConnection.HTTP_FORBIDDEN, 429 ->
                    return@withContext GitHubUpdateResult.Error(
                        "GitHub API rate limit reached. Try again later."
                    )
                else ->
                    return@withContext GitHubUpdateResult.Error(
                        "GitHub returned HTTP $code while checking for updates."
                    )
            }

            val body = readBoundedText(connection, MAX_API_RESPONSE_BYTES)
            val json = JSONObject(body)
            val tagName = json.optString("tag_name").trim()
            if (tagName.isEmpty()) {
                return@withContext GitHubUpdateResult.Error(
                    "Invalid GitHub response: missing release tag."
                )
            }

            val latestVersion = normalizeVersion(tagName)
            if (compareSemVer(latestVersion, currentVersionName) <= 0) {
                return@withContext GitHubUpdateResult.UpToDate(tagName)
            }

            val assets = json.optJSONArray("assets")
                ?: return@withContext GitHubUpdateResult.Error(
                    "Release $tagName has no attached assets."
                )

            var matchedUrl: String? = null
            var matchedSize = 0L
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val assetName = asset.optString("name").trim()
                if (assetName.endsWith(RELEASE_APK_SUFFIX)) {
                    val urlCandidate = asset.optString("browser_download_url").trim()
                    if (isHttpsUrlString(urlCandidate)) {
                        matchedUrl = urlCandidate
                        matchedSize = asset.optLong("size", 0L).coerceAtLeast(0L)
                        break
                    }
                }
            }

            if (matchedUrl == null) {
                return@withContext GitHubUpdateResult.Error(
                    "Release $tagName found, but no HTTPS '$RELEASE_APK_SUFFIX' asset was located."
                )
            }

            val releaseNotes = json.optString("body").trim()
            GitHubUpdateResult.UpdateAvailable(
                tagName = tagName,
                versionName = latestVersion,
                downloadUrl = matchedUrl,
                releaseNotes = releaseNotes,
                assetSizeBytes = matchedSize
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            GitHubUpdateResult.Error(
                "Network failure while checking GitHub: ${io.message ?: "no connection"}."
            )
        } catch (t: Throwable) {
            GitHubUpdateResult.Error(
                "Error checking GitHub updates: ${t.message ?: t.javaClass.simpleName}."
            )
        } finally {
            connection?.disconnect()
        }
    }

    suspend fun downloadReleaseApk(
        downloadUrl: String,
        onProgress: (Int) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        if (!isHttpsUrlString(downloadUrl)) {
            return@withContext null
        }

        var connection: HttpURLConnection? = null
        var tempFile: File? = null
        try {
            if (!updatesDir.exists() && !updatesDir.mkdirs()) {
                return@withContext null
            }
            clearUpdatesDirInternal()

            val targetFile = File(updatesDir, GITHUB_APK_NAME)
            val tmp = File(updatesDir, "$GITHUB_APK_NAME.tmp")
            tempFile = tmp

            var currentUrl = URL(downloadUrl)
            var responseCode = -1
            var redirects = 0
            while (redirects <= MAX_REDIRECTS) {
                currentCoroutineContext().ensureActive()
                if (!isHttpsUrl(currentUrl)) {
                    return@withContext null
                }

                connection?.disconnect()
                val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = DOWNLOAD_TIMEOUT_MS
                    readTimeout = DOWNLOAD_TIMEOUT_MS
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Accept", "application/octet-stream")
                }
                connection = conn
                responseCode = conn.responseCode

                if (responseCode in REDIRECT_CODES) {
                    val location = conn.getHeaderField("Location")?.trim().orEmpty()
                    if (location.isEmpty()) {
                        return@withContext null
                    }
                    val nextUrl = URL(currentUrl, location)
                    if (!isHttpsUrl(nextUrl)) {
                        return@withContext null
                    }
                    currentUrl = nextUrl
                    redirects++
                    continue
                }
                break
            }

            val finalConn = connection ?: return@withContext null
            if (responseCode != HttpURLConnection.HTTP_OK) {
                return@withContext null
            }

            val contentLength = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                finalConn.contentLengthLong
            } else {
                finalConn.contentLength.toLong()
            }
            if (contentLength > MAX_APK_BYTES) {
                return@withContext null
            }

            onProgress(0)
            var lastReportedProgress = 0
            var totalRead = 0L

            finalConn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        totalRead += read
                        if (totalRead > MAX_APK_BYTES) {
                            output.flush()
                            tmp.delete()
                            return@withContext null
                        }
                        output.write(buffer, 0, read)
                        if (contentLength > 0L) {
                            val pct = ((totalRead * 100L) / contentLength).toInt().coerceIn(0, 100)
                            if (pct > lastReportedProgress) {
                                lastReportedProgress = pct
                                onProgress(pct)
                            }
                        }
                    }
                    output.flush()
                }
            }

            if (totalRead <= 0L) {
                tmp.delete()
                return@withContext null
            }

            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tmp.renameTo(targetFile)) {
                tmp.copyTo(targetFile, overwrite = true)
                tmp.delete()
            }
            tempFile = null
            if (lastReportedProgress < 100) {
                onProgress(100)
            }
            targetFile
        } catch (ce: CancellationException) {
            tempFile?.delete()
            throw ce
        } catch (_: Throwable) {
            tempFile?.delete()
            null
        } finally {
            connection?.disconnect()
        }
    }

    suspend fun inspectPickedApk(uri: Uri): ApkInspectionResult = withContext(Dispatchers.IO) {
        try {
            if (!updatesDir.exists() && !updatesDir.mkdirs()) {
                return@withContext ApkInspectionResult.Invalid(
                    "Unable to prepare temporary update directory."
                )
            }
            clearUpdatesDirInternal()

            val destination = stagedApkFile
            val tempFile = File(updatesDir, "$STAGED_APK_NAME.tmp")
            if (tempFile.exists()) {
                tempFile.delete()
            }

            val inputStream = appContext.contentResolver.openInputStream(uri)
                ?: return@withContext ApkInspectionResult.Invalid(
                    "Unable to open the selected APK file."
                )

            var bytesCopied = 0L
            inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        bytesCopied += read
                        if (bytesCopied > MAX_APK_BYTES) {
                            output.flush()
                            tempFile.delete()
                            return@withContext ApkInspectionResult.Invalid(
                                "Selected file exceeds the maximum size limit for a CellWatch update."
                            )
                        }
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }

            if (bytesCopied == 0L) {
                tempFile.delete()
                return@withContext ApkInspectionResult.Invalid("The selected file is empty.")
            }

            if (destination.exists()) {
                destination.delete()
            }
            if (!tempFile.renameTo(destination)) {
                tempFile.copyTo(destination, overwrite = true)
                tempFile.delete()
            }

            inspectArchiveFile(destination)
        } catch (se: SecurityException) {
            ApkInspectionResult.Invalid(
                "Permission denied reading the selected APK: ${se.message ?: "access denied"}."
            )
        } catch (io: IOException) {
            ApkInspectionResult.Invalid(
                "Error copying APK: ${io.message ?: "read/write failure"}."
            )
        } catch (t: Throwable) {
            ApkInspectionResult.Invalid(
                "Error validating APK: ${t.message ?: t.javaClass.simpleName}."
            )
        }
    }

    suspend fun inspectApk(file: File): ApkInspectionResult = withContext(Dispatchers.IO) {
        try {
            if (!file.exists() || !file.isFile || file.length() == 0L) {
                return@withContext ApkInspectionResult.Invalid(
                    "Downloaded APK file is missing or empty."
                )
            }
            inspectArchiveFile(file)
        } catch (t: Throwable) {
            ApkInspectionResult.Invalid(
                "Error validating APK: ${t.message ?: t.javaClass.simpleName}."
            )
        }
    }

    private fun inspectArchiveFile(file: File): ApkInspectionResult {
        val archiveInfo = readPackageArchiveInfo(file.absolutePath)
            ?: run {
                file.delete()
                return ApkInspectionResult.Invalid(
                    "Invalid or corrupted archive. Select a valid APK."
                )
            }

        val apkPackage = archiveInfo.packageName.orEmpty()
        if (apkPackage != EXPECTED_PACKAGE_NAME) {
            file.delete()
            return ApkInspectionResult.Invalid(
                "Incompatible package ($apkPackage). Expected: $EXPECTED_PACKAGE_NAME."
            )
        }

        val apkVersionCode = extractVersionCode(archiveInfo)
        val apkVersionName = archiveInfo.versionName?.takeIf { it.isNotBlank() } ?: "unknown"

        return ApkInspectionResult.Valid(
            file = file,
            packageName = apkPackage,
            versionName = apkVersionName,
            versionCode = apkVersionCode,
            currentVersionName = BuildConfig.VERSION_NAME,
            currentVersionCode = BuildConfig.VERSION_CODE.toLong()
        )
    }

    fun canRequestPackageInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { appContext.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
    }

    fun createUnknownAppSourcesIntent(): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${appContext.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun launchInstall(apkFile: File): InstallLaunchResult {
        if (!apkFile.exists() || !apkFile.isFile || apkFile.length() == 0L) {
            return InstallLaunchResult.Error("The validated APK is no longer available in cache.")
        }

        if (!canRequestPackageInstalls()) {
            return InstallLaunchResult.RequiresInstallPermission
        }

        return try {
            val contentUri = FileProvider.getUriForFile(
                appContext,
                FILE_PROVIDER_AUTHORITY,
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(installIntent)
            InstallLaunchResult.Launched
        } catch (se: SecurityException) {
            InstallLaunchResult.Error(
                "System blocked the installer: ${se.message ?: "permission denied"}."
            )
        } catch (t: Throwable) {
            InstallLaunchResult.Error(
                "Unable to launch the Android package installer: ${t.message ?: t.javaClass.simpleName}."
            )
        }
    }

    fun clearStagedUpdate() {
        runCatching {
            clearUpdatesDirInternal()
        }
    }

    private fun clearUpdatesDirInternal() {
        val dir = updatesDir
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            runCatching {
                if (child.isDirectory) child.deleteRecursively() else child.delete()
            }
        }
    }

    private fun readBoundedText(connection: HttpURLConnection, maxBytes: Int): String {
        val buffer = ByteArray(8 * 1024)
        var total = 0
        val out = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IOException("Response exceeds safety size limit.")
                }
                out.write(buffer, 0, read)
            }
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun readPackageArchiveInfo(apkPath: String): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.packageManager.getPackageArchiveInfo(
                    apkPath,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getPackageArchiveInfo(apkPath, 0)
            }
        }.getOrNull()
    }

    private fun extractVersionCode(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    companion object {
        const val REPO_SLUG = "4NTx/CellWatch"
        const val EXPECTED_PACKAGE_NAME = "com.signalguard.s24"
        const val FILE_PROVIDER_AUTHORITY = "com.signalguard.s24.fileprovider"
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        private const val UPDATES_DIR_NAME = "updates"
        private const val STAGED_APK_NAME = "update.apk"
        private const val GITHUB_APK_NAME = "github-update.apk"
        private const val RELEASE_APK_SUFFIX = "-release.apk"
        private const val USER_AGENT = "CellWatch"
        private const val GITHUB_API_VERSION = "2022-11-28"
        private const val GITHUB_API_TIMEOUT_MS = 8_000
        private const val DOWNLOAD_TIMEOUT_MS = 15_000
        private const val MAX_REDIRECTS = 5
        private const val MAX_API_RESPONSE_BYTES = 1 * 1024 * 1024
        private const val COPY_BUFFER_SIZE = 32 * 1024
        private const val MAX_APK_BYTES = 100L * 1024L * 1024L
        private val REPO_SLUG_REGEX = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")
        private val REDIRECT_CODES = setOf(
            HttpURLConnection.HTTP_MOVED_PERM,
            HttpURLConnection.HTTP_MOVED_TEMP,
            HttpURLConnection.HTTP_SEE_OTHER,
            307,
            308
        )

        internal fun isHttpsUrl(url: URL): Boolean {
            return url.protocol.equals("https", ignoreCase = true) && url.host.isNotBlank()
        }

        internal fun isHttpsUrlString(raw: String): Boolean {
            if (!raw.startsWith("https://", ignoreCase = true)) return false
            return runCatching { isHttpsUrl(URL(raw)) }.getOrDefault(false)
        }

        internal fun normalizeVersion(raw: String): String {
            return raw.trim().removePrefix("v").removePrefix("V")
        }

        internal fun compareSemVer(a: String, b: String): Int {
            val cleanA = normalizeVersion(a).substringBefore('-').substringBefore('+')
            val cleanB = normalizeVersion(b).substringBefore('-').substringBefore('+')
            val partsA = cleanA.split('.').map { it.toIntOrNull() ?: 0 }
            val partsB = cleanB.split('.').map { it.toIntOrNull() ?: 0 }
            val maxLen = maxOf(partsA.size, partsB.size, 3)
            for (i in 0 until maxLen) {
                val va = partsA.getOrElse(i) { 0 }
                val vb = partsB.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }
    }
}
