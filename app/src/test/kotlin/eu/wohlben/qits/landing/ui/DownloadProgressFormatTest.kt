package eu.wohlben.qits.landing.ui

import eu.wohlben.qits.integrations.android.update.DownloadProgress
import eu.wohlben.qits.integrations.android.update.SegmentState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DownloadProgressFormatTest {
    private val kib = 1024L
    private val mib = 1024L * 1024L

    @Test
    fun `formatMegabytes formats MiB with one decimal place`() {
        assertEquals("0.0", formatMegabytes(0L))
        assertEquals("0.0", formatMegabytes(-100L))
        assertEquals("1.0", formatMegabytes(mib))
        assertEquals("12.5", formatMegabytes(12 * mib + 512 * kib))
    }

    @Test
    fun `formatTransferSpeed formats B, KB, and MB per second and hides non-positive values`() {
        assertNull(formatTransferSpeed(0L))
        assertNull(formatTransferSpeed(-5L))
        assertEquals("512 B/s", formatTransferSpeed(512L))
        assertEquals("1 KB/s", formatTransferSpeed(kib))
        assertEquals("512 KB/s", formatTransferSpeed(512 * kib))
        assertEquals("1.0 MB/s", formatTransferSpeed(mib))
        assertEquals("4.5 MB/s", formatTransferSpeed((4.5 * mib).toLong()))
    }

    @Test
    fun `formatDownloadTransferLine combines downloaded MB, total MB, and speed`() {
        val withSpeed = DownloadProgress(
            bytesDownloaded = 25 * mib,
            totalBytes = 100 * mib,
            bytesPerSecond = (4.5 * mib).toLong(),
        )
        assertEquals("25.0 / 100.0 MB · 4.5 MB/s", formatDownloadTransferLine(withSpeed))

        val withoutSpeed = DownloadProgress(
            bytesDownloaded = 10 * mib,
            totalBytes = 50 * mib,
            bytesPerSecond = 0L,
        )
        assertEquals("10.0 / 50.0 MB", formatDownloadTransferLine(withoutSpeed))

        val unknownTotal = DownloadProgress(
            bytesDownloaded = 2 * mib,
            totalBytes = 0L,
            bytesPerSecond = 512 * kib,
        )
        assertEquals("2.0 MB · 512 KB/s", formatDownloadTransferLine(unknownTotal))

        val empty = DownloadProgress(bytesDownloaded = 0L, totalBytes = 0L, bytesPerSecond = 0L)
        assertNull(formatDownloadTransferLine(empty))
    }

    @Test
    fun `determinateProgressFraction returns clamped fraction or null when totalBytes is unknown`() {
        assertNull(determinateProgressFraction(DownloadProgress(bytesDownloaded = 100L, totalBytes = 0L)))
        assertEquals(0f, determinateProgressFraction(DownloadProgress(bytesDownloaded = 0L, totalBytes = 100L)))
        assertEquals(0.25f, determinateProgressFraction(DownloadProgress(bytesDownloaded = 25L, totalBytes = 100L)))
        assertEquals(1f, determinateProgressFraction(DownloadProgress(bytesDownloaded = 150L, totalBytes = 100L)))
    }

    @Test
    fun `DownloadProgress exposes percent, verified segment count, and retrying state`() {
        val progress = DownloadProgress(
            bytesDownloaded = 30 * mib,
            totalBytes = 100 * mib,
            bytesPerSecond = 2 * mib,
            segmentStates = listOf(
                SegmentState.VERIFIED,
                SegmentState.VERIFIED,
                SegmentState.VERIFIED,
                SegmentState.RETRYING,
                SegmentState.PENDING,
            ),
            activeSegmentIndex = 3,
            retryingSegmentIndex = 3,
            retryAttempt = 2,
            maxRetries = 5,
        )
        assertEquals(30, progress.percent)
        assertEquals(3, progress.verifiedSegments)
        assertEquals(5, progress.totalSegments)
        assertEquals(3, progress.retryingSegmentIndex)
        assertEquals(2, progress.retryAttempt)
        assertEquals(5, progress.maxRetries)
    }
}
