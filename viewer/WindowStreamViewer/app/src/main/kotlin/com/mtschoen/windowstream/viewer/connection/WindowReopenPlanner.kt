package com.mtschoen.windowstream.viewer.connection

import com.mtschoen.windowstream.viewer.control.WindowDescriptor

/**
 * Matches the windows that were open before a connection dropped against the catalogue the
 * server advertises after reconnecting.
 *
 * The match is on the native window handle, not the v2 window id: a restarted coordinator
 * assigns fresh window ids, while the handle stays with the source window for as long as it
 * exists. Windows that closed while the viewer was disconnected simply drop out of the plan.
 */
object WindowReopenPlanner {

    /**
     * @param reconnectedToSameServer Whether the server being reconnected to is the same one
     *   [previousWindowHandles] were captured against, per [ConnectionEndpoint.representSameServer].
     *   Window handles are only meaningful on the server that issued them, so when this is false
     *   the plan is empty: replaying them against a different server's catalogue could coincidentally
     *   match an unrelated window that happens to share a handle value.
     */
    fun plan(
        previousWindowHandles: List<Long>,
        catalogue: Collection<WindowDescriptor>,
        reconnectedToSameServer: Boolean
    ): WindowReopenPlan {
        if (!reconnectedToSameServer) {
            return WindowReopenPlan(windowIdsToReopen = emptyList(), missingWindowHandles = emptyList())
        }
        val descriptorsByHandle: Map<Long, WindowDescriptor> = catalogue.associateBy { it.hwnd }
        val windowIdsToReopen: MutableList<ULong> = mutableListOf()
        val missingWindowHandles: MutableList<Long> = mutableListOf()
        for (handle in previousWindowHandles) {
            val descriptor: WindowDescriptor? = descriptorsByHandle[handle]
            if (descriptor == null) {
                missingWindowHandles.add(handle)
            } else {
                windowIdsToReopen.add(descriptor.windowId)
            }
        }
        return WindowReopenPlan(
            windowIdsToReopen = windowIdsToReopen,
            missingWindowHandles = missingWindowHandles
        )
    }
}
