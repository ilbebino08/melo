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
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoverJpegTest {
    @Test fun whatIsSeeThroughTurnsWhiteAndTheSourceIsKept() {
        val source = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        for (x in 0 until 32) for (y in 0 until 64) source.setPixel(x, y, Color.BLUE)
        source.density = 80 // Not the screen's: the picture must not be scaled for it.
        val bytes = source.toCoverJpeg()
        assertFalse(source.isRecycled)
        assertEquals(Color.TRANSPARENT, source.getPixel(48, 32))
        val jpeg = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(64, jpeg.width)
        val clear = jpeg.getPixel(52, 52)
        assertTrue(minOf(Color.red(clear), Color.green(clear), Color.blue(clear)) > 240)
        val blue = jpeg.getPixel(12, 52)
        assertTrue(Color.blue(blue) > 200 && Color.red(blue) < 60)
    }
}
