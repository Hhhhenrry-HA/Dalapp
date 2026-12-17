package com.henry.dalapp

import okhttp3.HttpUrl

// Format 1 predates maintenance: these two built-in capabilities were originally optional.
internal val Addon.coreComponent: Boolean get() = recommended || name in setOf(
    "@hhhhenrry/dsh-plugin-regenerate", "@hhhhenrry/dsh-plugin-compaction-model",
)

internal enum class ServicePrompt { NONE, CONSENT, COMPATIBILITY }

internal fun servicePrompt(
    core: List<Addon>, version: String, decision: Maintenance?, dismissed: Boolean, checked: Boolean,
): ServicePrompt = when {
    !checked || core.isEmpty() -> ServicePrompt.NONE
    core.none { it.compatible(version) } -> if (dismissed) ServicePrompt.NONE else ServicePrompt.COMPATIBILITY
    decision == null -> ServicePrompt.CONSENT
    else -> ServicePrompt.NONE
}

internal data class ServiceChange(val addon: Addon, val action: AddonAction)

// Only replace an archive from the authorized feed. Never take over local, Git or registry installs.
internal fun Addon.ownsArchive(bundle: BundleState, catalog: HttpUrl): Boolean {
    val old = bundle.version ?: return false
    val spec = bundle.source ?: return false
    val prefix = "${name.drop(1).replace('/', '-')}-${old}-"
    val hash = spec.substringAfterLast('/').removePrefix(prefix).removeSuffix(".tgz")
    return hash.matches(Regex("[a-f0-9]{64}")) && spec == catalog.resolve("$prefix$hash.tgz")?.toString()
}

internal fun Addon.plan(version: String, bundle: BundleState?, source: HttpUrl, decision: Maintenance?, repair: Boolean): ServiceChange? {
    if (decision?.allowed != true || decision.source != source.toString() || !coreComponent || !compatible(version)) return null
    if (!repair && name in decision.removed) return null
    if (bundle == null) return ServiceChange(this, AddonAction.INSTALL)
    if (!bundle.enabled || bundle.locked || !bundle.removable || !ownsArchive(bundle, source)) return null
    if (isNewerThan(bundle.version) || (repair && bundle.broken && bundle.version == this.version))
        return ServiceChange(this, AddonAction.UPDATE)
    return null
}
