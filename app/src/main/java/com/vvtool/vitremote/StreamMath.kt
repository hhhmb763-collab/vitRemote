package com.vvtool.vitremote

/**
 * Shared stream-size math for the custom resolution / frame-rate / bitrate
 * settings, used by the web protocol (streamSet ack), the app settings UI
 * and the encoder so every layer reports the same actual size.
 *
 * Protocol clamps (streamSet): width/height 160..2560, fps 10..120,
 * kbps 200..30000. With no custom value set (all zero) none of this runs
 * and the stream follows the web page's quality preset as in v1.0.2.
 */
object StreamMath {

    const val MIN_SIDE = 160
    const val MAX_SIDE = 2560
    const val MIN_FPS = 10
    const val MAX_FPS = 120
    const val MIN_KBPS = 200
    const val MAX_KBPS = 30000

    data class Size(val w: Int, val h: Int)

    /** Hardware encoders want multiples of 16 (existing behaviour). */
    fun align16(v: Int): Int = (v / 16 * 16).coerceAtLeast(MIN_SIDE)

    /** Nearest multiple of 16, never above [cap] (box/panel dimension). */
    private fun alignNearest(v: Double, cap: Int): Int {
        var r = ((v + 8) / 16).toInt() * 16
        if (r > cap) r = align16(cap)
        return r.coerceAtLeast(MIN_SIDE)
    }

    /**
     * Encoder size for a requested box against the phone's real size.
     *
     * aspectLock on: fit the phone's aspect ratio inside the box, never
     * upscaling past the panel. A box whose orientation differs from the
     * panel's is swapped first, so a portrait preset (e.g. 720x1600) still
     * means "short edge 720" after rotating to landscape. Giving only one
     * side derives the other from the ratio. This reproduces the old
     * width-only sizing exactly (480 wide on a 1220x2712 panel -> 480x1056).
     *
     * aspectLock off: width and height are independent encoder dimensions
     * (a missing side is still derived from the ratio); the virtual display
     * is created at exactly that size.
     */
    fun fit(boxW: Int, boxH: Int, srcW: Int, srcH: Int, aspectLock: Boolean): Size {
        if (srcW <= 0 || srcH <= 0) return Size(align16(boxW), align16(boxH))
        if (!aspectLock) {
            val w = when {
                boxW > 0 -> boxW
                boxH > 0 -> (boxH.toLong() * srcW / srcH).toInt()
                else -> srcW
            }
            val h = when {
                boxH > 0 -> boxH
                boxW > 0 -> (boxW.toLong() * srcH / srcW).toInt()
                else -> srcH
            }
            return Size(align16(w), align16(h))
        }
        // Width-only is the preset path: boxW is the SHORT edge, so a
        // 480 preset means 480x1040 portrait and 1040x480 landscape.
        // (Before v1.1.3 landscape got 480x208: the game was squeezed
        // into a tiny strip and taps landed on the wrong cards.)
        // Portrait sizing is unchanged from v1.0.2.
        if (boxW > 0 && boxH == 0) {
            if (srcW <= srcH) {
                val w = align16(minOf(boxW, srcW))
                return Size(w, align16((srcH.toLong() * w / srcW).toInt()))
            }
            val h = align16(minOf(boxW, srcH))
            return Size(alignNearest(srcW.toDouble() * h / srcH, srcW), h)
        }
        if (boxH > 0 && boxW == 0) {
            val h = align16(minOf(boxH, srcH))
            return Size(alignNearest(srcW.toDouble() * h / srcH, srcW), h)
        }
        if (boxW == 0 && boxH == 0) return Size(align16(srcW), align16(srcH))
        var bw = boxW
        var bh = boxH
        if ((bw > bh) != (srcW > srcH)) {
            val t = bw; bw = bh; bh = t
        }
        val scale = minOf(1.0, bw.toDouble() / srcW, bh.toDouble() / srcH)
        return Size(
            alignNearest(srcW * scale, minOf(bw, srcW)),
            alignNearest(srcH * scale, minOf(bh, srcH))
        )
    }

    /**
     * Automatic bitrate estimate for a custom size/frame rate, in kbps.
     * ~0.05 bits per pixel: 480x1056@60 -> ~1500 kbps, matching the web
     * page's automatic preset; rounded to the nearest 100.
     */
    fun autoKbps(w: Int, h: Int, fps: Int): Int {
        if (w <= 0 || h <= 0 || fps <= 0) return 1500
        val est = w.toLong() * h * fps * 5 / 100 / 1000 // 0.05 bit/px -> kbps
        return (((est + 50) / 100) * 100).toInt().coerceIn(MIN_KBPS, MAX_KBPS)
    }
}
