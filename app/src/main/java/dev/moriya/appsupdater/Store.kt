package dev.moriya.appsupdater

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One APK offered by the GitHub Releases source (the only
 * source since v0.2.0; the Drive/SAF source was removed).
 *
 * Items carry a [downloadUrl] and the release asset's own SHA-256
 * [assetDigest] as reported by the GitHub API; [update] holds the
 * release metadata synthesized from the release record (version
 * name from the tag, the digest as its sha256 — see GitHubSource),
 * so the download is verified against the asset record's hash. */
data class ApkItem(
    val project: String,
    val fileName: String,
    val size: Long,
    val modified: Long,
    val update: UpdateInfo?,
    val source: String = "GitHub",
    val downloadUrl: String? = null,
    val assetDigest: String? = null
)

data class UpdateInfo(
    val file: String,
    val buildId: Long?,
    val versionName: String?,
    val versionCode: Long?,
    val sha256: String?,
    val size: Long?
)

/** State shared between MainActivity and InstallReceiver. */
object AppState {
    @Volatile var pendingConfirmIntent: Intent? = null
    @Volatile var pendingConfirmFile: String? = null
}

object Store {
    private const val PREFS = "appsupdater-prefs"
    private const val KEY_STATUS_PREFIX = "status_"
    private const val KEY_STATUS_VER_PREFIX = "statusver_"
    private const val KEY_SHA_PREFIX = "sha_"

    const val ACTION_INSTALL_STATUS = "dev.moriya.appsupdater.INSTALL_STATUS"
    const val EXTRA_FILE = "file"
    const val DOWNLOADS_REL_PATH = "Download/apps-updater"
    const val DOWNLOADS_ABS_DIR = "/sdcard/Download/apps-updater"

    /**
     * APK file name -> package name hints, used only until the
     * row's own asset has been probed (see [packageFor]). A hint
     * is curation and can go stale when a project moves
     * repositories or renames its package: the yt-player.apk hint
     * still named app.ytplayer after the player had moved to the
     * yt-offline-player repository as dev.moriya.ytplayer, so
     * every row for that file showed "not installed" while the
     * app was in fact installed (the v0.2.7 bug). Probed values
     * therefore outrank hints.
     */
    val KNOWN_PACKAGES = mapOf(
        "phonenode-app.apk" to "dev.moriya.phonenode",
        "phonenode-helper.apk" to "dev.moriya.phonenode.helper",
        "phone-node-waker.apk" to "dev.moriya.phonenode.waker",
        "yt-player.apk" to "dev.moriya.ytplayer",
        "apps-updater.apk" to "dev.moriya.appsupdater",
        "mokavpn.apk" to "dev.moriya.vpn"
    )

    private const val KEY_PKG_PREFIX = "pkg2_"
    private const val KEY_PKG_VER_PREFIX = "pkg2ver_"

    /**
     * Identity under which a row's package is learned and looked
     * up: repository (project) + file name (v0.2.7). Until
     * v0.2.6 the key was the bare file name, so two repositories
     * publishing the same asset name (yt-player and
     * yt-offline-player both ship yt-player.apk) shared a single
     * package slot and could not hold different packages.
     */
    fun packageKey(item: ApkItem): String = "${item.project}/${item.fileName}"

    /**
     * What a learned package was learned FROM: the asset's
     * SHA-256 when the release carries one, else its version
     * name and size. When a newer release changes the asset, the
     * stored key no longer matches and the asset is probed
     * again, so a package rename shipped in a new release is
     * picked up instead of being masked by the old learned value.
     */
    fun packageVersionKey(item: ApkItem): String? =
        item.assetDigest ?: item.update?.sha256
            ?: item.update?.versionName?.let { "$it/${item.size}" }

