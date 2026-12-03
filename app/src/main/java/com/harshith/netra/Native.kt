package com.harshith.netra

import java.nio.ByteBuffer

/** JNI bridge to the C++ image engine (engine.cpp). */
object Native {
    init {
        System.loadLibrary("netra")
    }

    external fun create(w: Int, h: Int): Long
    external fun addFrame(
        handle: Long, y: ByteBuffer, yRowStride: Int, u: ByteBuffer, v: ByteBuffer,
        uvRowStride: Int, uvPixelStride: Int
    ): Boolean

    /** params: gain, autoBright, shadows, contrast, saturation, sharpen, lumaNR, chromaPasses */
    external fun process(handle: Long, params: FloatArray): Boolean
    external fun preview(handle: Long, scale: Int, out: IntArray)
    external fun bokeh(handle: Long, mask: FloatArray, mw: Int, mh: Int, radiusFrac: Float, boost: Float): Boolean
    external fun toNV21(handle: Long, out: ByteArray)
    external fun frameCount(handle: Long): Int
    external fun info(handle: Long): String
    external fun release(handle: Long)
}
