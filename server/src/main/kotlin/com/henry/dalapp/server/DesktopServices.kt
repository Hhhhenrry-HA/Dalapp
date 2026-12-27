package com.henry.dalapp.server

import com.henry.dalapp.host.DesktopModel
import com.henry.dalapp.host.DesktopServices
import com.henry.dalapp.host.HostModelGrant

/** Derived from one immutable snapshot. No profile, credential or network address crosses the pipe. */
internal fun ServerConfig.desktopView(): DesktopServices {
    val candidates = providers.values.flatMap { row ->
        val profile = row.item ?: return@flatMap emptyList()
        profile.models.map { model -> DesktopModel(model.id, model.effectiveDisplayName(), profile.name,
            HostModelGrant(profile.id, row.revision)) }
    }
    val counts = candidates.groupingBy { it.id }.eachCount()
    return DesktopServices(candidates.filter { counts[it.id] == 1 }, policy.item,
        userRevision.takeIf { it > 0 }, services.filterValues { it.item != null }.keys.sorted(),
        skills.values.count { it.item != null }, mcps.values.count { it.item != null })
}
