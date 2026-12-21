package com.henry.dalapp.integration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemShortcutsRegressionTest {
    private val phone = SystemTarget("local-id", "助手", "手机", files = true, phone = true)
    private val group = SystemTarget("group:g", "群", "群聊", files = true, phone = false)
    private val host = SystemTarget("server:agent", "远程", "VPS", files = false, phone = false)

    @Test
    fun namedTargetsAreOptInAndOptOutPreservesUserPins() {
        val targets = listOf(phone, group, host)
        val ids = targets.map { SystemShortcutSpec(it).id }.toSet()
        val enabled = systemShortcutPlan(targets, true, 5, ids, ids)
        assertEquals(targets.map { it.id }, enabled.dynamic.mapNotNull { directShareTarget(it.id) })
        assertEquals(setOf(SHARE_TEXT, SHARE_FILES), enabled.dynamic.first { it.target == group }.categories)
        assertEquals(setOf(SHARE_TEXT), enabled.dynamic.first { it.target == host }.categories)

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
        assertEquals(listOf(phone), plan.dynamic.mapNotNull { it.target })
        assertEquals(setOf(removed), plan.removed)
        assertEquals(renamed, plan.pinnedOnly.single().target)
        assertEquals(pinnedHost, plan.pinnedOnly.single().id)
        assertFalse(SHARE_TEXT in plan.pinnedOnly.single().categories)
        assertNull(directShareTarget("other"))
    }

    @Test
    fun widgetNeverPerformsAnUnavailableOrWrongTargetsAction() {
        val target = WidgetTarget(phone.id, phone.name, phone.device, phone.phone)
        assertEquals(WidgetSelection(phone.id, WidgetAction.Voice), WidgetSelection(phone.id, WidgetAction.Voice).resolve(target))
        assertEquals(WidgetSelection(phone.id, WidgetAction.Compose), WidgetSelection(phone.id, WidgetAction.Voice).resolve(target.copy(phone = false)))
        assertEquals(WidgetSelection(), WidgetSelection(phone.id, WidgetAction.Camera).resolve(null))
        assertEquals(WidgetSelection(), WidgetSelection(phone.id, WidgetAction.Camera).resolve(target.copy(id = group.id)))
        assertEquals(listOf(WidgetAction.Compose), widgetActions(target.copy(phone = false)))
    }
}
