package com.featherw8.player.ui.model

/**
 * A copy of the list with the element at [from] moved to position [to] (the position it has afterwards).
 * Returns the list itself when nothing would change or an index is outside the list.
 */
internal fun <T> List<T>.moved(from: Int, to: Int): List<T> {
    if (from == to || from !in indices || to !in indices) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}

/**
 * A copy of the ids with [id] moved to the place [targetId] has. Playlist edits go by id because the list
 * on screen leaves out tracks whose file is gone: a position on screen is not a position in the stored
 * playlist. Moving over the id the user dragged past keeps every other track where it is. Unchanged when
 * either id is missing.
 */
internal fun List<String>.movedOver(id: String, targetId: String): List<String> =
    moved(indexOf(id), indexOf(targetId))

/**
 * A single-track move to hand to the player: the arguments of Media3's
 * `Player.moveMediaItems(fromIndex, toIndex, newIndex)`.
 */
internal data class QueueMove(val fromIndex: Int, val toIndex: Int, val newIndex: Int)

/**
 * The player call that moves the track at [from] to [to] (its position afterwards), as a range move
 * of [this] queue. Null when the move would change nothing or an index is outside the queue.
 *
 * A move down is sent as the block *below* the track moving up instead of the track moving down.
 * Both leave the queue in the same order, but Media3's `MediaController` (1.11.1) works out the
 * current track's new index itself, optimistically, and for a downward `moveMediaItem` that lands
 * exactly on the playing track it picks the moved track instead (its `moveMediaItemsInternal` only
 * shifts the current index when the insertion is *past* it). The app then briefly reads the dragged
 * track as the playing one, which the player takes as a track change and jumps back to Now Playing
 * mid-drag. The range form keeps the current index right in every case.
 */
internal fun List<*>.queueMove(from: Int, to: Int): QueueMove? {
    if (from == to || from !in indices || to !in indices) return null
    return if (to > from) QueueMove(fromIndex = from + 1, toIndex = to + 1, newIndex = from)
    else QueueMove(fromIndex = from, toIndex = from + 1, newIndex = to)
}
