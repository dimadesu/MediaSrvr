package com.dimadesu.mediasrvr

internal object ScrollStateHelper {
    /**
     * Returns true when the ScrollView is laid out and scrolled to the bottom
     * (or its content fits entirely within the viewport).
     * Returns false before the first layout pass so pre-layout emissions never
     * falsely trigger auto-scroll.
     */
    fun isAtBottom(scrollY: Int, viewportHeight: Int, contentHeight: Int): Boolean {
        if (viewportHeight <= 0 || contentHeight <= 0) return false
        return scrollY + viewportHeight >= contentHeight
    }

    /**
     * Returns true when the user was actively scrolled to the bottom of overflowing content
     * (as opposed to sitting at scrollY == 0 on content that fit within the viewport).
     */
    fun isFollowingOverflowBottom(scrollY: Int, viewportHeight: Int, contentHeight: Int): Boolean {
        if (viewportHeight <= 0 || contentHeight <= viewportHeight) return false
        return scrollY + viewportHeight >= contentHeight
    }

    /**
     * Returns true when both the initial URL list and initial log list have been committed,
     * meaning the ScrollView content has all sections populated and can safely restore scroll.
     */
    fun canRestoreScroll(
        pendingScrollRestore: Boolean,
        initialUrlsCommitted: Boolean,
        initialLogsCommitted: Boolean,
    ): Boolean {
        return pendingScrollRestore && initialUrlsCommitted && initialLogsCommitted
    }

    /**
     * Computes the target scrollY after recreation, clamped to the new scrollable range.
     * Returns null when the caller should anchor to the bottom (fullScroll(FOCUS_DOWN)).
     */
    fun computeRestoredScrollY(
        savedScrollY: Int,
        savedFollowingBottom: Boolean,
        viewportHeight: Int,
        contentHeight: Int,
    ): Int? {
        if (savedFollowingBottom) return null
        val maxScroll = (contentHeight - viewportHeight).coerceAtLeast(0)
        return savedScrollY.coerceIn(0, maxScroll)
    }
}
