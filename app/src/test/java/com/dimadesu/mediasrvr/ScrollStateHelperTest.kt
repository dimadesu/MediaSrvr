package com.dimadesu.mediasrvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollStateHelperTest {

    @Test
    fun isAtBottom_returnsFalseBeforeLayout() {
        assertFalse(ScrollStateHelper.isAtBottom(scrollY = 0, viewportHeight = 0, contentHeight = 0))
        assertFalse(ScrollStateHelper.isAtBottom(scrollY = 0, viewportHeight = 0, contentHeight = 500))
        assertFalse(ScrollStateHelper.isAtBottom(scrollY = 0, viewportHeight = 800, contentHeight = 0))
    }

    @Test
    fun isAtBottom_detectsBottomAndNonOverflowingContent() {
        // Content fits within viewport
        assertTrue(ScrollStateHelper.isAtBottom(scrollY = 0, viewportHeight = 1000, contentHeight = 600))
        // Overflowing content scrolled to bottom
        assertTrue(ScrollStateHelper.isAtBottom(scrollY = 400, viewportHeight = 1000, contentHeight = 1400))
        // Overflowing content scrolled up
        assertFalse(ScrollStateHelper.isAtBottom(scrollY = 0, viewportHeight = 1000, contentHeight = 1400))
        assertFalse(ScrollStateHelper.isAtBottom(scrollY = 200, viewportHeight = 1000, contentHeight = 1400))
    }

    @Test
    fun isFollowingOverflowBottom_requiresOverflowAndBottomPosition() {
        // Not laid out
        assertFalse(ScrollStateHelper.isFollowingOverflowBottom(scrollY = 0, viewportHeight = 0, contentHeight = 0))
        // Content fits in viewport (user sees top + bottom; rotating to shorter landscape shouldn't jump to bottom)
        assertFalse(ScrollStateHelper.isFollowingOverflowBottom(scrollY = 0, viewportHeight = 1000, contentHeight = 800))
        // Overflowing content at top or middle
        assertFalse(ScrollStateHelper.isFollowingOverflowBottom(scrollY = 0, viewportHeight = 1000, contentHeight = 1500))
        assertFalse(ScrollStateHelper.isFollowingOverflowBottom(scrollY = 250, viewportHeight = 1000, contentHeight = 1500))
        // Overflowing content scrolled all the way down
        assertTrue(ScrollStateHelper.isFollowingOverflowBottom(scrollY = 500, viewportHeight = 1000, contentHeight = 1500))
    }

    @Test
    fun computeRestoredScrollY_anchorsBottomOrClampsSavedPosition() {
        // Following bottom -> null tells caller to fullScroll(FOCUS_DOWN)
        assertNull(
            ScrollStateHelper.computeRestoredScrollY(
                savedScrollY = 500,
                savedFollowingBottom = true,
                viewportHeight = 600,
                contentHeight = 1400
            )
        )
        // Scrolled at top -> stays at top even when landscape overflows
        assertEquals(
            0,
            ScrollStateHelper.computeRestoredScrollY(
                savedScrollY = 0,
                savedFollowingBottom = false,
                viewportHeight = 600,
                contentHeight = 1400
            )
        )
        // Scrolled to middle -> preserved verbatim if within range
        assertEquals(
            350,
            ScrollStateHelper.computeRestoredScrollY(
                savedScrollY = 350,
                savedFollowingBottom = false,
                viewportHeight = 600,
                contentHeight = 1400
            )
        )
        // Saved scrollY exceeds new max scroll -> clamped cleanly
        assertEquals(
            200,
            ScrollStateHelper.computeRestoredScrollY(
                savedScrollY = 900,
                savedFollowingBottom = false,
                viewportHeight = 1000,
                contentHeight = 1200
            )
        )
        // Content now fits in viewport -> clamped to 0
        assertEquals(
            0,
            ScrollStateHelper.computeRestoredScrollY(
                savedScrollY = 300,
                savedFollowingBottom = false,
                viewportHeight = 1200,
                contentHeight = 900
            )
        )
    }

    @Test
    fun canRestoreScroll_requiresPendingRestoreAndBothListsCommitted() {
        assertFalse(ScrollStateHelper.canRestoreScroll(pendingScrollRestore = false, initialUrlsCommitted = true, initialLogsCommitted = true))
        assertFalse(ScrollStateHelper.canRestoreScroll(pendingScrollRestore = true, initialUrlsCommitted = false, initialLogsCommitted = true))
        assertFalse(ScrollStateHelper.canRestoreScroll(pendingScrollRestore = true, initialUrlsCommitted = true, initialLogsCommitted = false))
        assertTrue(ScrollStateHelper.canRestoreScroll(pendingScrollRestore = true, initialUrlsCommitted = true, initialLogsCommitted = true))
    }
}
