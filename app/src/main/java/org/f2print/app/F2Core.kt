package org.f2print.app

import kotlin.math.pow
import kotlin.math.roundToInt

/** Image processing and printer protocol. No Android code, so it can be tested on any JVM. */
object F2Core {
    const val WIDTH = 576
    const val MAX_HEIGHT = 2000

    private val WAKE = ByteArray(12)
    private val START = byteArrayOf(0x10, 0xFF.toByte(), 0xF1.toByte(), 0x01)
    private val FEED = byteArrayOf(0x1B, 0x4A, 0x78)
    val STOP = byteArrayOf(0x10, 0xFF.toByte(), 0xF1.toByte(), 0x45)

    /** Reads the 256 numbers of sbox.json. */
    fun parseTable(text: String): ByteArray {
        val values = text.trim().removePrefix("[").removeSuffix("]").split(",")
            .map { it.trim().toIntOrNull() ?: -1 }
        require(values.size == 256 && values.all { it in 0..255 }) { "Not a 256-byte table" }
        return ByteArray(256) { values[it].toByte() }
    }

    /**
     * Gray pixels (0 = black, 255 = white) to black dots (true = print),
     * with auto contrast, gamma, sharpening and Floyd-Steinberg dithering.
     */
    fun dither(gray: IntArray, width: Int, height: Int, gamma: Float): BooleanArray {
        require(gray.size == width * height)
        val histogram = IntArray(256)
        gray.forEach { histogram[it]++ }
        val cut = gray.size / 100
        var low = 0
        var seen = histogram[0]
        while (low < 255 && seen <= cut) seen += histogram[++low]
        var high = 255
        seen = histogram[255]
        while (high > 0 && seen <= cut) seen += histogram[--high]

        val curve = IntArray(256) { v ->
            val stretched =
                if (high > low) ((v - low).toFloat() / (high - low)).coerceIn(0f, 1f)
                else v / 255f
            (255 * stretched.pow(1 / gamma)).roundToInt()
        }
        val toned = IntArray(gray.size) { curve[gray[it]] }

        val pixels = FloatArray(gray.size)
        for (y in 0 until height) for (x in 0 until width) {
            var sum = 0
            for (dy in -1..1) for (dx in -1..1) {
                val nx = (x + dx).coerceIn(0, width - 1)
                val ny = (y + dy).coerceIn(0, height - 1)
                sum += toned[ny * width + nx]
            }
            val v = toned[y * width + x]
            pixels[y * width + x] = (v + 1.2f * (v - sum / 9f)).coerceIn(0f, 255f)
        }

        val black = BooleanArray(gray.size)
        for (y in 0 until height) for (x in 0 until width) {
            val i = y * width + x
            black[i] = pixels[i] < 128f
            val error = pixels[i] - if (black[i]) 0f else 255f
            if (x + 1 < width) pixels[i + 1] += error * 7 / 16
            if (y + 1 < height) {
                if (x > 0) pixels[i + width - 1] += error * 3 / 16
                pixels[i + width] += error * 5 / 16
                if (x + 1 < width) pixels[i + width + 1] += error / 16
            }
        }
        return black
    }

    /** Everything to send before STOP: wake-up, start, GS v 0 image, feed. */
    fun job(black: BooleanArray, width: Int, height: Int, table: ByteArray): ByteArray {
        require(width % 8 == 0 && black.size == width * height && height in 1..0xFFFF)
        val rowBytes = width / 8
        val raster = ByteArray(rowBytes * height)
        for (i in black.indices) if (black[i]) {
            val x = i % width
            val index = (i / width) * rowBytes + x / 8
            raster[index] = (raster[index].toInt() or (0x80 shr (x % 8))).toByte()
        }
        for (i in raster.indices) raster[i] = table[raster[i].toInt() and 0xFF]
        val header = byteArrayOf(
            0x1D, 0x76, 0x30, 0x00,
            (rowBytes and 0xFF).toByte(), (rowBytes shr 8).toByte(),
            (height and 0xFF).toByte(), (height shr 8).toByte(),
        )
        return WAKE + START + header + raster + FEED
    }
}
