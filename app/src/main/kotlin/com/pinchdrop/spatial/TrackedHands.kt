package com.pinchdrop.spatial

/** Both sides of the same tracking packet, with independently optional observations. */
internal data class TrackedHands(val left: TrackedHand? = null, val right: TrackedHand? = null) {
    val isEmpty: Boolean get() = left == null && right == null

    fun map(transform: (TrackedHand) -> TrackedHand): TrackedHands =
        if (isEmpty) this else TrackedHands(left?.let(transform), right?.let(transform))

    companion object {
        val EMPTY = TrackedHands()
    }
}