    /** Package name learned by probing this row's own release
     *  asset (see PackageProbe), or null when never probed. */
    fun learnedPackage(context: Context, key: String): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PKG_PREFIX + key, null)

    /** The version key [learnedPackage] was learned from. */
    fun learnedPackageVersionKey(context: Context, key: String): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PKG_VER_PREFIX + key, null)

    fun learnPackage(
        context: Context, key: String, packageName: String, versionKey: String?
    ) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PKG_PREFIX + key, packageName)
            .putString(KEY_PKG_VER_PREFIX + key, versionKey)
            .apply()
    }

    /** True when the row's asset still needs a (re-)probe: no
     *  learned package, or the learned one came from a different
     *  asset version than the one now on offer. Files covered by
     *  the curated map are probed too — that is what verifies the
     *  map against the real asset. */
    fun packageProbeNeeded(context: Context, item: ApkItem): Boolean {
        val key = packageKey(item)
        learnedPackage(context, key) ?: return true
        val versionKey = packageVersionKey(item) ?: return false
        return learnedPackageVersionKey(context, key) != versionKey
    }

    /**
     * The package name for [item]'s row. A value probed from the
     * row's own current asset wins: it is the ground truth for
     * what installing this row would put on the device. The
     * curated [KNOWN_PACKAGES] hint is only a fallback for rows
     * not probed yet (or whose asset moved on since the last
     * probe), and a disagreement between a fresh probe and the
     * hint is logged. This reverses the pre-v0.2.7 precedence,
     * under which a stale hint silently overrode the real
     * package forever and the probe never ran for mapped files.
     */
    fun packageFor(context: Context, item: ApkItem): String? {
        val key = packageKey(item)
        val learned = learnedPackage(context, key)
        val hint = KNOWN_PACKAGES[item.fileName]
        if (learned != null && !packageProbeNeeded(context, item)) {
            if (hint != null && hint != learned) {
                Timing.logLine(
                    "package probed $learned for $key disagrees with known $hint; using probed"
                )
            }
            return learned
        }
        return hint ?: learned
    }

    // -- prefs ------------------------------------------------------------

    /**
     * Persist a per-file status together with the key of the
     * published artifact it was recorded against. Statuses outlive
     * the release they belong to otherwise: a "SHA-256 mismatch"
     * recorded against v0.1.2 was still displayed under v0.1.4's
     * metadata on a real device, long after it stopped describing
     * the current file. [statusFor] hides a status whose key no
     * longer matches the artifact now being offered.
     */
    fun setStatus(context: Context, fileName: String, status: String, versionKey: String? = null) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_STATUS_PREFIX + fileName, status)
        if (versionKey != null) {
            edit.putString(KEY_STATUS_VER_PREFIX + fileName, versionKey)
        } else {
            edit.remove(KEY_STATUS_VER_PREFIX + fileName)
        }
        edit.apply()
    }

    fun status(context: Context, fileName: String): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_STATUS_PREFIX + fileName, null)

    private fun statusKey(context: Context, fileName: String): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_STATUS_VER_PREFIX + fileName, null)

    /** Key identifying the artifact an [ApkItem] currently offers. */
    fun statusKeyFor(item: ApkItem): String? =
        item.update?.sha256 ?: item.update?.buildId?.toString()
            ?: item.update?.versionCode?.toString()

    /** The persisted status, unless it was recorded against a
     *  different artifact than the one [item] now offers. */
    fun statusFor(context: Context, item: ApkItem): String? {
        val text = status(context, item.fileName) ?: return null
        val offered = listOfNotNull(
            item.update?.versionCode?.toString(),
            item.update?.buildId?.toString(),
            item.update?.sha256
        )
        if (offered.isEmpty()) return text
        val recorded = statusKey(context, item.fileName)
        return if (recorded != null && recorded in offered) text else null
    }

    fun setDownloadedSha(context: Context, fileName: String, sha: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SHA_PREFIX + fileName, sha).apply()
    }

    fun downloadedSha(context: Context, fileName: String): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SHA_PREFIX + fileName, null)

    fun downloadedFile(context: Context, fileName: String): File =
        File(File(context.filesDir, "downloads").apply { mkdirs() }, fileName)

    // -- version tuples -----------------------------------------------------
    //
    // Update judgement (v0.2.0) compares version NAMES, not
    // versionCodes: the scan no longer downloads update.json, so
    // the latest versionCode is unknown, while the tag gives the
    // latest versionName and PackageManager gives the installed
    // one. All watched projects publish monotonic X.Y.Z names, so
    // ordering by name tuple is sound.

    /** See [Logic.versionTuple] (pure logic, unit-tested). */
    fun versionTuple(name: String?): List<Long>? = Logic.versionTuple(name)

    /** See [Logic.isUpdateAvailable] (pure logic, unit-tested). */
    fun isUpdateAvailable(latestName: String?, installedName: String?): Boolean? =
        Logic.isUpdateAvailable(latestName, installedName)

    // -- last-scan rows (stale-while-revalidate) -----------------------------
    //
    // The last completed scan's rows, persisted as JSON in
    // filesDir, so the next open (or refresh) can render them
    // immediately and replace them when the fresh scan lands.
    // Only the fields needed to render a row and start a download
    // are kept. Downloads started from a stale row stay safe: the
    // bytes are verified against the release asset's digest after
    // download (see download()).

    private const val LAST_SCAN_FILE = "last-scan.json"

    fun saveLastScan(context: Context, items: List<ApkItem>) {
        try {
            val arr = JSONArray()
            for (item in items) {
                arr.put(
                    JSONObject()
                        .put("project", item.project)
                        .put("fileName", item.fileName)
                        .put("size", item.size)
                        .put("modified", item.modified)
                        .put("versionName", item.update?.versionName ?: JSONObject.NULL)
                        .put("downloadUrl", item.downloadUrl ?: JSONObject.NULL)
                        .put("assetDigest", item.assetDigest ?: JSONObject.NULL)
                        .put("source", item.source)
                )
            }
            File(context.filesDir, LAST_SCAN_FILE).writeText(arr.toString())
        } catch (e: Exception) {
            // The cache is best-effort: losing it only costs the
            // instant first render, never correctness.
        }
    }

    fun loadLastScan(context: Context): List<ApkItem> {
        return try {
            val file = File(context.filesDir, LAST_SCAN_FILE)
            if (!file.exists()) return emptyList()
            val arr = JSONArray(file.readText())
            val out = mutableListOf<ApkItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val fileName = o.optString("fileName")
                if (fileName.isEmpty()) continue
                val digest = if (o.isNull("assetDigest")) null
                    else o.optString("assetDigest").ifEmpty { null }
                val size = o.optLong("size", -1L)
                out.add(
                    ApkItem(
                        project = o.optString("project"),
                        fileName = fileName,
                        size = size,
                        modified = o.optLong("modified", 0L),
                        update = UpdateInfo(
                            file = fileName,
                            buildId = null,
                            versionName = if (o.isNull("versionName")) null
                                else o.optString("versionName").ifEmpty { null },
                            versionCode = null,
                            sha256 = digest,
                            size = if (size > 0) size else null
                        ),
                        source = o.optString("source").ifEmpty { "GitHub" },
                        downloadUrl = if (o.isNull("downloadUrl")) null
                            else o.optString("downloadUrl").ifEmpty { null },
                        assetDigest = digest
                    )
                )
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    // -- item streams ---------------------------------------------------
    //
    // Producing the rows lives in GitHubSource. What stays here is
    // the byte path: an HTTPS stream of the release asset.

    /**
     * HTTP transport for the asset download path (v0.2.5):
     * Cronet, the Chromium network stack, provided by Google
     * Play services.
     *
     * Why: on the user's moto g05, both the platform
     * HttpURLConnection stack (v0.2.3 and earlier) and OkHttp
     * (v0.2.4) plateaued at ~4–5 MB/s for release assets —
     * single-stream and 8-way parallel alike, app CPU idle, on a
     * WiFi link negotiated at 390 Mbps with storage writing at
     * 746 MB/s — while Chrome pulled the same asset at ~21 MB/s
     * on the same phone in the same minutes, and a wired Mac on
     * the same gateway reached 18–56 MB/s. The bottleneck was
     * neither the network nor the flow count nor the HTTP
     * library's Java layer; what Chrome has that the Java stacks
     * do not is Cronet itself (QUIC, BBR, its own socket tuning),
     * so the download path now runs on Cronet. The scan / GitHub
     * API path still uses HttpURLConnection (small JSON,
     * unaffected).
     */
    @Volatile private var cronetEngine: CronetEngine? = null
    @Volatile private var cronetUnavailable = false

    /**
     * The shared Cronet engine, or null when Play services
     * cannot provide one (de-Googled devices, stale GMS). The
     * failure is cached and logged once; download paths then use
     * the legacy HttpURLConnection implementation below, so a
     * missing engine can never make downloads impossible.
     */
    private fun cronetOrNull(context: Context): CronetEngine? {
        if (cronetUnavailable) return null
        cronetEngine?.let { return it }
        synchronized(this) {
            if (cronetUnavailable) return null
            cronetEngine?.let { return it }
            return try {
                val engine = CronetEngine.Builder(context.applicationContext)
                    .enableHttp2(true)
                    .enableQuic(true)
                    .build()
                cronetEngine = engine
                engine
            } catch (e: Exception) {
                cronetUnavailable = true
                Timing.logLine(
                    "cronet unavailable (${e.javaClass.simpleName}); " +
                        "downloads fall back to HttpURLConnection"
                )
                null
            }
        }
    }

    /** Outcome of one ranged fetch (v0.2.8). [RANGE_IGNORED]
     *  means the server answered 200 to a Range request: its body
     *  is the whole file, not the requested slice, so nothing was
     *  written at the segment offset. The pre-v0.2.8 code wrote
     *  that body at the offset and only then noticed the status,
     *  corrupting the partial file it was trying to resume. */
    private enum class RangeOutcome { OK, RANGE_IGNORED, FAILED }

    /** Parse a Content-Range header ("bytes start-end/total").
     *  Returns (start, end, totalOrNull), or null when absent or
     *  unparseable. */
    private fun parseContentRange(value: String?): Triple<Long, Long, Long?>? {
        if (value == null) return null
        val m = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""").matchEntire(value.trim()) ?: return null
        return Triple(
            m.groupValues[1].toLong(),
            m.groupValues[2].toLong(),
            m.groupValues[3].toLongOrNull()
        )
    }

    /** True when a Content-Range header confirms exactly the
     *  slice that was requested. A missing header is accepted
     *  only when the status is 206 and the byte count also
     *  matches (checked by the caller); a present-but-different
     *  header is never accepted. */
    private fun contentRangeMatches(
        header: String?, start: Long, end: Long, total: Long
    ): Boolean {
        val parsed = parseContentRange(header) ?: return header == null
        return parsed.first == start && parsed.second == end &&
            (parsed.third == null || total <= 0 || parsed.third == total)
    }

    /** Legacy stream for one item (HttpURLConnection), used only
     *  when Cronet is unavailable on the device. Single-stream
     *  fallback only: the caller truncates before writing. */
    private fun openItemStreamLegacy(context: Context, item: ApkItem): InputStream? {
        val url = item.downloadUrl ?: return null
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 120_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "AppsUpdater")
            setRequestProperty("Accept", "application/octet-stream")
            setRequestProperty("Cache-Control", "no-cache")
        }
        if (conn.responseCode !in 200..299) {
            val code = conn.responseCode
            conn.disconnect()
            throw IllegalStateException("GitHub から取得できませんでした (HTTP $code)")
        }
        return conn.inputStream
    }

    /** Legacy ranged fetch (HttpURLConnection, manual redirects
     *  re-carrying the Range header), used only when Cronet is
     *  unavailable on the device. Writes at most the requested
     *  slice, at its offset, and only after the 206 status and
     *  Content-Range have been verified. */
    private fun fetchRangeLegacy(
        file: File, startUrl: String, start: Long, end: Long, total: Long,
        onChunk: (Int) -> Unit
    ): RangeOutcome {
        var url = startUrl
        var redirects = 0
        while (true) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 120_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "AppsUpdater")
                    setRequestProperty("Accept", "application/octet-stream")
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("Range", "bytes=$start-$end")
                }
                when (val code = conn.responseCode) {
                    in 300..399 -> {
                        val location = conn.getHeaderField("Location")
                            ?: return RangeOutcome.FAILED
                        if (++redirects > 5) return RangeOutcome.FAILED
                        url = URL(URL(url), location).toString()
                    }
                    200 -> return RangeOutcome.RANGE_IGNORED
                    206 -> {
                        if (!contentRangeMatches(
                                conn.getHeaderField("Content-Range"), start, end, total
                            )
                        ) {
                            return RangeOutcome.FAILED
                        }
                        val want = end - start + 1
                        var got = 0L
                        RandomAccessFile(file, "rw").use { raf ->
                            raf.seek(start)
                            conn.inputStream.use { input ->
                                val buf = ByteArray(256 * 1024)
                                while (got < want) {
                                    val n = input.read(
                                        buf, 0, minOf(buf.size.toLong(), want - got).toInt()
                                    )
                                    if (n < 0) break
                                    raf.write(buf, 0, n)
                                    got += n
                                    onChunk(n)
                                }
                            }
                            raf.fd.sync()
                        }
                        return if (got == want) RangeOutcome.OK else RangeOutcome.FAILED
                    }
                    else -> return RangeOutcome.FAILED
                }
            } catch (e: Exception) {
                return RangeOutcome.FAILED
            } finally {
                conn?.disconnect()
            }
        }
    }

    /** Result of one Cronet GET: the HTTP status, and whether
     *  the response was accepted by the caller's [accept] check
     *  (a rejected response is cancelled before any body byte
     *  reaches the sink). */
    private data class CronetResult(val status: Int, val accepted: Boolean)

    /**
     * Perform one GET through Cronet, delivering body chunks to
     * [sink] in order on a single callback thread, blocking the
     * caller until the request finishes. [accept] is consulted
     * with the status and headers as soon as they arrive, before
     * the body is read: returning false cancels the request and
     * no byte is delivered. That ordering is what makes ranged
     * resume safe — a 200 answer to a Range request is rejected
     * before its whole-file body can be written at a segment
     * offset. Throws on transport failure (including a [sink]
     * exception, which cancels the request).
     */
    private fun cronetGet(
        context: Context, url: String, range: String?,
        accept: (Int, Map<String, List<String>>) -> Boolean = { _, _ -> true },
        sink: (ByteArray, Int) -> Unit
    ): CronetResult {
        val latch = CountDownLatch(1)
        val status = AtomicLong(-1)
        val accepted = AtomicBoolean(false)
        val failure = AtomicReference<Exception?>(null)
        val callback = object : UrlRequest.Callback() {
            override fun onRedirectReceived(
                request: UrlRequest, info: UrlResponseInfo, newLocationUrl: String
            ) {
                request.followRedirect()
            }

            override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                status.set(info.httpStatusCode.toLong())
                val ok = try {
                    accept(info.httpStatusCode, info.allHeaders)
                } catch (e: Exception) {
                    failure.compareAndSet(null, e)
                    false
                }
                accepted.set(ok)
                if (ok) {
                    request.read(ByteBuffer.allocateDirect(256 * 1024))
                } else {
                    request.cancel()
                    latch.countDown()
                }
            }

            override fun onReadCompleted(
                request: UrlRequest, info: UrlResponseInfo, buffer: ByteBuffer
            ) {
                try {
                    buffer.flip()
                    val n = buffer.remaining()
                    if (n > 0) {
                        val bytes = ByteArray(n)
                        buffer.get(bytes)
                        sink(bytes, n)
                    }
                    buffer.clear()
                    request.read(buffer)
                } catch (e: Exception) {
                    failure.compareAndSet(null, e)
                    request.cancel()
                    latch.countDown()
                }
            }

            override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                latch.countDown()
            }

            override fun onFailed(
                request: UrlRequest, info: UrlResponseInfo?, error: CronetException
            ) {
                // A failure after a deliberate rejection-cancel is
                // not an error: the caller reads `accepted`.
                if (accepted.get()) failure.compareAndSet(null, error)
                latch.countDown()
            }

            override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
                latch.countDown()
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val engine = cronetOrNull(context)
                ?: throw IllegalStateException("cronet unavailable")
            val builder = engine.newUrlRequestBuilder(url, callback, executor)
                .setHttpMethod("GET")
                .addHeader("User-Agent", "AppsUpdater")
                .addHeader("Accept", "application/octet-stream")
                .addHeader("Cache-Control", "no-cache")
            if (range != null) builder.addHeader("Range", range)
            builder.build().start()
            latch.await()
        } finally {
            executor.shutdown()
        }
        failure.get()?.let { throw it }
        return CronetResult(status.get().toInt(), accepted.get())
    }

    /** Ranged fetch through Cronet: see [fetchRangeLegacy] for
     *  the contract. The status/Content-Range check runs in
     *  [cronetGet]'s accept step, before any byte is written. */
    private fun fetchRangeCronet(
        context: Context, file: File, url: String,
        start: Long, end: Long, total: Long,
        onChunk: (Int) -> Unit
    ): RangeOutcome {
        return try {
            val want = end - start + 1
            var got = 0L
            var rangeIgnored = false
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(start)
                val result = cronetGet(
                    context, url, "bytes=$start-$end",
                    accept = { code, headers ->
                        when {
                            code == 200 -> {
                                rangeIgnored = true
                                false
                            }
                            code == 206 -> contentRangeMatches(
                                headers.entries.firstOrNull {
                                    it.key.equals("content-range", ignoreCase = true)
                                }?.value?.firstOrNull(),
                                start, end, total
                            )
                            else -> false
                        }
                    }
                ) { bytes, n ->
                    // Never write past the requested slice, even
                    // if the server sends more than it promised.
                    val room = want - got
                    if (room > 0) {
                        val write = minOf(n.toLong(), room).toInt()
                        raf.write(bytes, 0, write)
                        got += write
                        onChunk(write)
                    }
                }
                raf.fd.sync()
                when {
                    rangeIgnored -> RangeOutcome.RANGE_IGNORED
                    result.accepted && got == want -> RangeOutcome.OK
                    else -> RangeOutcome.FAILED
                }
            }
        } catch (e: Exception) {
            RangeOutcome.FAILED
        }
    }

    private fun fetchRange(
        context: Context, file: File, url: String,
        start: Long, end: Long, total: Long,
        onChunk: (Int) -> Unit
    ): RangeOutcome =
        if (cronetOrNull(context) == null) {
            fetchRangeLegacy(file, url, start, end, total, onChunk)
        } else {
            fetchRangeCronet(context, file, url, start, end, total, onChunk)
        }

    // -- package info -------------------------------------------------------

    fun installedInfo(context: Context, packageName: String): PackageInfo? =
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }

    fun archiveInfo(context: Context, file: File): PackageInfo? =
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            }
        } catch (e: Exception) {
            null
        }

    // -- download -----------------------------------------------------------

    data class DownloadResult(
        val file: File,
        val sha256: String,
        val bytes: Long,
        /** True when a previously completed file already matched
         *  the offered size/digest and nothing was fetched. */
        val alreadyDownloaded: Boolean = false,
        /** Bytes that were already stored when this run started
         *  (resumed partial download). */
        val resumedBytes: Long = 0,
        /** The APK is complete and verified in internal storage,
         *  but publishing the copy into Download/ failed. The
         *  next run republishes locally without re-downloading. */
        val publishFailed: Boolean = false
    )

    /** The streamed bytes do not match the release asset's
     *  SHA-256 digest. Carries what actually arrived so the UI can
     *  name it. */
    class ShaMismatchException(
        val expected: String,
        val actual: String,
        val bytes: Long,
        val archivePackage: String?,
        val archiveVersionName: String?,
        val archiveVersionCode: Long?
    ) : Exception("SHA-256 mismatch")

    /** A download stopped partway (network failure after
     *  retries). The partial file and its resume record are kept,
     *  so the next attempt continues from [received] bytes
     *  instead of starting over. */
    class DownloadIncompleteException(
        val received: Long,
        val total: Long
    ) : Exception("download incomplete: $received/$total")

    fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** The digest the offered artifact must match: the release
     *  asset's SHA-256 from the GitHub API, carried both as the
     *  item's assetDigest and as its update.sha256 (synthesized
     *  from the same record). */
    private fun expectedSha(item: ApkItem): String? =
        item.update?.sha256 ?: item.assetDigest

    private fun shaMatches(item: ApkItem, sha: String): Boolean {
        val expected = expectedSha(item)
        val asset = item.assetDigest
        return (expected == null || expected.equals(sha, ignoreCase = true)) &&
            (asset == null || asset.equals(sha, ignoreCase = true))
    }

    // -- resumable segmented download (v0.2.8) --------------------------
    //
    // Until v0.2.7 a download kept no resume state: the parallel
    // path truncated the .part file to full length at start, any
    // segment failure fell back to a single stream that truncated
    // it to zero, and a completed file was never checked before
    // downloading again — so a bad connection meant starting over,
    // and so did tapping download after a completed transfer (or
    // after only the Download/ publish step had failed).
    //
    // Now the file is split into fixed 2 MiB segments (Logic),
    // fetched up to 8 at a time as Range requests, and a small
    // JSON record next to the .part file tracks how many bytes of
    // each segment are stored. The record is keyed to the exact
    // artifact (project, file name, size, expected digest): if a
    // newer release changes any of those, the partial is discarded
    // instead of resumed into the wrong bytes. A segment resumes
    // from its stored offset, not from its start. Verification
    // happens on the .part file; only verified bytes are promoted
    // over the previous completed file, so a mismatched or
    // interrupted re-download can no longer destroy a good copy.
    // A server that ignores Range (200 instead of 206) is detected
    // before any byte is written and falls back to a single
    // stream; if that stream is interrupted, its contiguous prefix
    // is recorded as resume state for the next attempt.

    private const val MAX_SEGMENT_ATTEMPTS = 3

    private val downloadLocks = mutableMapOf<String, Any>()
    private val resumeMetaLock = Any()

    private fun downloadLockFor(fileName: String): Any =
        synchronized(downloadLocks) { downloadLocks.getOrPut(fileName) { Any() } }

    private fun partFile(context: Context, fileName: String): File =
        File(File(context.filesDir, "downloads").apply { mkdirs() }, "$fileName.part")

    private fun resumeMetaFile(context: Context, fileName: String): File =
        File(File(context.filesDir, "downloads").apply { mkdirs() }, "$fileName.part.meta")

    /** Load and validate the resume record for [item]. Returns
     *  the per-segment received counts, or null when there is no
     *  usable partial (none recorded, a different artifact, or a
     *  .part file whose length does not match the record). */
    private fun loadResume(
        context: Context, item: ApkItem, part: File, meta: File
    ): LongArray? {
        return try {
            if (!part.exists() || !meta.exists()) return null
            if (part.length() != item.size) return null
            val o = JSONObject(meta.readText())
            if (o.optString("project") != item.project) return null
            if (o.optString("fileName") != item.fileName) return null
            if (o.optLong("size", -1L) != item.size) return null
            if (o.optLong("segmentBytes", -1L) != Logic.SEGMENT_BYTES) return null
            val recordedSha = if (o.isNull("sha256")) null
                else o.optString("sha256").ifEmpty { null }
            val expected = expectedSha(item)
            val shaOk = when {
                recordedSha == null && expected == null -> true
                recordedSha != null && expected != null ->
                    recordedSha.equals(expected, ignoreCase = true)
                else -> false
            }
            if (!shaOk) return null
            val arr = o.optJSONArray("received") ?: return null
            val count = Logic.segmentCount(item.size)
            if (arr.length() != count) return null
            val received = LongArray(count)
            for (i in 0 until count) {
                val v = arr.optLong(i, -1L)
                if (v < 0 || v > Logic.segmentLength(item.size, i)) return null
                received[i] = v
            }
            received
        } catch (e: Exception) {
            null
        }
    }

    /** Persist the resume record atomically (write-then-rename),
     *  so a process death mid-write cannot leave a torn record. */
    private fun saveResume(meta: File, item: ApkItem, received: LongArray) {
        synchronized(resumeMetaLock) {
            try {
                val arr = JSONArray()
                for (v in received) arr.put(v)
                val o = JSONObject()
                    .put("project", item.project)
                    .put("fileName", item.fileName)
                    .put("size", item.size)
                    .put("segmentBytes", Logic.SEGMENT_BYTES)
                    .put("sha256", expectedSha(item) ?: JSONObject.NULL)
                    .put("received", arr)
                    .put("updatedAt", System.currentTimeMillis())
                val tmp = File(meta.parentFile, meta.name + ".tmp")
                tmp.writeText(o.toString())
                if (!tmp.renameTo(meta)) {
                    tmp.copyTo(meta, overwrite = true)
                    tmp.delete()
                }
            } catch (e: Exception) {
                // Losing the record costs a restart from zero on
                // the next attempt, never correctness: the final
                // SHA-256 check still gates promotion.
                Timing.logLine("resume record save failed for ${item.fileName}: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun discardPartial(part: File, meta: File) {
        try { part.delete() } catch (e: Exception) { }
        try { meta.delete() } catch (e: Exception) { }
    }

    /**
     * Download [item] into internal storage, resuming any partial
     * download of the same artifact, and publish the verified
     * bytes into the public Downloads folder via MediaStore so
     * that `adb shell pm install` can install exactly this file.
     *
     * When the completed file already matches the offered size
     * and digest, nothing is fetched at all. When the release
     * record carries a SHA-256 digest and the fetched bytes do
     * not match it, the partial file is deleted and
     * [ShaMismatchException] is thrown; the previous completed
     * file, if any, is left untouched. When the transfer stops
     * partway, [DownloadIncompleteException] is thrown and the
     * partial file is kept for the next attempt.
     */
    fun download(
        context: Context, item: ApkItem, onProgress: (Long, Long) -> Unit
    ): DownloadResult =
        // One transfer per file name at a time, whoever asks
        // (manual tap, adb auto flow, Wi-Fi auto-update): two
        // writers on one .part file would corrupt the resume
        // record's meaning. Different files may still proceed.
        synchronized(downloadLockFor(item.fileName)) {
            downloadLocked(context, item, onProgress)
        }

    private fun downloadLocked(
        context: Context, item: ApkItem, onProgress: (Long, Long) -> Unit
    ): DownloadResult {
        val target = downloadedFile(context, item.fileName)
        val part = partFile(context, item.fileName)
        val meta = resumeMetaFile(context, item.fileName)

        // Completed-file check first: no network when the bytes
        // on disk already are the offered artifact. This is the
        // fix for "download finished, then it started again from
        // zero" — a re-tap, a duplicated queue entry, or a retry
        // after only the Download/ publish failed all land here.
        if (target.exists() && (item.size <= 0 || target.length() == item.size)) {
            val actualSha = sha256Of(target)
            val recorded = downloadedSha(context, item.fileName)
            val trusted = when {
                expectedSha(item) != null -> shaMatches(item, actualSha)
                recorded != null -> recorded.equals(actualSha, ignoreCase = true)
                else -> false
            }
            if (trusted) {
                Timing.logLine(
                    "download ${item.fileName}: already complete, no network (${target.length()} B)"
                )
                onProgress(target.length(), maxOf(item.size, target.length()))
                return finishDownload(
                    context, item, target, target, actualSha,
                    target.length(), resumedBytes = 0, alreadyDownloaded = true
                )
            }
        }

        if (item.size <= 0) {
            // Unknown size: no segmentation geometry, so no
            // resume state. GitHub assets always carry a size;
            // this is only a defensive path.
            discardPartial(part, meta)
            return downloadSingleStream(context, item, part, target, meta, onProgress)
        }
        val url = item.downloadUrl
            ?: throw IllegalStateException("APK を開けませんでした")

        val segments = Logic.segmentCount(item.size)
        var received = loadResume(context, item, part, meta)
        if (received == null) {
            discardPartial(part, meta)
            received = LongArray(segments)
            RandomAccessFile(part, "rw").use { it.setLength(item.size) }
            saveResume(meta, item, received)
        }
        var initial = Logic.storedBytes(item.size, received.toList())

        // A partial that already covers the whole file (the
        // process died between the last byte and promotion)
        // needs no network either — verify and promote, or
        // discard and fetch fresh if the bytes are wrong.
        if (Logic.isComplete(item.size, received.toList())) {
            val sha = sha256Of(part)
            if (shaMatches(item, sha)) {
                Timing.logLine(
                    "download ${item.fileName}: partial already complete, no network"
                )
                onProgress(item.size, item.size)
                return finishDownload(
                    context, item, part, target, sha, item.size,
                    resumedBytes = initial, alreadyDownloaded = false
                )
            }
            Timing.logLine(
                "download ${item.fileName}: complete partial failed SHA-256, discarding"
            )
            discardPartial(part, meta)
            received = LongArray(segments)
            RandomAccessFile(part, "rw").use { it.setLength(item.size) }
            saveResume(meta, item, received)
            initial = 0
        }

        onProgress(initial, item.size)
        val started = Timing.now()
        val progress = AtomicLong(initial)
        val progressLock = Any()
        val receivedLock = Any()
        val rangeIgnored = AtomicBoolean(false)
        val lastSave = AtomicLong(0)
        fun persist(force: Boolean) {
            val now = System.currentTimeMillis()
            if (!force && now - lastSave.get() < 1_000) return
            lastSave.set(now)
            val snapshot = synchronized(receivedLock) { received.copyOf() }
            saveResume(meta, item, snapshot)
        }

        val pending = (0 until segments).filter { i ->
            Logic.missingRange(item.size, i, received[i]) != null
        }
        if (pending.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(
                minOf(Logic.MAX_PARALLEL_SEGMENTS, pending.size)
            )
            try {
                val futures = pending.map { i ->
                    pool.submit<Boolean> {
                        var ok = false
                        for (attempt in 1..MAX_SEGMENT_ATTEMPTS) {
                            val range = synchronized(receivedLock) {
                                Logic.missingRange(item.size, i, received[i])
                            }
                            if (range == null) {
                                ok = true
                                break
                            }
                            val outcome = fetchRange(
                                context, part, url, range.first, range.last, item.size
                            ) { n ->
                                synchronized(receivedLock) { received[i] += n }
                                val now = progress.addAndGet(n.toLong())
                                synchronized(progressLock) { onProgress(now, item.size) }
                                persist(force = false)
                            }
                            when (outcome) {
                                RangeOutcome.OK -> { ok = true; break }
                                RangeOutcome.RANGE_IGNORED -> {
                                    rangeIgnored.set(true)
                                    break
                                }
                                RangeOutcome.FAILED -> {
                                    if (attempt < MAX_SEGMENT_ATTEMPTS) {
                                        try {
                                            Thread.sleep(1_000L shl (attempt - 1))
                                        } catch (e: InterruptedException) {
                                            Thread.currentThread().interrupt()
                                            break
                                        }
                                    }
                                }
                            }
                        }
                        persist(force = true)
                        ok
                    }
                }
                futures.forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
        }
        persist(force = true)
        val stored = Logic.storedBytes(item.size, received.toList())
        val ms = Timing.now() - started

        if (rangeIgnored.get()) {
            // The server does not honour Range, so neither
            // segmentation nor resume can work against it. The
            // single stream is the only route; it records its
            // own prefix as resume state if it is interrupted.
            Timing.logLine(
                "download ${item.fileName}: Range ignored by server, single-stream fallback"
            )
            discardPartial(part, meta)
            return downloadSingleStream(context, item, part, target, meta, onProgress)
        }
        if (!Logic.isComplete(item.size, received.toList())) {
            Timing.logLine(
                "download ${item.fileName}: incomplete $stored/${item.size} B " +
                    "(${ms}ms, resumed from $initial B); partial kept"
            )
            throw DownloadIncompleteException(stored, item.size)
        }

        val sha = sha256Of(part)
        if (!shaMatches(item, sha)) {
            val archive = archiveInfo(context, part)
            discardPartial(part, meta)
            throw ShaMismatchException(
                expectedSha(item) ?: item.assetDigest ?: "",
                sha, item.size,
                archive?.packageName, archive?.versionName, archive?.longVersionCode
            )
        }
        Timing.logLine(
            "download ${item.fileName}: parallel segments=$segments ok " +
                "(${item.size} B, ${ms}ms, resumed from $initial B)"
        )
        return finishDownload(
            context, item, part, target, sha, item.size,
            resumedBytes = initial, alreadyDownloaded = false
        )
    }

    /** Single-stream download into [part], used when the size is
     *  unknown or the server ignores Range. An interrupted stream
     *  of a known-size file leaves its contiguous prefix recorded
     *  as resume state, so the next attempt can Range-resume it
     *  if the server allows. */
    private fun downloadSingleStream(
        context: Context, item: ApkItem, part: File, target: File, meta: File,
        onProgress: (Long, Long) -> Unit
    ): DownloadResult {
        val url = item.downloadUrl
            ?: throw IllegalStateException("APK を開けませんでした")
        val digest = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        try {
            part.outputStream().use { output ->
                val sink: (ByteArray, Int) -> Unit = { bytes, n ->
                    output.write(bytes, 0, n)
                    digest.update(bytes, 0, n)
                    copied += n
                    onProgress(copied, item.size)
                }
                if (cronetOrNull(context) == null) {
                    openItemStreamLegacy(context, item)?.use { input ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            sink(buf, n)
                        }
                    } ?: throw IllegalStateException("APK を開けませんでした")
                } else {
                    val result = cronetGet(
                        context, url, null,
                        accept = { code, _ -> code == 200 }
                    ) { bytes, n -> sink(bytes, n) }
                    if (!result.accepted) {
                        throw IllegalStateException(
                            "GitHub から取得できませんでした (HTTP ${result.status})"
                        )
                    }
                }
            }
        } catch (e: Exception) {
            if (item.size > 0 && copied in 1 until item.size) {
                // Keep the prefix as resume state: extend the
                // .part to full length (the recorded geometry
                // expects it) and record the contiguous prefix.
                try {
                    RandomAccessFile(part, "rw").use { it.setLength(item.size) }
                    saveResume(
                        meta, item,
                        Logic.prefixReceived(item.size, copied).toLongArray()
                    )
                } catch (ignored: Exception) {
                    discardPartial(part, meta)
                }
                throw DownloadIncompleteException(copied, item.size)
            }
            discardPartial(part, meta)
            throw e
        }
        if (item.size > 0 && copied != item.size) {
            if (copied in 1 until item.size) {
                try {
                    RandomAccessFile(part, "rw").use { it.setLength(item.size) }
                    saveResume(
                        meta, item,
                        Logic.prefixReceived(item.size, copied).toLongArray()
                    )
                } catch (ignored: Exception) {
                    discardPartial(part, meta)
                }
                throw DownloadIncompleteException(copied, item.size)
            }
            discardPartial(part, meta)
            throw IllegalStateException(
                "サイズが一致しません: 期待 ${item.size} / 実際 $copied"
            )
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (!shaMatches(item, sha)) {
            val archive = archiveInfo(context, part)
            discardPartial(part, meta)
            throw ShaMismatchException(
                expectedSha(item) ?: item.assetDigest ?: "",
                sha, copied,
                archive?.packageName, archive?.versionName, archive?.longVersionCode
            )
        }
        return finishDownload(
            context, item, part, target, sha, copied,
            resumedBytes = 0, alreadyDownloaded = false
        )
    }

    /** Promote verified bytes to the completed file (unless they
     *  already are it), clear resume state, and publish the
     *  Download/ copy + done marker. A publish failure does not
     *  fail the download: the verified file stays in internal
     *  storage and the next run republishes without fetching. */
    private fun finishDownload(
        context: Context, item: ApkItem, source: File, target: File,
        sha: String, bytes: Long, resumedBytes: Long, alreadyDownloaded: Boolean
    ): DownloadResult {
        if (source.absolutePath != target.absolutePath) {
            if (target.exists()) target.delete()
            if (!source.renameTo(target)) {
                source.copyTo(target, overwrite = true)
                source.delete()
            }
        }
        try { resumeMetaFile(context, item.fileName).delete() } catch (e: Exception) { }
        var publishFailed = false
        try {
            publishToDownloads(context, target, item.fileName)
            writeDoneMarker(context, item, sha, bytes)
        } catch (e: Exception) {
            publishFailed = true
            Timing.logLine(
                "download ${item.fileName}: publish to Download/ failed " +
                    "(${e.javaClass.simpleName}); verified file kept internally"
            )
        }
        return DownloadResult(
            target, sha, bytes,
            alreadyDownloaded = alreadyDownloaded,
            resumedBytes = resumedBytes,
            publishFailed = publishFailed
        )
    }

    /**
     * Download one item end to end and compose + persist the
     * status text the UI shows for the outcome. Used by
     * DownloadService (manual and adb-triggered downloads) and by
     * the Wi-Fi auto-update job. Returns the same text it
     * persisted, so callers can broadcast it. Success texts start
     * with "ダウンロード完了" — DownloadService's install-after
     * check relies on that prefix, including for the
     * already-downloaded case.
     */
    fun runDownload(
        context: Context,
        item: ApkItem,
        onProgress: (Long, Long) -> Unit
    ): String {
        val text = try {
            val result = download(context, item, onProgress)
            setDownloadedSha(context, item.fileName, result.sha256)
            val archive = archiveInfo(context, result.file)
            val archiveText = archive?.let {
                " / ${it.packageName} ${it.versionName} (code ${it.longVersionCode})"
            } ?: ""
            val base = when {
                result.alreadyDownloaded ->
                    "ダウンロード完了（既存ファイルのため再取得なし）"
                item.update?.sha256 != null -> "ダウンロード完了・SHA-256 一致"
                else -> "ダウンロード完了（照合用の sha256 が無いため未照合）"
            }
            val resumedText = if (!result.alreadyDownloaded && result.resumedBytes > 0) {
                " / ${result.resumedBytes} B から再開"
            } else {
                ""
            }
            val publishText = if (result.publishFailed) {
                "\nDownload フォルダへの公開に失敗しました" +
                    "（次回、再取得なしで公開のみ再試行します）"
            } else {
                ""
            }
            "$base$archiveText$resumedText\n" +
                "adb: $DOWNLOADS_ABS_DIR/${item.fileName}$publishText"
        } catch (e: DownloadIncompleteException) {
            "ダウンロード中断: ${e.received}/${e.total} B を保存済みです。" +
                "次回は続きから再開します: ${item.fileName}"
        } catch (e: ShaMismatchException) {
            // Name what actually arrived: the archive identity
            // makes a wrong-bytes download visible instead of a
            // bare "mismatch". The mismatched partial was already
            // deleted by download(); a previous completed file is
            // preserved and remains installable.
            val sb = StringBuilder(
                "SHA-256 不一致のため破棄しました。期待 ${e.expected.take(12)}… / 実際 ${e.actual.take(12)}…"
            )
            if (e.archivePackage != null) {
                sb.append("\nダウンロードされた実体: ${e.archivePackage} ${e.archiveVersionName} (code ${e.archiveVersionCode})")
            }
            val expSize = item.update?.size
            if (expSize != null && expSize != e.bytes) {
                sb.append("\nサイズも不一致: 期待 $expSize / 実際 ${e.bytes}")
            }
            if (downloadedFile(context, item.fileName).exists()) {
                sb.append("\n前回の完了ファイルは保持されています")
            }
            sb.toString()
        } catch (e: Exception) {
            "ダウンロード失敗: ${e.javaClass.simpleName}: ${e.message}"
        }
        setStatus(context, item.fileName, text, statusKeyFor(item))
        return text
    }

    /**
     * Install a downloaded item through this app's own
     * PackageInstaller flow, re-hashing the stored file against
     * the offered digest at install time. Shared by
     * DownloadService's auto_install path and the Wi-Fi
     * auto-update job. Persists and returns the status text; the
     * install outcome itself (success, or a pending user
     * confirmation) is reported by InstallReceiver, which
     * overwrites the status set here.
     */
    fun installVerified(context: Context, item: ApkItem): String {
        val text = try {
            if (!context.packageManager.canRequestPackageInstalls()) {
                "ダウンロード完了しましたが、「不明なアプリのインストール」が未許可のため" +
                    "インストールを開始できませんでした: ${item.fileName}"
            } else {
                val expected = expectedSha(item)
                val actual = sha256Of(downloadedFile(context, item.fileName))
                if (expected != null && !expected.equals(actual, ignoreCase = true)) {
                    "保存済みファイルの SHA-256 が現在のリリースと一致しないため" +
                        "インストールしません。期待 ${expected.take(12)}… / " +
                        "実際 ${actual.take(12)}…: ${item.fileName}"
                } else {
                    install(context, item)
                    "インストール開始 (Apps Updater 経由): ${item.fileName}"
                }
            }
        } catch (e: Exception) {
            "インストール開始に失敗: ${e.javaClass.simpleName}: ${e.message}: ${item.fileName}"
        }
        setStatus(context, item.fileName, text, statusKeyFor(item))
        return text
    }

    private fun publishToDownloads(context: Context, source: File, fileName: String) {
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        // Replace any older copy of the same file name in our subfolder.
        try {
            val old = context.contentResolver.query(
                collection,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME}=?",
                arrayOf(fileName),
                null
            )
            old?.use { c ->
                while (c.moveToNext()) {
                    context.contentResolver.delete(
                        android.content.ContentUris.withAppendedId(collection, c.getLong(0)), null, null
                    )
                }
            }
        } catch (e: Exception) {
            // Best effort: a leftover copy is replaced below only if the
            // provider allows it; failing that, the insert may duplicate.
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
            put(MediaStore.Downloads.RELATIVE_PATH, DOWNLOADS_REL_PATH)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(collection, values)
            ?: throw IllegalStateException("Download フォルダへ書き込めませんでした")
        context.contentResolver.openOutputStream(uri)?.use { out ->
            source.inputStream().use { it.copyTo(out) }
        } ?: throw IllegalStateException("Download フォルダを開けませんでした")
        val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
        context.contentResolver.update(uri, done, null, null)
    }

    /** Small JSON marker next to the APK in Downloads/apps-updater/. */
    private fun writeDoneMarker(context: Context, item: ApkItem, sha256: String, bytes: Long) {
        try {
            val archive = archiveInfo(context, downloadedFile(context, item.fileName))
            val json = JSONObject()
                .put("file", item.fileName)
                .put("project", item.project)
                .put("sha256", sha256)
                .put("size", bytes)
                .put("package", archive?.packageName ?: JSONObject.NULL)
                .put("versionName", archive?.versionName ?: JSONObject.NULL)
                .put("versionCode", archive?.longVersionCode ?: JSONObject.NULL)
                .put("downloadedAt", System.currentTimeMillis())
            val tmp = File(context.filesDir, "done.json")
            tmp.writeText(json.toString())
            val markerName = item.fileName + ".done.json"
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            try {
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME}=?",
                    arrayOf(markerName),
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        context.contentResolver.delete(
                            android.content.ContentUris.withAppendedId(collection, c.getLong(0)), null, null
                        )
                    }
                }
            } catch (e: Exception) {
                // Best effort, same as the APK replace above.
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, markerName)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, DOWNLOADS_REL_PATH)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(collection, values) ?: return
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                tmp.inputStream().use { it.copyTo(out) }
            }
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            context.contentResolver.update(uri, done, null, null)
        } catch (e: Exception) {
            // The marker is a convenience for the adb-side script's
            // logging; the APK's own SHA-256 is the real completion
            // signal, so a marker failure must not fail the download.
        }
    }

    // -- install --------------------------------------------------------------

    /**
     * Install a downloaded APK with PackageInstaller, asking for no
     * user action (Android 12+). If the platform still wants a
     * confirmation, InstallReceiver surfaces it via notification and
     * the in-app confirm button.
     */
    fun install(context: Context, item: ApkItem) {
        val apkFile = downloadedFile(context, item.fileName)
        require(apkFile.exists()) { "先にダウンロードしてください" }
        abandonStaleSessions(context)
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            } catch (e: Exception) {
                // Quirky platform: confirmation prompt is the fallback.
            }
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("app.apk", 0, apkFile.length()).use { out ->
                apkFile.inputStream().use { input -> input.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(ACTION_INSTALL_STATUS)
                .setPackage(context.packageName)
                .putExtra(EXTRA_FILE, item.fileName)
            val pending = PendingIntent.getBroadcast(
                context, sessionId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            session.commit(pending.intentSender)
        }
    }

    /** Abandon this app's stale sessions (phone-node's lesson: an
     *  unanswered confirmation session stays active and counts against
     *  the per-UID cap until every later install fails). */
    private fun abandonStaleSessions(context: Context) {
        try {
            val installer = context.packageManager.packageInstaller
            val cutoff = System.currentTimeMillis() - 10 * 60 * 1000L
            for (info in installer.mySessions) {
                val created = if (Build.VERSION.SDK_INT >= 31) info.createdMillis else 0L
                if (created in 1 until cutoff) {
                    try {
                        installer.abandonSession(info.sessionId)
                    } catch (e: Exception) {
                        // Already finalized.
                    }
                }
            }
        } catch (e: Exception) {
            // Sweep failure must not block the install itself.
        }
    }
}
