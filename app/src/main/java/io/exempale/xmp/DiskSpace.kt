package io.exempale.xmp

import android.os.StatFs
import java.io.File

/**
 * Hard free-space floor for imports and chunked writes. Count only blocks
 * available now, without assuming that Android will evict another cache.
 * A removed or inaccessible volume must stop the write.
 */
internal fun File.availableBytesNow(): Long = try {
    StatFs(absolutePath).availableBytes
} catch (_: IllegalArgumentException) {
    0L
}
