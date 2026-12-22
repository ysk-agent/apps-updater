package dev.moriya.appsupdater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {

    // -- version tuples -------------------------------------------------

    @Test
    fun versionTupleParsesAndPads() {
        assertEquals(listOf(0L, 2L, 8L), Logic.versionTuple("0.2.8"))
        assertEquals(listOf(1L, 0L, 0L), Logic.versionTuple("1"))
        assertNull(Logic.versionTuple(null))
        assertNull(Logic.versionTuple("1.0-beta"))
    }

    @Test
    fun updateJudgement() {
        assertEquals(true, Logic.isUpdateAvailable("0.2.8", "0.2.7"))
        assertEquals(false, Logic.isUpdateAvailable("0.2.7", "0.2.7"))
        assertEquals(false, Logic.isUpdateAvailable("0.2.6", "0.2.7"))
        assertNull(Logic.isUpdateAvailable("x", "0.2.7"))
        assertNull(Logic.isUpdateAvailable("0.2.8", null))
    }

    // -- segmentation / resume geometry ---------------------------------

    private val seg = Logic.SEGMENT_BYTES

    @Test
    fun segmentGeometryIsStable() {
        assertEquals(0, Logic.segmentCount(0))
        assertEquals(1, Logic.segmentCount(1))
        assertEquals(4, Logic.segmentCount(8 * 1024 * 1024))
        assertEquals(5, Logic.segmentCount(8 * 1024 * 1024 + 1))
        assertEquals(seg, Logic.segmentLength(8 * 1024 * 1024, 0))
        assertEquals(1L, Logic.segmentLength(8 * 1024 * 1024 + 1, 4))
        assertEquals(0L, Logic.segmentLength(8 * 1024 * 1024, 4))
    }

    @Test
    fun missingRangeResumesInsideSegment() {
        val total = 8 * 1024 * 1024L
        // Nothing stored: the whole first segment is missing.
        assertEquals(0L..(seg - 1), Logic.missingRange(total, 0, 0))
        // Half a segment stored: resume from the stored offset,
        // not from the segment start.
        assertEquals(
            (seg / 2)..(seg - 1),
            Logic.missingRange(total, 0, seg / 2)
        )
        // Complete segment: nothing missing.
        assertNull(Logic.missingRange(total, 0, seg))
        // Last segment of a non-multiple size.
        assertEquals(
            (4 * seg)..(4 * seg),
            Logic.missingRange(4 * seg + 1, 4, 0)
        )
    }

    @Test
    fun completenessAndStoredBytesClamp() {
        val total = 4 * seg
        assertTrue(Logic.isComplete(total, listOf(seg, seg, seg, seg)))
        assertFalse(Logic.isComplete(total, listOf(seg, seg, seg, seg - 1)))
        assertFalse(Logic.isComplete(total, listOf(seg, seg)))
        // Corrupt over-counts never report more than the file.
        assertEquals(total, Logic.storedBytes(total, listOf(seg * 9, seg, seg, seg)))
        assertEquals(seg + seg / 2, Logic.storedBytes(total, listOf(seg, seg / 2, 0, 0)))
    }

    @Test
    fun prefixReceivedMapsContiguousPrefix() {
        val total = 4 * seg
        assertEquals(
            listOf(seg, seg / 2, 0L, 0L),
            Logic.prefixReceived(total, seg + seg / 2)
        )
        assertEquals(listOf(0L, 0L, 0L, 0L), Logic.prefixReceived(total, 0))
        assertEquals(
            listOf(seg, seg, seg, seg),
            Logic.prefixReceived(total, total)
        )
    }

    // -- auto-update selection ------------------------------------------

    private fun candidate(
        project: String = "ysk-agent/yt-player",
        fileName: String = "yt-player.apk",
        pkg: String? = "dev.moriya.ytplayer",
        installed: String? = "0.2.16",
        latest: String? = "0.2.17",
        url: Boolean = true,
        digest: Boolean = true
    ) = Logic.AutoCandidate(project, fileName, pkg, installed, latest, url, digest)

    @Test
    fun selectAutoUpdatesPicksInstalledWithNewerVersion() {
        val picked = Logic.selectAutoUpdates(listOf(candidate()))
        assertEquals(1, picked.size)
    }

    @Test
    fun selectAutoUpdatesSkipsUninstalledCurrentAndUnverified() {
        assertTrue(Logic.selectAutoUpdates(listOf(candidate(installed = null))).isEmpty())
        assertTrue(Logic.selectAutoUpdates(listOf(candidate(pkg = null))).isEmpty())
        assertTrue(
            Logic.selectAutoUpdates(listOf(candidate(latest = "0.2.16"))).isEmpty()
        )
        assertTrue(Logic.selectAutoUpdates(listOf(candidate(digest = false))).isEmpty())
        assertTrue(Logic.selectAutoUpdates(listOf(candidate(url = false))).isEmpty())
    }

    @Test
    fun selectAutoUpdatesSkipsSameFileNameFromTwoProjects() {
        val a = candidate(project = "ysk-agent/yt-player")
        val b = candidate(project = "ysk-agent/yt-offline-player")
        assertTrue(Logic.selectAutoUpdates(listOf(a, b)).isEmpty())
    }

    // -- Wi-Fi route decision -------------------------------------------

    @Test
    fun wifiRouteDecision() {
        // Direct unmetered Wi-Fi.
        assertTrue(
            Logic.isUnmeteredWifiRoute(setOf("wifi"), emptySet(), true, metered = false)
        )
        // Metered Wi-Fi (hotspot) never counts.
        assertFalse(
            Logic.isUnmeteredWifiRoute(setOf("wifi"), emptySet(), true, metered = true)
        )
        // Mobile data never counts, even with a Wi-Fi network present.
        assertFalse(
            Logic.isUnmeteredWifiRoute(setOf("cellular"), emptySet(), true, metered = false)
        )
        // VPN over Wi-Fi counts; VPN over mobile does not.
        assertTrue(
            Logic.isUnmeteredWifiRoute(setOf("vpn"), setOf("wifi"), true, metered = false)
        )
        assertFalse(
            Logic.isUnmeteredWifiRoute(setOf("vpn"), setOf("cellular"), true, metered = false)
        )
        // Pre-API-31 VPN fallback: a present Wi-Fi network counts.
        assertTrue(
            Logic.isUnmeteredWifiRoute(setOf("vpn"), emptySet(), true, metered = false)
        )
        assertFalse(
            Logic.isUnmeteredWifiRoute(setOf("vpn"), emptySet(), false, metered = false)
        )
        // Ethernet is not Wi-Fi for this feature.
        assertFalse(
            Logic.isUnmeteredWifiRoute(setOf("ethernet"), emptySet(), false, metered = false)
        )
    }
}
