package com.henry.dalapp.integration

import com.henry.dalapp.feature.chat.SystemDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemShortcutsRegressionTest {
    private val phone = SystemTarget("local-id", "助手", "手机", SystemDestination.PHONE)
    private val group = SystemTarget("group:g", "群", "群聊", SystemDestination.GROUP)
    private val host = SystemTarget("host:00000000-0000-0000-0000-000000000001:00000000-0000-0000-0000-000000000002", "远程", "VPS", SystemDestination.HOST)

    @Test
    fun namedTargetsAreOptInAndOptOutPreservesUserPins() {
        val targets = listOf(phone, group, host)
        val ids = targets.map { SystemShortcutSpec(it).id }.toSet()
        val enabled = systemShortcutPlan(targets, true, 6, ids, ids)
        assertEquals(listOf(WidgetAction.Choose, WidgetAction.Camera, WidgetAction.Voice), enabled.dynamic.take(3).map { it.action })
        assertEquals(targets.map { it.id }, enabled.dynamic.drop(3).mapNotNull { directShareTarget(it.id) })
        assertEquals(setOf(SHARE_TEXT, SHARE_FILES), enabled.dynamic.first { it.target == group }.categories)
        assertEquals(setOf(SHARE_TEXT, SHARE_FILES), enabled.dynamic.first { it.target == host }.categories)

        val disabled = systemShortcutPlan(targets, false, 5, ids, ids)
        assertEquals(listOf(WidgetAction.Choose, WidgetAction.Camera, WidgetAction.Voice), disabled.dynamic.map { it.action })
        assertTrue(disabled.dynamic.all { it.target == null && directShareTarget(it.id) == null })
        assertEquals(ids, disabled.pinnedOnly.map { it.id }.toSet())
        assertTrue(disabled.pinnedOnly.none { SHARE_TEXT in it.categories || SHARE_FILES in it.categories })
        assertTrue(disabled.removed.isEmpty())
    }

    @Test
    fun targetDeletionIsNotConfusedWithPlatformCapacityOrRenaming() {
        val removed = SystemShortcutSpec(group).id
        val pinnedHost = SystemShortcutSpec(host).id
        val renamed = host.copy(name = "新名字")
        val plan = systemShortcutPlan(listOf(phone, renamed), true, 1, setOf(removed, pinnedHost), setOf(removed, "other"))
        assertEquals(emptyList<SystemTarget>(), plan.dynamic.mapNotNull { it.target })
        assertEquals(setOf(removed), plan.removed)
        assertEquals(renamed, plan.pinnedOnly.single().target)
        assertEquals(pinnedHost, plan.pinnedOnly.single().id)
        assertFalse(SHARE_TEXT in plan.pinnedOnly.single().categories)
        assertNull(directShareTarget("other"))
    }

    @Test
    fun genericActionsAreReservedBeforeNamedTargets() {
        val plan = systemShortcutPlan(listOf(host, phone, group), true, 4, emptySet(), emptySet(), listOf(host.id))
        assertEquals(listOf(WidgetAction.Choose, WidgetAction.Camera, WidgetAction.Voice), plan.dynamic.take(3).map { it.action })
        assertEquals(host.id, plan.dynamic[3].target?.id)
    }

    @Test
    fun userPriorityOrdersRemainingNamedTargets() {
        val plan = systemShortcutPlan(listOf(phone, group, host), true, 5, emptySet(), emptySet(), listOf(host.id, group.id))
        assertEquals(listOf(host.id, group.id), plan.dynamic.drop(3).mapNotNull { it.target?.id })
    }

    @Test
    fun offlineHostedServerTargetsAreNotDeletedFromCompleteSnapshot() {
        val removed = SystemShortcutSpec(host).id
        val plan = systemShortcutPlan(
            listOf(phone), true, 4, setOf(removed), setOf(removed),
            allowRemovals = true, preserveServers = setOf(com.henry.dalapp.host.HostedId.parse(host.id)!!.server),
        )
        assertTrue(plan.removed.isEmpty())
        val disabled = systemShortcutPlan(
            listOf(phone), false, 4, setOf(removed), setOf(removed),
            allowRemovals = true, preserveServers = setOf(com.henry.dalapp.host.HostedId.parse(host.id)!!.server),
        )
        assertTrue(disabled.removed.isEmpty())
        assertTrue(disabled.dynamic.none { it.target != null })
    }

    @Test
    fun widgetNeverPerformsAnUnavailableOrWrongTargetsAction() {
        val target = WidgetTarget(phone.id, phone.name, phone.device, phone.phone)
        assertEquals(widgetActions(target), widgetActions(WidgetTarget(host.id, host.name, host.device, false)))
        assertEquals(WidgetSelection(phone.id, WidgetAction.Voice), WidgetSelection(phone.id, WidgetAction.Voice).resolve(target))
        assertEquals(WidgetSelection(phone.id, WidgetAction.Compose), WidgetSelection(phone.id, WidgetAction.Voice).resolve(target.copy(phone = false)))
        assertEquals(WidgetSelection(), WidgetSelection(phone.id, WidgetAction.Camera).resolve(null))
        assertEquals(WidgetSelection(), WidgetSelection(phone.id, WidgetAction.Camera).resolve(target.copy(id = group.id)))
        assertEquals(listOf(WidgetAction.Compose), widgetActions(target.copy(phone = false)))
    }
}
