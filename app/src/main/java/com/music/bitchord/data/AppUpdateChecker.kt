package com.music.bitchord.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.music.bitchord.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/**
 * BitChord (rinrin.ver) ships as a sideloaded APK off GitHub Releases rather
 * than through a store, so this checks `rinrin-tkg3/bitchord-carplay` Releases
 * once per launch (and on demand from Settings) and compares release tags
 * against the running build.
 *
 * Updates are always user-confirmed via `UpdateAvailableDialog` before any APK
 * is downloaded or handed to the Android system package installer.
 */
object AppUpdateChecker {

    data class UpdateInfo(
        val version: String,
        val releaseUrl: String,
        val apkUrl: String?,
        /** SHA-256 GitHub published for the asset, without the `sha256:` prefix. */
        val apkSha256: String? = null,
        val apkSize: Long? = null,
        /** The release's own Markdown body, shown as this update's "what's new". */
        val notes: String?,
    )

    internal data class UpdateAsset(
        val name: String,
        val url: String,
        val sha256: String?,
        val size: Long?,
    )

    /** Outcome of the latest update check, surfaced by Settings' manual check row. */
    sealed interface CheckState {
        data object Idle : CheckState
        data object Checking : CheckState
        data object UpToDate : CheckState
        data class Available(val info: UpdateInfo) : CheckState
        data class Failed(val message: String) : CheckState
    }

    private const val CACHE_SUBDIR = "updates"

    internal const val REPO_SLUG = "rinrin-tkg3/bitchord-carplay"
    internal const val RELEASES_PAGE_URL = "https://github.com/$REPO_SLUG/releases"

    /**
     * Queries the recent GitHub Releases list rather than `/releases/latest`
     * because this repository also publishes the iOS CarPlay `.ipa` under the
     * rolling `latest` tag. Filtering releases lets Android updates coexist
     * cleanly with the iOS CarPlay release.
     */
    private const val RELEASES_API_URL =
        "https://api.github.com/repos/$REPO_SLUG/releases?per_page=15"

    private val json = Json { ignoreUnknownKeys = true }

    private val _available = MutableStateFlow<UpdateInfo?>(null)
    val available = _available.asStateFlow()

    private val _checkState = MutableStateFlow<CheckState>(CheckState.Idle)
    val checkState = _checkState.asStateFlow()

    private val _showDialogRequest = MutableStateFlow(0)
    val showDialogRequest = _showDialogRequest.asStateFlow()

