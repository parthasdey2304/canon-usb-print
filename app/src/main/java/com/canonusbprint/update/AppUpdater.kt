package com.canonusbprint.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.canonusbprint.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure-JVM GitHub Releases update parser & version comparator (unit-testable without Robolectric).
 */
object UpdateVersionHelper {

    data class ReleaseAsset(
        val name: String,
        val sizeBytes: Long,
        val browserDownloadUrl: String,
        val apiUrl: String,
    )

    data class ReleaseInfo(
        val tagName: String,
        val normalizedVersion: String,
        val title: String,
        val notes: String,
        val htmlUrl: String,
        val apkAsset: ReleaseAsset?,
        val expectedSha256: String?,
    )

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").substringBefore('-').substringBefore('+').trim()

    /**
     * Compares dotted numeric semantic versions (e.g. "2.10.0" > "2.2.0", "v2.1.0" == "2.1.0").
     * Returns >0 if [candidate] is newer than [current], 0 if equal, <0 if older.
     */
    fun compareVersions(candidate: String, current: String): Int {
        val aParts = normalizeVersion(candidate).split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val bParts = normalizeVersion(current).split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(aParts.size, bParts.size)
        for (i in 0 until maxLen) {
            val av = aParts.getOrElse(i) { 0 }
            val bv = bParts.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    fun isNewerVersion(candidate: String, current: String): Boolean = compareVersions(candidate, current) > 0

    /** Extracts a 64-char SHA-256 hex digest from release notes if present (e.g. "SHA-256: `ABCD...`"). */
    fun extractSha256(body: String): String? {
        val regex = Regex("SHA-?256[^A-Fa-f0-9]{0,8}([A-Fa-f0-9]{64})", RegexOption.IGNORE_CASE)
        return regex.find(body)?.groupValues?.getOrNull(1)?.uppercase(Locale.US)
    }

    /** Only forward GitHub Authorization header when staying on the same host (prevents leaking tokens on CDN redirects). */
    fun shouldForwardAuthHeader(sourceUrl: String, redirectUrl: String): Boolean {
        val srcHost = runCatching { URL(sourceUrl).host.lowercase(Locale.US) }.getOrNull() ?: return false
        val dstHost = runCatching { URL(redirectUrl).host.lowercase(Locale.US) }.getOrNull() ?: return false
        return srcHost == dstHost
    }

    /**
     * Parses GitHub REST API `/repos/{owner}/{repo}/releases/latest` JSON payload using a tiny
     * zero-dependency pure-Kotlin parser so unit tests run cleanly on any JVM without Android stubs.
     */
    fun parseReleaseJson(jsonText: String): ReleaseInfo {
        val tag = findTopLevelString(jsonText, "tag_name")?.trim().orEmpty()
        val name = findTopLevelString(jsonText, "name")?.trim().orEmpty()
        val body = findTopLevelString(jsonText, "body")?.trim().orEmpty()
        val htmlUrl = findTopLevelString(jsonText, "html_url")?.trim().orEmpty()

        var preferredAsset: ReleaseAsset? = null
        val assetsArray = findTopLevelArraySlice(jsonText, "assets")
        if (assetsArray != null) {
            for (assetObj in splitTopLevelObjects(assetsArray)) {
                val assetName = findTopLevelString(assetObj, "name").orEmpty()
                if (!assetName.endsWith(".apk", ignoreCase = true)) continue
                val parsed = ReleaseAsset(
                    name = assetName,
                    sizeBytes = findTopLevelLong(assetObj, "size") ?: 0L,
                    browserDownloadUrl = findTopLevelString(assetObj, "browser_download_url").orEmpty(),
                    apiUrl = findTopLevelString(assetObj, "url").orEmpty(),
                )
                if (preferredAsset == null || assetName.equals("CanonUsbPrint.apk", ignoreCase = true)) {
                    preferredAsset = parsed
                }
            }
        }

        return ReleaseInfo(
            tagName = tag,
            normalizedVersion = normalizeVersion(tag),
            title = if (name.isBlank()) tag else name,
            notes = body,
            htmlUrl = htmlUrl,
            apkAsset = preferredAsset,
            expectedSha256 = extractSha256(body),
        )
    }

    private fun findTopLevelString(json: String, key: String): String? {
        val valueStart = findTopLevelValueStart(json, key) ?: return null
        if (valueStart >= json.length || json[valueStart] != '"') return null
        return parseJsonString(json, valueStart).first
    }

    private fun findTopLevelLong(json: String, key: String): Long? {
        val start = findTopLevelValueStart(json, key) ?: return null
        var i = start
        while (i < json.length && (json[i].isDigit() || json[i] == '-')) i++
        return json.substring(start, i).toLongOrNull()
    }

    private fun findTopLevelArraySlice(json: String, key: String): String? {
        val start = findTopLevelValueStart(json, key) ?: return null
        if (start >= json.length || json[start] != '[') return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until json.length) {
            val ch = json[i]
            if (inStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return json.substring(start + 1, i)
                }
            }
        }
        return null
    }

