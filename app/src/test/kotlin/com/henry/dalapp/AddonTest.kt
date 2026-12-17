package com.henry.dalapp

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import okhttp3.HttpUrl.Companion.toHttpUrl

class AddonTest {
    private val host = "https://example.org/"
    private val sample = Addon("@hhhhenrry/dsh-plugin-workspace", "0.1.0-alpha.3", listOf("0.3.0-rc.1"),
        mapOf("zh" to "项目"), mapOf("zh" to "创建项目"), true,
        "hhhhenrry-dsh-plugin-workspace-0.1.0-alpha.3-${"a".repeat(64)}.tgz", "a".repeat(64))
    private val installed = BundleState(sample.version, true, true, false, false, null)
    private val catalog = AddonCatalog(1, listOf(sample))

    @Test fun unlistedReleaseGetsOneNoticeWithoutGrantingOrRefusingConsent() {
        val version = "0.3.0-rc.3"
        assertEquals(ServicePrompt.COMPATIBILITY, servicePrompt(listOf(sample), version, null, false, true))
        assertEquals(ServicePrompt.NONE, servicePrompt(listOf(sample), version, null, true, true))
        assertEquals(ServicePrompt.NONE, servicePrompt(listOf(sample), version, null, false, false))
        assertNull(sample.plan(version, null, feed, allowed, true))
        val updated = sample.copy(dsh = sample.dsh + version)
        assertEquals(ServicePrompt.CONSENT, servicePrompt(listOf(sample, updated), version, null, true, true))
        assertEquals(ServicePrompt.NONE, servicePrompt(listOf(updated), version, allowed.copy(allowed = false), false, true))
        assertEquals(ServicePrompt.NONE, servicePrompt(listOf(updated), version, allowed, false, true))
    }

    @Test fun rangeCoversFutureCandidatesAndPatchesWithoutAssumingNewApiCompatibility() {
        val range = ">=0.3.0-rc.1 <0.4.0-0"
        val p = sample.copy(dsh = listOf(range))
        val data = Json.encodeToString(AddonCatalog(2, listOf(p)))
        assertEquals(p, AddonCatalog.parse(data).plugins.single())
        for (host in listOf("0.3.0-rc.1", "0.3.0-rc.2", "0.3.0-rc.3", "0.3.0-rc.4", "0.3.0-rc.100+local", "0.3.0", "0.3.17")) {
            assertTrue(host, p.compatible(host))
            assertEquals(AddonAction.INSTALL, p.plan(host, null, feed, allowed, false)?.action)
        }
        for (host in listOf("0.3.0-beta.2", "0.3.0-rc.0", "0.3.0-rc.01", "0.3.1-beta.1", "0.4.0-alpha.1", "0.4.0", "1.0.0", "0.3.x", "bad")) {
            assertFalse(host, p.compatible(host))
        }
        for (bad in listOf("*", ">=0.3.0", ">=0.4.0 <0.3.0", ">=0.3.0 <0.3.0", ">=0.3.0 <0.4.0 || *")) {
            assertTrue(runCatching { AddonCatalog.parse(data.replace(range, bad)) }.isFailure)
        }
        assertTrue(runCatching { AddonCatalog.parse(Json.encodeToString(AddonCatalog(1, listOf(p)))) }.isFailure)
        assertFalse(sample.compatible("0.3.0-rc.4"))
        val old = installed.copy(source = feed.resolve(sample.file).toString(), broken = true)
        val upgrade = p.copy(version = "0.1.0-alpha.5")
        assertEquals(AddonAction.UPDATE, upgrade.plan("0.3.0-rc.4", old, feed, allowed, false)?.action)
        assertNull(upgrade.plan("0.3.0-rc.4", old.copy(enabled = false), feed, allowed, false))
        assertNull(upgrade.plan("0.3.0-rc.4", old, feed, null, false))
    }