    /** Where this update's APK download currently stands, for the dialog's progress row. */
    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Downloading(val fraction: Float) : DownloadState
        data class Ready(val file: File) : DownloadState
        data class Failed(val message: String) : DownloadState
    }

    private val _download = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val download = _download.asStateFlow()

    /** Set from the UI thread when the user cancels; polled between network reads. */
    @Volatile
    private var downloadCancelled = false

    /** Asks the main UI to open the confirmation [UpdateAvailableDialog] now. */
    fun requestShowDialog() {
        if (_available.value != null) {
            _showDialogRequest.value += 1
        }
    }

    suspend fun check(manual: Boolean = false): CheckState = withContext(Dispatchers.IO) {
        _checkState.value = CheckState.Checking
        val result = runCatching {
            val request = Request.Builder()
                .url(RELEASES_API_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "BitChord-rinrin/${BuildConfig.VERSION_NAME}")
                .build()
            val body = Http.transportClient.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "HTTP ${response.code}" }
                response.body?.string() ?: error("Empty response")
            }
            val parsed = json.parseToJsonElement(body)
            val releases = when (parsed) {
                is JsonArray -> parsed
                is JsonObject -> JsonArray(listOf(parsed))
                else -> JsonArray(emptyList())
            }
            val best = selectLatestRelease(
                releases = releases,
                currentVersion = BuildConfig.VERSION_NAME,
                supportedAbis = Build.SUPPORTED_ABIS.toList(),
                prefix = BuildConfig.UPDATE_APK_PREFIX,
            )
            if (best != null) {
                _available.value = best
                CheckState.Available(best)
            } else {
                _available.value = null
                CheckState.UpToDate
            }
        }.getOrElse { error ->
            CheckState.Failed(error.message ?: "Update check failed")
        }
        _checkState.value = result
        if (manual && result is CheckState.Available) {
            requestShowDialog()
        }
        result
    }

    /**
     * Scans GitHub releases for the newest non-draft Android release targeting
     * this app, ignoring iOS-only releases (such as the `latest` `.ipa` tag).
     */
    internal fun selectLatestRelease(
        releases: JsonArray,
        currentVersion: String,
        supportedAbis: List<String>,
        prefix: String,
    ): UpdateInfo? {
        var best: UpdateInfo? = null
        for (element in releases) {
            val release = element as? JsonObject ?: continue
            if (release["draft"]?.jsonPrimitive?.booleanOrNull == true) continue
            val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull ?: continue
            val version = normalizeTagVersion(tag) ?: continue
            val url = release["html_url"]?.jsonPrimitive?.contentOrNull ?: RELEASES_PAGE_URL
            val asset = selectUpdateApk(release, supportedAbis, prefix)
            val isExplicitRinrinAndroidTag = tag.contains("rinrin", ignoreCase = true) ||
                tag.startsWith("android-v", ignoreCase = true)
            // Ignore non-Android releases (e.g. iOS-only `.ipa` releases) that
            // have neither a matching Android APK asset nor an Android tag.
            if (asset == null && !isExplicitRinrinAndroidTag) continue
            if (!isNewer(version, currentVersion)) continue
            if (best == null || isNewer(version, best.version)) {
                best = UpdateInfo(
                    version = version,
                    releaseUrl = url,
                    apkUrl = asset?.url,
                    apkSha256 = asset?.sha256,
                    apkSize = asset?.size,
                    notes = release["body"]?.jsonPrimitive?.contentOrNull,
                )
            }
        }
        return best
    }

    /**
     * Normalizes tags such as `v1.10.1-rinrin.2`, `rinrin-v1.10.1-rinrin.2`, or
     * `android-v1.10.1-rinrin.2` to `1.10.1-rinrin.2`. Returns null for rolling
     * non-version tags like `latest`.
     */
    internal fun normalizeTagVersion(tag: String): String? {
        val trimmed = tag.trim()
        val stripped = when {
            trimmed.startsWith("rinrin-v", ignoreCase = true) -> trimmed.drop("rinrin-v".length)
            trimmed.startsWith("android-v", ignoreCase = true) -> trimmed.drop("android-v".length)
            trimmed.startsWith("v", ignoreCase = true) -> trimmed.drop(1)
            else -> trimmed
        }
        return stripped.takeIf { it.isNotEmpty() && it.first().isDigit() }
    }

    /**
     * Wipes any APK left over from a previous run. Called once at cold start
     * so a downloaded update is only ever "Install Now" for the session that
     * downloaded it — the next launch starts clean rather than trying to work
     * out whether a leftover file is still good.
     */
    suspend fun clearCache(context: Context) = withContext(Dispatchers.IO) {
        File(context.cacheDir, CACHE_SUBDIR).listFiles()?.forEach { it.delete() }
    }

    /**
     * Pick this device's APK: its own ABI split first, then the universal file.
     * Every asset's published digest and size travel with it so the download
     * can be verified before the installer sees it.
     */
    internal fun selectUpdateApk(
        release: JsonObject,
        supportedAbis: List<String>,
        prefix: String,
    ): UpdateAsset? {
        val apks = release["assets"]?.jsonArray
            ?.mapNotNull { it as? JsonObject }
            ?.mapNotNull { asset ->
                val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val prefixBase = prefix.trimEnd('-')
                val ours = (name.startsWith(prefix, ignoreCase = true) ||
                    (prefixBase.isNotEmpty() && name.equals("$prefixBase.apk", ignoreCase = true))) &&
                    name.endsWith(".apk", ignoreCase = true) &&
                    asset["state"]?.jsonPrimitive?.contentOrNull == "uploaded"
                if (!ours) return@mapNotNull null
                val digest = asset["digest"]?.jsonPrimitive?.contentOrNull
                    ?.removePrefix("sha256:")
                    ?.takeIf { it.length == 64 }
                val size = asset["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                UpdateAsset(name, url, digest, size)
            }
            .orEmpty()

        supportedAbis.forEach { abi ->
            apks.firstOrNull { it.name.substringBeforeLast('.').endsWith("_$abi", ignoreCase = true) }
                ?.let { return it }
        }
        return apks.firstOrNull { asset ->
            val stem = asset.name.substringBeforeLast('.')
            val tail = if (stem.startsWith(prefix, ignoreCase = true)) stem.drop(prefix.length) else stem
            tail.none { it == '_' }
        }
    }

    /**
     * Streams the current update's APK into the app cache, reporting progress
     * through [download]. A finished file survives a cancelled dialog: until
     * the state is reset, "Install Now" comes straight back without a second
     * download.
     */
    suspend fun downloadApk(context: Context): Unit = withContext(Dispatchers.IO) {
        val info = _available.value ?: return@withContext
        val url = info.apkUrl ?: return@withContext
        downloadCancelled = false
        _download.value = DownloadState.Downloading(0f)

        runCatching {
            val dir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
            // Drop anything left over from an earlier attempt.
            dir.listFiles()?.forEach { it.delete() }
            val safeName = info.version.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val target = File(dir, "bitchord-$safeName.apk")

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "BitChord-rinrin/${BuildConfig.VERSION_NAME}")
                .build()
            val digest = MessageDigest.getInstance("SHA-256")
            var readTotal = 0L
            Http.transportClient.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Download failed: HTTP ${response.code}" }
                val body = response.body ?: error("Empty download body")
                val total = body.contentLength().takeIf { it > 0 }

                body.byteStream().use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (downloadCancelled) {
                                target.delete()
                                _download.value = DownloadState.Idle
                                return@withContext
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            readTotal += read
                            total?.let {
                                _download.value =
                                    DownloadState.Downloading((readTotal.toFloat() / it).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
            val expectedSize = info.apkSize
            val failure = when {
                expectedSize != null && readTotal != expectedSize -> "Downloaded APK size does not match the release"
                info.apkSha256 != null && !info.apkSha256.equals(actual, ignoreCase = true) ->
                    "Downloaded APK failed its SHA-256 check"
                else -> null
            }
            if (failure != null) {
                // Never leave a file that failed verification where a later
                // install could pick it up.
                target.delete()
                error(failure)
            }
            _download.value = DownloadState.Ready(target)
        }.onFailure { error ->
            _download.value = if (downloadCancelled) {
                DownloadState.Idle
            } else {
                DownloadState.Failed(error.message ?: "Download failed")
            }
        }
    }

    /** Stops an in-flight download; the next read loop sees this and bails. */
    fun cancelDownload() {
        downloadCancelled = true
    }

    /** Back to square one after a failure, so the dialog offers Download again. */
    fun resetDownload() {
        _download.value = DownloadState.Idle
    }

    /**
     * Hands a downloaded APK to the system installer.
     *
     * Sideloaded apps need the user's blessing per app ("install unknown apps");
     * without it the installer intent silently does nothing on most ROMs, so
     * the user is sent to that one switch first and taps Install again after.
     * Some TV builds have no such settings screen; there the installer is
     * launched anyway and shows its own "not allowed" prompt with a way in.
     */
    fun installApk(context: Context, file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val opened = runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                        .setData(Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
            if (opened) return
        }
        val archive = runCatching { context.packageManager.getPackageArchiveInfo(file.absolutePath, 0) }.getOrNull()
        if (!isExpectedPackage(archive?.packageName, context.packageName)) {
            file.delete()
            _download.value = DownloadState.Failed("Downloaded APK is not ${context.packageName}")
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val installIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK,
            )
        runCatching {
            context.startActivity(installIntent)
        }.onFailure { err ->
            _download.value = DownloadState.Failed(err.message ?: "Could not launch package installer")
        }
    }

    /** Whether a downloaded APK's package is the one installed; an unreadable archive is not. */
    internal fun isExpectedPackage(archivePackage: String?, ownPackage: String): Boolean =
        archivePackage != null && archivePackage == ownPackage

    /**
     * Parsed version supporting:
     * - Base numeric parts: `1.10.1`
     * - Custom `rinrin.ver` revisions: `1.10.1-rinrin.2` > `1.10.1-rinrin.1` > `1.10.1`
     * - Pre-release tags: `1.10.1` > `1.10.1-beta3` > `1.10.1-beta2`
     */
    private data class ParsedVersion(
        val parts: List<Int>,
        val rinrinRevision: Int?,
        val isPreRelease: Boolean,
        val preReleaseNumbers: List<Int>,
    )

    private val RINRIN_SUFFIX_REGEX = Regex("""^rinrin(?:\.?(\d+))?$""", RegexOption.IGNORE_CASE)
    private val DIGITS_REGEX = Regex("""\d+""")

    private fun parseVersion(raw: String): ParsedVersion {
        val cleaned = normalizeTagVersion(raw) ?: raw.trim()
        val dash = cleaned.indexOf('-')
        val base = if (dash >= 0) cleaned.substring(0, dash) else cleaned
        val suffix = if (dash >= 0) cleaned.substring(dash + 1) else null
        val baseParts = base.split(".").map { it.toIntOrNull() ?: 0 }

        if (suffix.isNullOrBlank()) {
            return ParsedVersion(baseParts, rinrinRevision = null, isPreRelease = false, preReleaseNumbers = emptyList())
        }
        val rinrinMatch = RINRIN_SUFFIX_REGEX.matchEntire(suffix)
        if (rinrinMatch != null) {
            val rev = rinrinMatch.groupValues[1].toIntOrNull() ?: 0
            return ParsedVersion(baseParts, rinrinRevision = rev, isPreRelease = false, preReleaseNumbers = emptyList())
        }
        val preNums = DIGITS_REGEX.findAll(suffix).mapNotNull { it.value.toIntOrNull() }.toList()
        return ParsedVersion(baseParts, rinrinRevision = null, isPreRelease = true, preReleaseNumbers = preNums)
    }

    /**
     * Returns true when [latest] is strictly newer than [current].
     *
     * Ordering for the same base version:
     * `1.10.1-beta1 < 1.10.1-beta2 < 1.10.1 < 1.10.1-rinrin.1 < 1.10.1-rinrin.2 < 1.10.2-rinrin.1`
     */
    internal fun isNewer(latest: String, current: String): Boolean {
        val l = parseVersion(latest)
        val c = parseVersion(current)
        for (i in 0 until maxOf(l.parts.size, c.parts.size)) {
            val a = l.parts.getOrElse(i) { 0 }
            val b = c.parts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        if (l.isPreRelease != c.isPreRelease) {
            return c.isPreRelease && !l.isPreRelease
        }
        if (l.isPreRelease) {
            for (i in 0 until maxOf(l.preReleaseNumbers.size, c.preReleaseNumbers.size)) {
                val a = l.preReleaseNumbers.getOrElse(i) { 0 }
                val b = c.preReleaseNumbers.getOrElse(i) { 0 }
                if (a != b) return a > b
            }
            return false
        }
        val lRev = l.rinrinRevision ?: -1
        val cRev = c.rinrinRevision ?: -1
        return lRev > cRev
    }
}
