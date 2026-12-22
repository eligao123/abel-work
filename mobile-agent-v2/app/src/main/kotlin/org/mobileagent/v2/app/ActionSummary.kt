package org.mobileagent.v2.app

import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RectPx

internal fun ActionProposal.gestureStart(target: RectPx?): Pair<Int, Int>? {
    val x = xPx ?: target?.let { it.left + it.width / 2 } ?: return null
    val y = yPx ?: target?.let { it.top + it.height / 2 } ?: return null
    return x to y
}

internal fun ActionProposal.summaryFor(surface: ObservedSurface): String {
    val point = gestureStart(nodeId?.let(surface::nodeById)?.bounds)
    val coordinates = point?.let { "${it.first},${it.second}" }
    return when (actionKind) {
        ActionKind.TAP, ActionKind.PAY, ActionKind.SEND, ActionKind.DELETE, ActionKind.SUBMIT ->
            coordinates?.let { "CLICK($it)" } ?: actionKind.name
        ActionKind.LONG_PRESS -> coordinates?.let { "LONG_PRESS($it)" } ?: actionKind.name
        ActionKind.SWIPE -> {
            val endX = metadata["endXPx"]?.toIntOrNull()
            val endY = metadata["endYPx"]?.toIntOrNull()
            if (coordinates == null || endX == null || endY == null) actionKind.name
            else "SWIPE($coordinates->$endX,$endY)"
        }
        ActionKind.TYPE_TEXT -> "TEXT(len=${text?.length ?: 0})"
        ActionKind.LAUNCH_APP -> {
            val target = metadata["packageName"]?.takeIf { it.isNotBlank() }
                ?: metadata["appName"]?.takeIf { it.isNotBlank() }
                ?: "unknown"
            "LAUNCH_APP($target)"
        }
        ActionKind.OPEN_QUICK_SETTINGS -> "OPEN_QUICK_SETTINGS"
        else -> actionKind.name
    }
}
