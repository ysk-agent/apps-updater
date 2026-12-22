package dev.moriya.appsupdater

/**
 * Pure decision logic with no Android dependencies, so it can be
 * unit-tested on the JVM (app/src/test). Store / AutoUpdate hold
 * the Android-facing halves and delegate the arithmetic here.
 */
object Logic {

    // -- version tuples -------------------------------------------------
    //
    // Update judgement compares version NAMES, not versionCodes:
    // the scan knows no versionCodes (it never downloads
    // update.json), while the tag gives the latest versionName
    // and PackageManager gives the installed one. All watched
    // projects publish monotonic X.Y.Z names.

    /** "0.1" -> [0, 1, 0]; null when the name is missing or any
     *  part is non-numeric (the caller then makes no judgement). */
    fun versionTuple(name: String?): List<Long>? {
        if (name.isNullOrBlank()) return null
        val out = mutableListOf<Long>()
        for (part in name.trim().split('.')) {
            out.add(part.toLongOrNull() ?: return null)
        }
        while (out.size < 3) out.add(0L)
        return out
    }

    /** True when [latestName] is strictly newer than
     *  [installedName]; false when equal or older; null when
     *  either name is unparseable (no judgement). */
    fun isUpdateAvailable(latestName: String?, installedName: String?): Boolean? {
        val latest = versionTuple(latestName) ?: return null
        val installed = versionTuple(installedName) ?: return null
        val n = maxOf(latest.size, installed.size)
        for (i in 0 until n) {
            val l = latest.getOrElse(i) { 0L }
            val v = installed.getOrElse(i) { 0L }
            if (l != v) return l > v
        }
        return false
    }

    // -- download segmentation (resume, v0.2.8) -------------------------
    //
    // A download is split into fixed-size segments. The geometry
    // depends only on the total size, never on how many segments
    // a previous attempt chose, so a partial download recorded by
    // an earlier run (or an earlier app version) maps onto the
    // same segments when it is resumed.

    const val SEGMENT_BYTES = 2L * 1024 * 1024
    const val MAX_PARALLEL_SEGMENTS = 8

    /** Number of segments covering [total] bytes (0 when the size
     *  is unknown, in which case no resume state is kept). */
    fun segmentCount(total: Long, segmentBytes: Long = SEGMENT_BYTES): Int {
        if (total <= 0) return 0
        return ((total + segmentBytes - 1) / segmentBytes).toInt()
    }

    /** Byte length of segment [index] of a [total]-byte file. */
    fun segmentLength(total: Long, index: Int, segmentBytes: Long = SEGMENT_BYTES): Long {
        val start = index * segmentBytes
        if (start >= total) return 0
        return minOf(segmentBytes, total - start)
    }

    /** Inclusive [start, end] still missing from segment [index]
     *  given [received] bytes already stored for it, or null when
     *  the segment is complete. Received counts outside the
     *  segment are clamped by the caller before this is used. */
    fun missingRange(
        total: Long, index: Int, received: Long,
        segmentBytes: Long = SEGMENT_BYTES
    ): LongRange? {
        val length = segmentLength(total, index, segmentBytes)
        if (received >= length) return null
        val start = index * segmentBytes + received
        val end = index * segmentBytes + length - 1
        return start..end
    }

    /** True when [received] (one entry per segment) covers the
     *  whole file. Entries beyond the segment count are ignored;
     *  a short list is incomplete. */
    fun isComplete(total: Long, received: List<Long>, segmentBytes: Long = SEGMENT_BYTES): Boolean {
        val count = segmentCount(total, segmentBytes)
        if (count == 0 || received.size < count) return false
        for (i in 0 until count) {
            if (received[i] < segmentLength(total, i, segmentBytes)) return false
        }
        return true
    }

    /** Total bytes already stored, clamped per segment so a
     *  corrupt record can never report more than the file. */
    fun storedBytes(total: Long, received: List<Long>, segmentBytes: Long = SEGMENT_BYTES): Long {
        val count = segmentCount(total, segmentBytes)
        var sum = 0L
        for (i in 0 until minOf(count, received.size)) {
            sum += received[i].coerceIn(0, segmentLength(total, i, segmentBytes))
        }
        return sum
    }

    /** Per-segment received counts for a contiguous prefix of
     *  [prefix] bytes (what a single-stream download that was
     *  interrupted leaves behind). */
    fun prefixReceived(total: Long, prefix: Long, segmentBytes: Long = SEGMENT_BYTES): List<Long> {
        val count = segmentCount(total, segmentBytes)
        return (0 until count).map { i ->
            (prefix - i * segmentBytes).coerceIn(0, segmentLength(total, i, segmentBytes))
        }
    }

    // -- Wi-Fi auto-update selection (v0.2.8) ---------------------------

    /** One scanned row reduced to what auto-update selection
     *  needs, so the rule is testable without Android types. */
    data class AutoCandidate(
        val project: String,
        val fileName: String,
        val packageName: String?,
        val installedVersionName: String?,
        val latestVersionName: String?,
        val hasDownloadUrl: Boolean,
        val hasDigest: Boolean
    )

    /**
     * Rows the Wi-Fi auto-update may download and install:
     * installed on this device, with a strictly newer version on
     * offer, a download URL, and a digest to verify against
     * (auto-install never runs on unverified bytes). When two
     * projects publish the same file name, the on-device storage
     * (keyed by file name) cannot tell them apart, so every row
     * sharing that name is left to manual handling.
     */
    fun selectAutoUpdates(candidates: List<AutoCandidate>): List<AutoCandidate> {
        val eligible = candidates.filter { c ->
            c.packageName != null &&
                c.installedVersionName != null &&
                c.hasDownloadUrl &&
                c.hasDigest &&
                isUpdateAvailable(c.latestVersionName, c.installedVersionName) == true
        }
        val byFile = eligible.groupBy { it.fileName }
        return eligible.filter { byFile[it.fileName]?.size == 1 }
    }

    /**
     * Whether the current default route counts as unmetered
     * Wi-Fi for auto-update. [activeTransports] are the transport
     * names of the active network ("wifi", "cellular", "vpn",
     * "ethernet", ...); [underlyingTransports] are those of a
     * VPN's underlying networks when the platform reports them.
     * A VPN over Wi-Fi counts; a VPN over mobile data does not.
     * When the platform cannot report a VPN's underlying network
     * (pre-API-31), [anyWifiNetwork] is the fallback signal.
     * Metered Wi-Fi (a phone hotspot declaring itself metered)
     * never counts.
     */
    fun isUnmeteredWifiRoute(
        activeTransports: Set<String>,
        underlyingTransports: Set<String>,
        anyWifiNetwork: Boolean,
        metered: Boolean
    ): Boolean {
        if (metered) return false
        if ("wifi" in activeTransports) return true
        if ("vpn" in activeTransports) {
            if (underlyingTransports.isNotEmpty()) return "wifi" in underlyingTransports
            return anyWifiNetwork
        }
        return false
    }
}
