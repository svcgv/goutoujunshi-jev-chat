package com.jev.probe.overlay

/**
 * Places the panel beside the bubble: to its right when that fits, otherwise to
 * its left. Narrow phones cannot fit both windows side by side, so the panel
 * moves below or above the bubble instead of covering the control that closes it.
 */
internal object PanelPlacement {
    fun place(bubbleX: Int, bubbleY: Int, bubbleSize: Int, panelW: Int, panelH: Int,
              screenW: Int, screenH: Int, margin: Int): Pair<Int, Int> {
        val maxX = (screenW - panelW - margin).coerceAtLeast(margin)
        val maxY = (screenH - panelH - margin).coerceAtLeast(margin)
        val right = bubbleX + bubbleSize + margin
        val left = bubbleX - panelW - margin

        if (right <= maxX || left >= margin) {
            val x = if (right <= maxX) right else left
            return x.coerceIn(margin, maxX) to bubbleY.coerceIn(margin, maxY)
        }

        val below = bubbleY + bubbleSize + margin
        val above = bubbleY - panelH - margin
        val y = when {
            below <= maxY -> below
            above >= margin -> above
            else -> bubbleY
        }
        val x = bubbleX.coerceIn(margin, maxX)
        return x to y.coerceIn(margin, maxY)
    }
}
