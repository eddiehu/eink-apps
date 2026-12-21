package com.epod.camera.testutil

/**
 * Builds a tightly packed synthetic I420 frame filled with uniform [y], [u], and [v] bytes.
 */
fun solidI420(width: Int, height: Int, y: Int, u: Int = 128, v: Int = 128): ByteArray {
    val ySize = width * height
    val cSize = (width / 2) * (height / 2)
    val data = ByteArray(ySize + cSize * 2)
    data.fill(y.toByte(), 0, ySize)
    data.fill(u.toByte(), ySize, ySize + cSize)
    data.fill(v.toByte(), ySize + cSize, data.size)
    return data
}
