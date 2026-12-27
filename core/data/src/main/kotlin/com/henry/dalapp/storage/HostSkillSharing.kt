package com.henry.dalapp.storage

import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.contentDigest

private const val SKILL_GRANT_PREFIX = "skill:"

fun hostSkillKey(id: String) = "$SKILL_GRANT_PREFIX$id"
fun hostSkillId(key: String): String? = key.takeIf { it.startsWith(SKILL_GRANT_PREFIX) }?.removePrefix(SKILL_GRANT_PREFIX)
internal fun hostSkillPayload(skill: SkillDocument) = HostWire.json.encodeToString(skill)
fun hostSkillDigest(skill: SkillDocument) = contentDigest(hostSkillPayload(skill))

internal fun Pairing.blocksSkillReplacement(id: String) = !unified && extensions[hostSkillKey(id)]?.shared == true
