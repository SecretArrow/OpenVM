package dev.openvm.app.service

import dev.openvm.app.notify.Notifications
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM test of the notification/service constants contract (SPEC section
 * 3: notification constants/ids contract, no android.* at runtime — every
 * referenced member is a compile-time `const val`, inlined by the compiler).
 */
class ServiceActionsTest {

    @Test
    fun `action string constants are namespaced and stable`() {
        assertEquals("dev.openvm.app.service.action.START", VmForegroundService.ACTION_START)
        assertEquals("dev.openvm.app.service.action.STOP", VmForegroundService.ACTION_STOP)
        assertEquals("dev.openvm.app.service.action.RESTART", VmForegroundService.ACTION_RESTART)
    }

    @Test
    fun `action string constants are pairwise distinct`() {
        val actions = listOf(
            VmForegroundService.ACTION_START,
            VmForegroundService.ACTION_STOP,
            VmForegroundService.ACTION_RESTART,
        )
        assertEquals(3, actions.toSet().size)
        actions.forEach { assertTrue(it.startsWith("dev.openvm.app.service.action.")) }
    }

    @Test
    fun `wake lock tag matches contract`() {
        assertEquals("openvm:boot", VmForegroundService.WAKE_LOCK_TAG)
    }

    @Test
    fun `notification ids are unique`() {
        val ids = listOf(Notifications.ID_SERVICE, Notifications.ID_PROGRESS, Notifications.ID_EVENT_BASE)
        assertEquals(3, ids.toSet().size)
        assertNotEquals(Notifications.ID_SERVICE, Notifications.ID_PROGRESS)
        assertNotEquals(Notifications.ID_SERVICE, Notifications.ID_EVENT_BASE)
        assertNotEquals(Notifications.ID_PROGRESS, Notifications.ID_EVENT_BASE)
    }

    @Test
    fun `notification id values follow the contract`() {
        assertEquals(1, Notifications.ID_SERVICE)
        assertEquals(2, Notifications.ID_PROGRESS)
        assertEquals(1000, Notifications.ID_EVENT_BASE)
        assertTrue(Notifications.ID_PROGRESS > Notifications.ID_SERVICE)
        assertTrue(Notifications.ID_EVENT_BASE > Notifications.ID_PROGRESS)
    }

    @Test
    fun `channel ids are non-empty and distinct`() {
        val ids = listOf(Notifications.CH_STATUS, Notifications.CH_EVENTS, Notifications.CH_ERRORS)
        ids.forEach { assertTrue(it.isNotBlank()) }
        assertEquals(3, ids.toSet().size)
    }

    @Test
    fun `channel id values match the bridge protocol`() {
        assertEquals("vm_status", Notifications.CH_STATUS)
        assertEquals("vm_events", Notifications.CH_EVENTS)
        assertEquals("vm_errors", Notifications.CH_ERRORS)
    }
}
