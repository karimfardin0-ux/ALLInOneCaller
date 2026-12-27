package app.peacemode

import kotlin.math.abs

internal fun horizontalSectionDirection(dx: Float, dy: Float, minimum: Float): Int =
    when {
        abs(dx) < minimum || abs(dx) < abs(dy) * 1.4f -> 0
        dx < 0 -> 1
        else -> -1
    }

internal fun shouldSettleToNext(offset: Float, width: Int, velocity: Float, minimumDrag: Float, flingSpeed: Float): Boolean =
    width > 0 && (abs(offset) >= width * .33f ||
        (abs(offset) >= minimumDrag && abs(velocity) >= flingSpeed && offset * velocity > 0f))

internal val mainSectionOrder = listOf(Page.HOME, Page.CIRCLE, Page.INBOX, Page.CALLS, Page.CLOCK)
