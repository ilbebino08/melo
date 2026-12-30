/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.utils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import java.io.ByteArrayOutputStream

/**
 * The picture as a JPEG. JPEG has no transparency and would turn what is see-through black, so that
 * goes onto white first. The receiver is left as it was: whoever made it recycles it.
 */
internal fun Bitmap.toCoverJpeg(): ByteArray {
    val opaque = if (hasAlpha()) onWhite() else this
    return try {
        ByteArrayOutputStream().also { opaque.compress(Bitmap.CompressFormat.JPEG, COVER_JPEG_QUALITY, it) }.toByteArray()
    } finally { if (opaque !== this) opaque.recycle() }
}

private fun Bitmap.onWhite(): Bitmap {
    val source = this
    return Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888).also { flat ->
        Canvas(flat).apply {
            drawColor(Color.WHITE)
            // Into a rectangle, so the bitmaps' densities do not scale it.
            drawBitmap(source, null, Rect(0, 0, flat.width, flat.height), null)
        }
    }
}

private const val COVER_JPEG_QUALITY = 90
