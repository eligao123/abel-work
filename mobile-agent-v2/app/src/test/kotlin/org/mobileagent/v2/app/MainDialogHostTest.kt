package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class MainDialogHostTest {
    @Test
    fun normalDialogReplacesActiveOwnershipWithoutStealingDeveloperSensitiveSlot() {
        val first = Any()
        val sensitive = Any()
        val normal = Any()

        var ownership = DialogOwnership<Any>()
            .afterShow(first, developerSensitive = false)
        assertSame(first, ownership.active)
        assertNull(ownership.developerSensitive)

        ownership = ownership.afterShow(sensitive, developerSensitive = true)
        assertSame(sensitive, ownership.active)
        assertSame(sensitive, ownership.developerSensitive)

        ownership = ownership.afterShow(normal, developerSensitive = false)
        assertSame(normal, ownership.active)
        assertSame(sensitive, ownership.developerSensitive)
    }

    @Test
    fun dismissingDeveloperSensitiveDialogKeepsNewerActiveDialog() {
        val sensitive = Any()
        val active = Any()
        var ownership = DialogOwnership<Any>()
            .afterShow(sensitive, developerSensitive = true)
            .afterShow(active, developerSensitive = false)

        ownership = ownership.afterDismiss(sensitive)
        assertSame(active, ownership.active)
        assertNull(ownership.developerSensitive)

        ownership = ownership.afterDismiss(active)
        assertNull(ownership.active)
        assertEquals(DialogOwnership<Any>(), ownership)
    }
}
