package com.repl.bubbledrawer.contactbar

internal object HandlePlacement {
    const val GAP_DP = 6
    fun needsBuffer(oldTask: Int, task: Int, oldWidth: Int, oldHeight: Int, width: Int, height: Int) =
        oldTask != task || oldWidth != width || oldHeight != height

    fun width(windowWidth: Float, preferred: Int): Float = minOf(preferred.toFloat(), windowWidth * 0.6f)

    fun ownsFrame(last: Long, now: Long) = last >= 0 && now - last in 0L..64L

    data class Frame(val x: Float, val y: Float, val scaleX: Float, val hit: HitBox)
    data class Layout(val bufferWidth: Int, val height: Int, val screenWidth: Int, val limit: Int,
                      val gap: Int, val rowOffset: Int, val side: Int, val touch: Int) {
        fun frame(center: Float, top: Float, windowHeight: Float, windowWidth: Float): Frame? {
            val anchor = top + windowHeight + rowOffset
            if (!center.isFinite() || !anchor.isFinite() || windowHeight <= 0f ||
                center !in 0f..screenWidth.toFloat() || anchor < 0f || anchor + height > limit) return null
            if (!windowWidth.isFinite() || windowWidth <= 0f) return null
            val width = width(windowWidth, bufferWidth).coerceAtMost(screenWidth.toFloat())
            val x = (center - width / 2f).coerceIn(0f, screenWidth - width)
            val y = minOf(anchor + gap, (limit - height).toFloat())
            val left = Math.round(x)
            return Frame(x, y, width / bufferWidth, hitBox(left, Math.round(x + width), Math.round(anchor), screenWidth, limit, side, touch))
        }
    }

    data class HitBox(val left: Int, val top: Int, val right: Int, val bottom: Int)

    fun hitBox(left: Int, right: Int, anchor: Int, screenWidth: Int, limit: Int,
               extraSide: Int, touchHeight: Int) = HitBox(
        maxOf(0, left - extraSide), anchor, minOf(screenWidth, right + extraSide),
        minOf(limit, anchor + touchHeight),
    )

    fun top(windowBottom: Int, rowBottom: Int?, limit: Int, gap: Int, height: Int): Int? {
        val anchor = maxOf(windowBottom, rowBottom ?: windowBottom)
        if (anchor < 0 || limit - anchor < height) return null
        return minOf(anchor + gap, limit - height)
    }
}
