package com.mtschoen.windowstream.viewer.connection

/** What can and cannot be restored after reconnecting to a server. */
data class WindowReopenPlan(

    /** Fresh v2 window ids to reopen, in the order the windows were previously open. */
    val windowIdsToReopen: List<ULong>,

    /** Native window handles that no longer appear in the catalogue; those windows are gone. */
    val missingWindowHandles: List<Long>
)
