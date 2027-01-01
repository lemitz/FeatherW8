package com.featherw8.player.ui.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ListEditsTest {
    private val list = listOf("a", "b", "c", "d")

    @Test
    fun movesAnElementUpAndDown() {
        assertEquals(listOf("a", "c", "b", "d"), list.moved(2, 1)) // up
        assertEquals(listOf("a", "c", "b", "d"), list.moved(1, 2)) // down
    }

    @Test
    fun movesToTheEnds() {
        assertEquals(listOf("d", "a", "b", "c"), list.moved(3, 0))
        assertEquals(listOf("b", "c", "d", "a"), list.moved(0, 3))
    }

    @Test
    fun movesSeveralPlacesAtOnce() {
        // A fast drag can cross more than one row between two frames.
        assertEquals(listOf("c", "a", "b", "d"), list.moved(2, 0))
        assertEquals(listOf("a", "d", "b", "c"), list.moved(3, 1))
    }

    @Test
    fun leavesTheListAloneForNoOpsAndBadIndices() {
        assertSame(list, list.moved(1, 1))
        assertSame(list, list.moved(-1, 2))
        assertSame(list, list.moved(0, 4))
        assertSame(list, list.moved(4, 0))
    }

    @Test
    fun doesNotModifyTheOriginal() {
        list.moved(0, 3)
        assertEquals(listOf("a", "b", "c", "d"), list)
    }

    @Test
    fun movesAnIdOverAnother() {
        assertEquals(listOf("a", "c", "b", "d"), list.movedOver("c", "b"))
        assertEquals(listOf("a", "c", "b", "d"), list.movedOver("b", "c"))
        assertEquals(listOf("d", "a", "b", "c"), list.movedOver("d", "a"))
    }

    @Test
    fun movesIdsThatAreNotNeighboursInTheStoredList() {
        // "b" and "c" look adjacent on screen when "x" (a deleted file) sits between them in storage.
        val stored = listOf("a", "b", "x", "c", "d")
        assertEquals(listOf("a", "c", "b", "x", "d"), stored.movedOver("c", "b"))
        assertEquals(listOf("a", "x", "c", "b", "d"), stored.movedOver("b", "c"))
    }

    @Test
    fun ignoresMissingIdsAndSelfMoves() {
        assertSame(list, list.movedOver("a", "zzz"))
        assertSame(list, list.movedOver("zzz", "a"))
        assertSame(list, list.movedOver("a", "a"))
    }

    // A range move of the same list, the way Media3's Player.moveMediaItems does it (Util.moveItems):
    // take the range out, put it back in at the new index (clamped to what is left of the list).
    private fun List<String>.applyRangeMove(move: QueueMove): List<String> {
        val result = toMutableList()
        val moved = result.subList(move.fromIndex, move.toIndex).toList()
        result.subList(move.fromIndex, move.toIndex).clear()
        result.addAll(move.newIndex.coerceAtMost(result.size), moved)
        return result
    }

    @Test
    fun queueMoveSendsAnUpwardDragAsASingleMove() {
        assertEquals(QueueMove(fromIndex = 2, toIndex = 3, newIndex = 0), list.queueMove(2, 0))
        assertEquals(QueueMove(fromIndex = 3, toIndex = 4, newIndex = 1), list.queueMove(3, 1))
        assertEquals(list.moved(2, 0), list.applyRangeMove(list.queueMove(2, 0)!!))
    }

    @Test
    fun queueMoveSendsADownwardDragAsTheBlockBelowMovingUp() {
        // The dragged track "b" goes under "d": the range c..d moves up over it instead. Same order.
        val move = list.queueMove(1, 3)!!
        assertEquals(QueueMove(fromIndex = 2, toIndex = 4, newIndex = 1), move)
        assertEquals(list.moved(1, 3), list.applyRangeMove(move))
    }

    @Test
    fun queueMovesReproduceEveryReorder() {
        // Every from/to pair, on queues of a few sizes: the range move must always give exactly the
        // order moved(from, to) gives.
        for (size in 1..6) {
            val queue = List(size) { "t$it" }
            for (from in queue.indices) for (to in queue.indices) {
                val move = queue.queueMove(from, to)
                if (from == to) {
                    assertNull(move)
                } else {
                    val rangeMoved = queue.applyRangeMove(move!!)
                    assertEquals(queue.moved(from, to), rangeMoved)
                }
            }
        }
    }

    @Test
    fun queueMoveIgnoresBadIndices() {
        assertNull(list.queueMove(-1, 2))
        assertNull(list.queueMove(0, 4))
        assertNull(list.queueMove(4, 0))
        assertNull(list.queueMove(1, 1))
    }

    @Test
    fun queueMoveKeepsTheCurrentTrackIndexRightOnTheControllerSide() {
        // Media3's MediaControllerImplBase.moveMediaItemsInternal shifts the current media item's
        // index itself before the session replies. For a downward single moveMediaItem (from, to)
        // that lands on the playing track it picks the wrong index; the range form queueMove gives
        // must always agree with where the current track really ends up.
        fun controllerIndex(current: Int, move: QueueMove, size: Int): Int {
            val toIndex = minOf(move.toIndex, size)
            val newIndex = minOf(move.newIndex, size - (toIndex - move.fromIndex))
            return when {
                current in move.fromIndex until toIndex -> (current - move.fromIndex) + newIndex
                toIndex <= current && newIndex > current -> current - (toIndex - move.fromIndex)
                toIndex > current && newIndex <= current -> current + (toIndex - move.fromIndex)
                else -> current
            }
        }
        for (size in 1..8) {
            val queue = List(size) { "t$it" }
            for (current in queue.indices) for (from in queue.indices) for (to in queue.indices) {
                val move = queue.queueMove(from, to) ?: continue
                val playedId = queue[current]
                val after = queue.applyRangeMove(move)
                assertEquals(after.indexOf(playedId), controllerIndex(current, move, size))
            }
        }
    }
}