    @Test fun bundledCorePluginsAcceptFutureRcAndStablePatches() {
        val raw = java.io.File("src/main/res/raw/dalapp_catalog.json").readText()
        val core = AddonCatalog.parse(raw).plugins.filter { it.coreComponent }
        assertEquals(4, core.size)
        for (p in core) {
            assertTrue(p.name, p.compatible("0.3.0-rc.42"))
            assertTrue(p.name, p.compatible("0.3.7"))
            assertFalse(p.name, p.compatible("0.4.0-rc.1"))
        }
    }

    @Test fun downloadsStayOnTheChosenSource() {
        assertNotNull(AddonSource.validate("https://files.example.org/dalapp/catalog.json", host))
        for (address in listOf("https://name@files.example.org/catalog.json", "http://site.org/catalog.json",
            "https://files.example.org/catalog.json?key=value", "https://files.example.org/catalog.json#name", "http://127.0.0.1:47812/catalog.json")) {
            assertNull(AddonSource.validate(address, host))
        }
        val data = Json.encodeToString(catalog)
        assertEquals(catalog,AddonCatalog.parse(data))
        for (file in listOf("../data.tgz", "https://other.org/p.tgz", "evil.tgz")) {
            assertTrue(runCatching { AddonCatalog.parse(data.replace(sample.file, file)) }.isFailure)
        }
    }
    private val feed = "https://files.example.org/dalapp/catalog.json".toHttpUrl()
    private val allowed = Maintenance(feed.toString(), true)
    private fun plan(p: Addon = sample, b: BundleState? = null, d: Maintenance? = allowed, repair: Boolean = false) =
        p.plan("0.3.0-rc.1", b, feed, d, repair)?.action

    @Test fun maintenanceRequiresMatchingConsentAndRespectsOptOuts() {
        assertNull(plan(d = null))
        assertNull(plan(d = allowed.copy(allowed = false)))
        assertNull(plan(d = allowed.copy(source = "https://mirror.org/catalog.json")))
        assertNull(plan(p = sample.copy(dsh = listOf("0.3.1"))))
        assertNull(plan(p = sample.copy(name = "@hhhhenrry/dsh-plugin-exa-search", recommended = false)))
        assertEquals(AddonAction.INSTALL, plan())
        assertEquals(AddonAction.INSTALL, plan(sample.copy(name = "@hhhhenrry/dsh-plugin-new")))
        assertNull(plan(b = installed.copy(enabled = false), repair = true))
        val removed = allowed.copy(removed = setOf(sample.name))
        assertNull(plan(d = removed))
        assertEquals(AddonAction.INSTALL, plan(d = removed, repair = true))
    }
    @Test fun onlyUpdateOlderArchivesFromTheAuthorizedFeed() {
        val old = installed.copy(version = "0.1.0-alpha.2", source = feed.resolve(sample.file.replace("alpha.3", "alpha.2")).toString())
        assertEquals(AddonAction.UPDATE, plan(b = old))
        assertNull(plan(b = old.copy(locked = true)))
        assertNull(plan(b = old.copy(source = "file:/custom")))
        assertNull(plan(b = old.copy(source = old.source!!.replace("files.example.org", "other.org"))))
        assertNull(plan(b = old.copy(enabled = false)))
        assertNull(plan(b = installed))
        assertTrue(sample.isNewerThan("0.1.0-alpha.2"))
        assertFalse(sample.isNewerThan("0.1.0-alpha.11"))
        assertFalse(sample.isNewerThan("0.1.0"))
    }
    @Test fun successRequiresMatchingActivation() {
        fun result(app: String) = buildJsonObject { put("application",app) }
        fun verified(state: BundleState?) = checkChange(result("applied"),AddonAction.INSTALL,sample.version,state)
        assertEquals(R.string.addon_done,verified(installed))
        for (state in listOf(null,installed.copy(enabled=false),installed.copy(broken=true),installed.copy(version="1.0.0")))
            assertEquals(R.string.addon_check_failed,verified(state))
        assertEquals(R.string.addon_restart,checkChange(result("restart-required"),AddonAction.INSTALL,sample.version,installed))
        assertEquals(R.string.addon_done,checkChange(result("applied"),AddonAction.REMOVE,sample.version,null))
    }
}