    private fun splitTopLevelObjects(arrayBody: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var objStart = -1
        var inStr = false
        var esc = false
        for (i in arrayBody.indices) {
            val ch = arrayBody[i]
            if (inStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{' -> {
                    if (depth == 0) objStart = i
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 0 && objStart >= 0) {
                        out.add(arrayBody.substring(objStart, i + 1))
                        objStart = -1
                    }
                }
            }
        }
        return out
    }

    private fun findTopLevelValueStart(json: String, targetKey: String): Int? {
        var i = 0
        var depth = 0
        while (i < json.length) {
            when (val ch = json[i]) {
                '{' , '[' -> {
                    depth++
                    i++
                }
                '}', ']' -> {
                    depth--
                    i++
                }
                '"' -> {
                    val (parsed, nextIdx) = parseJsonString(json, i)
                    i = nextIdx
                    if (depth == 1) {
                        var j = i
                        while (j < json.length && json[j].isWhitespace()) j++
                        if (j < json.length && json[j] == ':') {
                            j++
                            while (j < json.length && json[j].isWhitespace()) j++
                            if (parsed == targetKey) return j
                            i = j
                        }
                    }
                }
                else -> i++
            }
        }
        return null
    }

    private fun parseJsonString(s: String, startQuoteIdx: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = startQuoteIdx + 1
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                when (val esc = s[i + 1]) {
                    '"', '\\', '/' -> { sb.append(esc); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'u' -> {
                        if (i + 5 < s.length) {
                            val code = s.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) sb.append(code.toChar())
                            i += 6
                        } else {
                            i += 2
                        }
                    }
                    else -> { sb.append(esc); i += 2 }
                }
            } else if (ch == '"') {
                return sb.toString() to (i + 1)
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString() to s.length
    }

    fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }
}

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: UpdateVersionHelper.ReleaseInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val latestTag: String) : UpdateCheckResult()
    data class AuthRequired(val message: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

data class CacheCleanupReport(
    val updatedFromVersionName: String?,
    val deletedBytes: Long,
    val deletedFiles: Int,
) {
    val wasPostUpdateCleanup: Boolean
        get() = updatedFromVersionName != null
}

/**
 * Self-contained GitHub Releases updater + automatic post-update cache cleaner.
 *  - Zero external SDKs (uses HttpURLConnection + Android FileProvider, works API 19 -> API 36).
 *  - Never hardcodes any GitHub token; supports optional user-supplied read-only token for private repos.
 *  - Downloads APKs strictly to cacheDir/updates/update.apk, verifies ZIP header + SHA-256 (if published),
 *    and automatically deletes the downloaded APK and stale temp files once the new version launches.
 */
class AppUpdater(private val context: Context) {

    companion object {
        const val REPO_OWNER = "parthasdey2304"
        const val REPO_NAME = "canon-usb-print"
        private const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
        private const val PREFS_NAME = "canon_usb_print_prefs"
        private const val KEY_GITHUB_TOKEN = "github_read_token"
        private const val KEY_LAST_VERSION_CODE = "last_seen_version_code"
        private const val KEY_LAST_VERSION_NAME = "last_seen_version_name"
        private const val KEY_PENDING_UPDATE_TAG = "pending_update_tag"
        private const val UPDATE_DIR_NAME = "updates"
        private const val UPDATE_APK_NAME = "update.apk"
        private const val MAX_REDIRECTS = 5
        private const val STALE_TEMP_AGE_MS = 15_000L
        private const val STALE_APK_AGE_MS = 24L * 60L * 60L * 1000L
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getSavedToken(): String = prefs.getString(KEY_GITHUB_TOKEN, "")?.trim().orEmpty()

    fun saveToken(token: String) {
        prefs.edit().putString(KEY_GITHUB_TOKEN, token.trim()).apply()
    }

    fun clearToken() {
        prefs.edit().remove(KEY_GITHUB_TOKEN).apply()
    }

    fun getUpdateDir(): File = File(context.cacheDir, UPDATE_DIR_NAME)

    fun getUpdateApkFile(): File = File(getUpdateDir(), UPDATE_APK_NAME)

    /** Returns total bytes currently held in the app's cacheDir. */
    fun measureCacheBytes(): Long = folderSize(context.cacheDir)

    /**
     * Automatically cleans downloaded update APKs after an update completes (or if older than 24h),
     * plus removes leftover document conversion temp files so the app stays ultra-lean.
     */
    suspend fun cleanupAfterLaunch(): CacheCleanupReport = withContext(Dispatchers.IO) {
        val currentCode = BuildConfig.VERSION_CODE
        val currentName = BuildConfig.VERSION_NAME
        val prevCode = prefs.getInt(KEY_LAST_VERSION_CODE, 0)
        val prevName = prefs.getString(KEY_LAST_VERSION_NAME, null)
        val pendingTag = prefs.getString(KEY_PENDING_UPDATE_TAG, null)

        val isUpgrade = (prevCode in 1 until currentCode) ||
            (pendingTag != null && UpdateVersionHelper.compareVersions(currentName, pendingTag) >= 0)

        var deletedBytes = 0L
        var deletedFiles = 0

        // 1. Delete downloaded APK(s) once upgraded or stale (> 24h)
        val updatesDir = getUpdateDir()
        if (updatesDir.exists()) {
            val now = System.currentTimeMillis()
            updatesDir.listFiles()?.forEach { f ->
                val shouldDelete = isUpgrade || (now - f.lastModified() > STALE_APK_AGE_MS)
                if (shouldDelete) {
                    val sz = folderSize(f)
                    if (deleteRecursively(f)) {
                        deletedBytes += sz
                        deletedFiles++
                    }
                }
            }
            if (updatesDir.listFiles().isNullOrEmpty()) {
                runCatching { updatesDir.delete() }
            }
        }

        // 2. Sweep stale temporary input/PDF conversion files from prior sessions
        val workDir = File(context.cacheDir, "canon_print")
        if (workDir.exists()) {
            val now = System.currentTimeMillis()
            workDir.listFiles()?.forEach { f ->
                if (now - f.lastModified() > STALE_TEMP_AGE_MS) {
                    val sz = folderSize(f)
                    if (deleteRecursively(f)) {
                        deletedBytes += sz
                        deletedFiles++
                    }
                }
            }
        }

        val editor = prefs.edit()
            .putInt(KEY_LAST_VERSION_CODE, currentCode)
            .putString(KEY_LAST_VERSION_NAME, currentName)
        if (isUpgrade) {
            editor.remove(KEY_PENDING_UPDATE_TAG)
        }
        editor.apply()

        CacheCleanupReport(
            updatedFromVersionName = if (isUpgrade) (prevName ?: "previous version") else null,
            deletedBytes = deletedBytes,
            deletedFiles = deletedFiles,
        )
    }

    /** Manually purges all update APKs and temporary cache files (returns bytes freed). */
    suspend fun clearAllCache(): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        context.cacheDir.listFiles()?.forEach { f ->
            val sz = folderSize(f)
            if (deleteRecursively(f)) freed += sz
        }
        prefs.edit().remove(KEY_PENDING_UPDATE_TAG).apply()
        freed
    }

    /** Queries GitHub Releases latest endpoint (honoring optional private-repo read token). */
    suspend fun checkForUpdates(): UpdateCheckResult = withContext(Dispatchers.IO) {
        val token = getSavedToken()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "CanonUsbPrint/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.SDK_INT})")
                if (token.isNotEmpty()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            val code = conn.responseCode
            when (code) {
                HttpURLConnection.HTTP_OK -> {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val info = UpdateVersionHelper.parseReleaseJson(body)
                    if (info.tagName.isBlank()) {
                        return@withContext UpdateCheckResult.Error("GitHub returned a release without a version tag.")
                    }
                    if (UpdateVersionHelper.isNewerVersion(info.tagName, BuildConfig.VERSION_NAME)) {
                        UpdateCheckResult.UpdateAvailable(info)
                    } else {
                        UpdateCheckResult.UpToDate(BuildConfig.VERSION_NAME, info.tagName)
                    }
                }
                HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN -> {
                    UpdateCheckResult.AuthRequired(
                        "GitHub denied access (HTTP $code). If the repo is private, enter a valid read-only GitHub Token below."
                    )
                }
                HttpURLConnection.HTTP_NOT_FOUND -> {
                    val hint = if (token.isEmpty()) {
                        "No public release found (HTTP 404). This repo is private — paste a read-only GitHub Token below to check private releases, or make the repo public."
                    } else {
                        "Release or repo not found (HTTP 404). Check that your GitHub Token has read access to $REPO_OWNER/$REPO_NAME."
                    }
                    UpdateCheckResult.AuthRequired(hint)
                }
                else -> UpdateCheckResult.Error("GitHub check failed (HTTP $code).")
            }
        } catch (_: UnknownHostException) {
            UpdateCheckResult.Error("No internet connection — cannot check GitHub Releases.")
        } catch (e: IOException) {
            UpdateCheckResult.Error("Network error checking updates: ${e.message ?: "offline"}")
        } catch (e: Exception) {
            UpdateCheckResult.Error("Update check failed: ${e.message}")
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Downloads the release `.apk` into `cacheDir/updates/update.apk`, verifies ZIP magic bytes
     * and SHA-256 checksum (if present in release notes), and returns the downloaded [File].
     */
    suspend fun downloadUpdateApk(
        release: UpdateVersionHelper.ReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val asset = release.apkAsset
                ?: throw IOException("Release ${release.tagName} does not contain an .apk file.")

            val token = getSavedToken()
            // Private repos require the GitHub API asset URL with Accept: application/octet-stream
            val useApiUrl = token.isNotEmpty() && asset.apiUrl.isNotBlank()
            val startUrl = if (useApiUrl) asset.apiUrl else asset.browserDownloadUrl
            if (startUrl.isBlank()) throw IOException("Release asset download URL is missing.")

            val dir = getUpdateDir().apply { mkdirs() }
            // Remove any previous stale APK first so cache never stacks up
            dir.listFiles()?.forEach { deleteRecursively(it) }
            val outFile = getUpdateApkFile()

            val conn = openFollowingRedirects(
                startUrl = startUrl,
                token = token,
                accept = if (useApiUrl) "application/octet-stream" else "*/*",
            )
            try {
                val status = conn.responseCode
                if (status != HttpURLConnection.HTTP_OK) {
                    throw IOException("Download failed (HTTP $status). Check internet or GitHub token.")
                }
                val expectedLen = conn.contentLength.toLong().takeIf { it > 0L } ?: asset.sizeBytes
                val digest = MessageDigest.getInstance("SHA-256")
                var received = 0L

                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            received += n
                            onProgress(received, expectedLen)
                        }
                        out.flush()
                    }
                }

                // Basic APK sanity checks (ZIP magic + min realistic size)
                if (outFile.length() < 100_000L || !hasZipMagic(outFile)) {
                    deleteRecursively(outFile)
                    throw IOException("Downloaded file is not a valid APK (corrupted or HTML login redirect).")
                }

                // Verify SHA-256 if published in the release notes
                val expectedHash = release.expectedSha256
                if (!expectedHash.isNullOrBlank()) {
                    val actualHash = digest.digest().joinToString("") { String.format(Locale.US, "%02X", it) }
                    if (!actualHash.equals(expectedHash, ignoreCase = true)) {
                        deleteRecursively(outFile)
                        throw IOException("SHA-256 mismatch! Deleted unsafe download. Try again.")
                    }
                }

                prefs.edit().putString(KEY_PENDING_UPDATE_TAG, release.tagName).apply()
                outFile
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Returns true if Android allows this app to launch the APK installer (always true < API 26). */
    fun canInstallPackages(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    /** Opens Android's "Allow from this source" toggle for this app (API 26+). */
    fun buildUnknownSourcesIntent(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            null
        }

    /** Builds a FileProvider-backed APK install Intent safe from API 19 (KitKat) through API 36. */
    fun buildInstallIntent(apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun openFollowingRedirects(startUrl: String, token: String, accept: String): HttpURLConnection {
        var currentUrl = startUrl
        var sendAuth = token.isNotEmpty()
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "CanonUsbPrint/${BuildConfig.VERSION_NAME}")
                if (sendAuth && token.isNotEmpty()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 || code == 308
            ) {
                val location = conn.getHeaderField("Location") ?: return conn
                sendAuth = sendAuth && UpdateVersionHelper.shouldForwardAuthHeader(currentUrl, location)
                conn.disconnect()
                currentUrl = location
            } else {
                return conn
            }
        }
        throw IOException("Too many redirects while downloading update APK.")
    }

    private fun hasZipMagic(file: File): Boolean = runCatching {
        val head = ByteArray(4)
        val n = file.inputStream().use { it.read(head) }
        n >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
            head[2] == 0x03.toByte() && head[3] == 0x04.toByte()
    }.getOrDefault(false)

    private fun folderSize(target: File): Long {
        if (!target.exists()) return 0L
        if (target.isFile) return target.length()
        return target.listFiles()?.sumOf { folderSize(it) } ?: 0L
    }

    private fun deleteRecursively(target: File): Boolean {
        if (target.isDirectory) {
            target.listFiles()?.forEach { deleteRecursively(it) }
        }
        return target.delete()
    }
}
