package com.textureupscaler.app

import android.content.res.AssetManager

object Native {
    init { System.loadLibrary("upscaler") }

    const val CPU = 0
    const val AUTO = 1
    const val GPU = 2

    external fun init(assets: AssetManager, mode: Int, driverDir: String?, driverName: String?,
                      hooks: String, tmp: String): Boolean
    external fun error(): String
    external fun device(): String
    external fun speed(): Float
    external fun cancel(on: Boolean)
    /** Returns a handle to the finished picture, or 0. Release it with [free]. */
    external fun upscale(rgba: ByteArray, w: Int, h: Int, scale: Int, styleScales: IntArray, styleModels: Array<String>,
                         fastScales: IntArray, fastModels: Array<String>): Long
    /** format: 0 PNG, 1 TGA, 2 BMP, 3 raw RGBA */
    external fun encode(handle: Long, format: Int, alpha: Boolean, small: Boolean): ByteArray?
    external fun thumb(handle: Long, side: Int): IntArray
    external fun free(handle: Long)

    /** Called for each texture found in a game. Return false to stop. */
    interface Found {
        fun texture(name: String, w: Int, h: Int, rgba: ByteArray): Boolean
        fun progress(percent: Int, found: Int): Boolean
    }

    external fun extract(fd: Int, cb: Found): Int
    external fun gameInfo(fd: Int): ByteArray
    external fun extractError(code: Int): String

    external fun chdOpen(fd: Int): Long
    external fun chdUnit(disc: Long): Int
    external fun chdRead(disc: Long, at: Long, n: Int): ByteArray
    external fun chdClose(disc: Long)
}
