package eu.wohlben.qits.landing.ui

import eu.wohlben.qits.integrations.android.update.DownloadProgress
import java.util.Locale

private const val KIB = 1024L
private const val MIB = 1024L * 1024L

/** Formats a byte count in MiB with one decimal place (e.g. `"12.5"`). */
internal fun formatMegabytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return String.format(Locale.US, "%.1f", safe.toDouble() / MIB.toDouble())
}

/**
 * Formats a live transfer speed as `"X.X MB/s"`, `"X KB/s"`, or `"X B/s"`, or returns `null` when
 * no positive throughput sample is available yet.
 */
internal fun formatTransferSpeed(bytesPerSecond: Long): String? {
    if (bytesPerSecond <= 0L) return null
    return when {
        bytesPerSecond >= MIB -> String.format(Locale.US, "%.1f MB/s", bytesPerSecond.toDouble() / MIB.toDouble())
        bytesPerSecond >= KIB -> String.format(Locale.US, "%d KB/s", (bytesPerSecond + KIB / 2L) / KIB)
        else -> "$bytesPerSecond B/s"
    }
}

/**
 * Formats the downloaded/total size and optional live transfer speed into a single compact line,
 * e.g. `"12.5 / 95.6 MB · 4.2 MB/s"` or `"12.5 / 95.6 MB"`. Returns `null` when neither total size,
 * downloaded bytes, nor speed is positive.
 */
internal fun formatDownloadTransferLine(progress: DownloadProgress): String? {
    val sizePart = when {
        progress.totalBytes > 0L ->
            "${formatMegabytes(progress.bytesDownloaded)} / ${formatMegabytes(progress.totalBytes)} MB"
        progress.bytesDownloaded > 0L ->
            "${formatMegabytes(progress.bytesDownloaded)} MB"
        else -> null
    }
    val speedPart = formatTransferSpeed(progress.bytesPerSecond)
    return when {
        sizePart != null && speedPart != null -> "$sizePart · $speedPart"
        sizePart != null -> sizePart
        speedPart != null -> speedPart
        else -> null
    }
}

/** Returns the determinate progress fraction in `0f..1f`, or `null` when total size is unknown. */
internal fun determinateProgressFraction(progress: DownloadProgress): Float? {
    if (progress.totalBytes <= 0L) return null
    return (progress.bytesDownloaded.coerceIn(0L, progress.totalBytes).toFloat() / progress.totalBytes.toFloat())
        .coerceIn(0f, 1f)
}
