/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.glide

import org.fcitx.fcitx5.android.input.glide.GlidePoints
import org.fcitx.fcitx5.android.input.glide.GlideTracker
import org.fcitx.fcitx5.android.input.glide.GlideTracker.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class GlideTrackerTest {
    private val tracker = GlideTracker()

    /** key [index] of a row, 100 wide and 150 high */
    private fun down(id: Int, index: Int, time: Long) {
        val key = GlideTracker.Key(index * 100f, 0f, index * 100f + 100f, 150f)
        tracker.down(id, key, 100f, index * 100f + 50f, 75f, time)
    }

    /** moves in steps of 10ms, not including ([x0], [y0]) */
    private fun move(id: Int, x0: Float, y0: Float, x1: Float, y1: Float, start: Long, end: Long): Boolean {
        var started = false
        val steps = ((end - start) / 10).toInt()
        for (i in 1..steps) {
            val f = i.toFloat() / steps
            if (tracker.move(id, x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, start + i * 10)) {
                assertFalse("started twice", started)
                started = true
            }
        }
        return started
    }

    @Test
    fun tap() {
        down(0, 2, 0)
        assertNull(tracker.up(0, 250f, 75f, 60))
        assertNull(tracker.state(0))
    }

    @Test
    fun slowTapWithJitter() {
        down(0, 2, 0)
        assertFalse(move(0, 250f, 75f, 262f, 85f, 0, 400))
        assertFalse(tracker.hasMoved(0))
        assertFalse(move(0, 262f, 85f, 244f, 70f, 400, 800))
        assertNull(tracker.up(0, 244f, 70f, 810))
    }

    @Test
    fun tapThatSlipsOverTheEdge() {
        down(0, 2, 0)
        // far away from the center of the key, but just outside
        assertFalse(move(0, 250f, 75f, 304f, 80f, 0, 100))
        assertNull(tracker.up(0, 304f, 80f, 100))
    }

    @Test
    fun touchDownNearTheEdge() {
        val key = GlideTracker.Key(200f, 0f, 300f, 150f)
        tracker.down(0, key, 100f, 297f, 75f, 0)
        // it's outside, but has moved only a little
        assertFalse(tracker.move(0, 325f, 75f, 50))
        assertNull(tracker.up(0, 325f, 75f, 60))
    }

    @Test
    fun glideToNeighbour() {
        down(0, 2, 0)
        assertTrue(move(0, 250f, 75f, 350f, 75f, 0, 150))
        assertEquals(State.Glide, tracker.state(0))
        val path = tracker.up(0, 350f, 75f, 160)
        assertNotNull(path)
        // nothing before the decision is lost
        assertEquals(250f, path!!.x[0])
        assertEquals(0, path.t[0])
        assertEquals(350f, path.x[path.size - 1])
        assertEquals(160, path.t[path.size - 1])
        assertEquals(17, path.size)
    }

    @Test
    fun shortGlideDecidedOnLift() {
        down(0, 2, 0)
        assertFalse(tracker.move(0, 290f, 75f, 60))
        // no other events in between
        assertNotNull(tracker.up(0, 335f, 75f, 110))
    }

    @Test
    fun tapThatSlipsToTheNextKeyWhenLifted() {
        down(0, 2, 0)
        assertFalse(move(0, 250f, 75f, 252f, 75f, 0, 40))
        assertFalse(move(0, 252f, 75f, 330f, 90f, 40, 70))
        assertNull(tracker.up(0, 335f, 90f, 75))
    }

    @Test
    fun quickGlideStartsLater() {
        down(0, 2, 0)
        // already on the next key, but it's too early to tell
        assertFalse(move(0, 250f, 75f, 340f, 75f, 0, 60))
        assertTrue(move(0, 340f, 75f, 345f, 75f, 60, 140))
        assertEquals(15, tracker.up(0, 345f, 75f, 150)!!.size - 1)
    }

    @Test
    fun quickGlideThatReturnsToItsFirstKey() {
        down(0, 2, 0)
        assertFalse(move(0, 250f, 75f, 340f, 75f, 0, 70))
        assertTrue(move(0, 340f, 75f, 260f, 75f, 70, 150))
        assertNotNull(tracker.up(0, 260f, 75f, 160))
    }

    @Test
    fun verticalGlideInLandscape() {
        // 100 high, but 240 wide
        val key = GlideTracker.Key(240f, 0f, 480f, 100f)
        tracker.down(0, key, 240f, 360f, 50f, 0)
        assertTrue(move(0, 360f, 50f, 360f, 130f, 0, 200))
    }

    @Test
    fun verticalGlide() {
        down(0, 2, 0)
        assertTrue(move(0, 250f, 75f, 250f, 225f, 0, 150))
    }

    @Test
    fun tapsInFastTypingMaySmear() {
        down(0, 2, 0)
        assertNull(tracker.up(0, 250f, 75f, 60))
        down(0, 3, 150)
        assertFalse(move(0, 350f, 75f, 435f, 75f, 150, 210))
        assertNull(tracker.up(0, 435f, 75f, 215))
    }

    @Test
    fun glideRightAfterTap() {
        down(0, 2, 0)
        assertNull(tracker.up(0, 250f, 75f, 60))
        down(0, 3, 150)
        assertTrue(move(0, 350f, 75f, 750f, 75f, 150, 350))
        assertNotNull(tracker.up(0, 750f, 75f, 350))
        // the threshold is normal again after a while
        down(0, 2, 2000)
        assertTrue(move(0, 250f, 75f, 330f, 75f, 2000, 2150))
    }

    @Test
    fun rolloverTyping() {
        assertNull(tracker.beforeDown())
        down(0, 2, 0)
        assertNull(tracker.beforeDown())
        down(1, 6, 80)
        assertEquals(State.Tap, tracker.state(0))
        // the first one drifts away while the second finger is already down
        assertFalse(move(0, 250f, 75f, 340f, 75f, 80, 120))
        assertNull(tracker.up(0, 340f, 75f, 120))
        assertFalse(move(1, 650f, 75f, 720f, 75f, 120, 160))
        assertNull(tracker.up(1, 720f, 75f, 170))
    }

    @Test
    fun strayedFinger() {
        down(0, 2, 0)
        assertFalse(tracker.hasStrayed(0, 550f, 75f))
        tracker.beforeDown()
        down(1, 6, 80)
        assertFalse(tracker.hasStrayed(0, 340f, 75f))
        assertTrue(tracker.hasStrayed(0, 450f, 75f))
    }

    @Test
    fun longTapSlippingTowardsNeighbour() {
        down(0, 2, 0)
        assertFalse(move(0, 250f, 75f, 250f, 75f, 0, 1000))
        // still nearer to its own key than a glide to the next one would end
        assertFalse(move(0, 250f, 75f, 305f, 75f, 1000, 1200))
        assertNull(tracker.up(0, 305f, 75f, 1210))
    }

    @Test
    fun longPressThenMove() {
        down(0, 2, 0)
        tracker.claim(0)
        assertFalse(move(0, 250f, 75f, 600f, -100f, 400, 700))
        assertNull(tracker.glide)
        assertNull(tracker.up(0, 600f, -100f, 710))
    }

    @Test
    fun movingCancelsLongPress() {
        down(0, 2, 0)
        assertFalse(tracker.move(0, 270f, 75f, 50))
        assertFalse(tracker.hasMoved(0))
        assertFalse(tracker.move(0, 280f, 75f, 100))
        assertTrue(tracker.hasMoved(0))
    }

    @Test
    fun secondFingerFinishesGlide() {
        down(0, 2, 0)
        assertTrue(move(0, 250f, 75f, 550f, 75f, 0, 300))
        val path = tracker.beforeDown()
        assertNotNull(path)
        assertEquals(550f, path!!.x[path.size - 1])
        down(1, 7, 310)
        assertEquals(State.Finished, tracker.state(0))
        // the rest of the first trace is ignored
        assertFalse(move(0, 550f, 75f, 50f, 75f, 310, 500))
        assertNull(tracker.glide)
        assertNull(tracker.up(0, 50f, 75f, 510))
        // but the second one can be a glide, too
        assertTrue(move(1, 750f, 75f, 450f, 75f, 510, 800))
    }

    @Test
    fun cancel() {
        down(0, 2, 0)
        assertTrue(move(0, 250f, 75f, 550f, 75f, 0, 300))
        tracker.clear()
        assertNull(tracker.glide)
        assertFalse(tracker.move(0, 600f, 75f, 310))
        assertNull(tracker.up(0, 600f, 75f, 320))
    }

    @Test
    fun unknownPointer() {
        assertFalse(tracker.move(3, 0f, 0f, 0))
        assertNull(tracker.up(3, 0f, 0f, 0))
        assertFalse(tracker.hasMoved(3))
    }

    @Test
    fun veryLongTraceIsThinnedOut() {
        val points = GlidePoints(64)
        val total = 10_000
        for (i in 0 until total) {
            points.add(i.toFloat(), -i.toFloat(), 1000L + 4 * i)
            assertTrue(points.size <= 64)
            // the latest point is always there
            assertEquals(i.toFloat(), points.lastX)
        }
        val path = points.toPath()
        assertTrue(path.size > 32)
        assertEquals(0f, path.x[0])
        assertEquals(total - 1f, path.x[path.size - 1])
        for (i in 0 until path.size) {
            assertEquals(4 * path.x[i].toInt(), path.t[i])
            assertEquals(-path.x[i], path.y[i], 0f)
        }
        // evenly
        val step = path.x[1] - path.x[0]
        for (i in 1 until path.size - 1) assertEquals(step, path.x[i] - path.x[i - 1])
        assertTrue(path.x[path.size - 1] - path.x[path.size - 2] in 1f..step)
    }

    /** draws a circle around ([cx], [cy]) with [radius], starting at angle 0 */
    private fun circle(
        id: Int,
        keyIndex: Int,
        cx: Float,
        cy: Float,
        radius: Float,
        start: Long,
        steps: Int = 16
    ): Boolean {
        val key = GlideTracker.Key(keyIndex * 100f, 0f, keyIndex * 100f + 100f, 150f)
        tracker.down(id, key, 100f, cx + radius, cy, start)
        var started = false
        for (i in 1..steps) {
            val angle = 2.0 * PI * i / steps
            val x = cx + (radius * cos(angle)).toFloat()
            val y = cy + (radius * sin(angle)).toFloat()
            if (tracker.move(id, x, y, start + i * 10L)) {
                assertFalse("started twice", started)
                started = true
            }
        }
        return started
    }

    @Test
    fun singleKeyCircleSmallRadius() {
        // radius 0.25 widths stays completely inside key [200..300] x [0..150]
        assertTrue(circle(0, 2, 250f, 75f, 25f, 0L))
        assertEquals(State.Glide, tracker.state(0))
        assertNotNull(tracker.up(0, 275f, 75f, 170L))
    }

    @Test
    fun singleKeyCircleMediumRadiusAfterTap() {
        down(0, 2, 0L)
        assertNull(tracker.up(0, 250f, 75f, 50L))
        // radius 0.32 widths right after a tap still starts a circle glide
        assertTrue(circle(0, 2, 250f, 75f, 32f, 120L))
        assertEquals(State.Glide, tracker.state(0))
        assertNotNull(tracker.up(0, 282f, 75f, 290L))
    }

    @Test
    fun highArcLengthJitteryTapIsStillTap() {
        down(0, 2, 0L)
        // large cumulative arc length (~4.8 key widths) from tiny +-0.08 width jitter
        for (i in 1..30) {
            val x = if (i % 2 == 0) 242f else 258f
            assertFalse(tracker.move(0, x, 75f, i * 10L))
        }
        assertFalse(tracker.hasMoved(0))
        assertNull(tracker.up(0, 250f, 75f, 310L))
    }

    @Test
    fun fastAdjacentTwoKeyGlides() {
        // 65ms, 0.85 key widths: undecided mid-motion, recognized as glide on lift
        down(0, 2, 0L)
        assertFalse(move(0, 250f, 75f, 335f, 75f, 0L, 60L))
        assertNotNull(tracker.up(0, 335f, 75f, 65L))

        // 85ms, 0.85 key widths right after the previous glide
        down(0, 2, 200L)
        assertFalse(move(0, 250f, 75f, 335f, 75f, 200L, 280L))
        assertNotNull(tracker.up(0, 335f, 75f, 285L))
    }

    @Test
    fun fastRolloverFinishesShortGlide() {
        down(0, 2, 0L)
        // pointer 0 has already traveled 0.9 key widths onto the next key, still undecided
        assertFalse(move(0, 250f, 75f, 340f, 75f, 0L, 60L))
        assertEquals(State.Undecided, tracker.state(0))
        // pointer 1 touches down before pointer 0 lifts: pointer 0 finishes as a glide
        val path = tracker.beforeDown()
        assertNotNull(path)
        assertEquals(340f, path!!.x[path.size - 1])
        assertEquals(State.Finished, tracker.state(0))
        down(1, 7, 65L)
        assertNull(tracker.up(0, 345f, 75f, 75L))
        // pointer 1 is not penalized as afterTap and can perform a fast short glide
        assertFalse(move(1, 750f, 75f, 835f, 75f, 65L, 125L))
        assertNotNull(tracker.up(1, 835f, 75f, 135L))
    }

    @Test
    fun toPathAtAppendsVirtualDwellPointWhenStationary() {
        val points = GlidePoints()
        points.add(150f, 75f, 100L)
        points.add(250f, 75f, 200L)
        assertEquals(200L, points.lastTime)

        // <= 30ms stationary hold does not append an extra point
        val shortHold = points.toPathAt(225L)
        assertEquals(2, shortHold.size)
        assertEquals(100, shortHold.t[1])

        // > 30ms stationary hold appends a virtual point at the held coordinates without mutating buffer
        val longHold = points.toPathAt(460L)
        assertEquals(3, longHold.size)
        assertEquals(250f, longHold.x[2], 0f)
        assertEquals(75f, longHold.y[2], 0f)
        assertEquals(360, longHold.t[2])
        assertEquals(2, points.size)
    }

    @Test
    fun rolloverBeforeDownPreservesStationaryDwell() {
        down(0, 2, 100L)
        assertTrue(move(0, 250f, 75f, 550f, 75f, 100L, 300L))
        // Finger 0 rests stationary on key (550, 75) for 240ms until finger 1 touches down at t=540ms
        val path = tracker.beforeDown(540L)
        assertNotNull(path)
        assertEquals(550f, path!!.x[path.size - 1], 0f)
        assertEquals(440, path.t[path.size - 1])
    }
}
