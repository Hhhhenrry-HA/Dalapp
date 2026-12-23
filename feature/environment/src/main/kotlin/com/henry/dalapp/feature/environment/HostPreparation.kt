package com.henry.dalapp.feature.environment

import android.content.res.AssetManager
import com.henry.dalapp.env.DalappHostBlocker
import com.henry.dalapp.env.DalappSshHost
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshHostChanged
import com.henry.dalapp.env.SshRemoteWorkspace
import com.henry.dalapp.env.DalappHostBlocker.DEPLOYMENT_PENDING
import com.henry.dalapp.env.DalappHostBlocker.INSTALL_PATH_CONFLICT
import com.henry.dalapp.env.DalappHostBlocker.JAVA_17_REQUIRED
import com.henry.dalapp.env.DalappHostBlocker.LINGER_REQUIRED
import com.henry.dalapp.env.DalappHostBlocker.REQUIRED_TOOLS_MISSING
import com.henry.dalapp.env.DalappHostBlocker.UNSUPPORTED_ARCHITECTURE
import com.henry.dalapp.env.DalappHostBlocker.UNSUPPORTED_DATA
import com.henry.dalapp.env.DalappHostBlocker.UNSUPPORTED_OS
import com.henry.dalapp.storage.DalappRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * The app fixes what it can with fixed commands. What it cannot fix is explained with copyable
 * commands; [askInChat] opens the chosen phone assistant with the problem in its input box, unsent.
 */
class HostSetupAssistance(
    val phoneAssistants: Map<String, String>,
    val askInChat: (assistantId: String, text: String, accepted: () -> Unit) -> Unit,
    private val repo: DalappRepository,
) {
    internal suspend fun diagnose(config: SshEnvironmentConfig, fingerprint: String): Map<String, String> =
        repo.useHostConnection(config) {
            pinnedWorkspace(config, fingerprint).use { ssh ->
                ssh.readPreparationDiagnostics()
            }
        }

    internal suspend fun apply(
        config: SshEnvironmentConfig,
        fingerprint: String,
        approved: Set<DalappHostBlocker>,
        neededBytes: Long?,
    ): Boolean = repo.useHostConnection(config) {
        val management = DalappSshHost(config, fingerprint)
        pinnedWorkspace(config, fingerprint).use { ssh ->
            for (action in offeredPreparationOrder) {
                if (action !in approved) continue
                // Approval is for these actions only, while their corresponding blockers are still present.
                val current = management.inspect()
                if (!current.installed && hasInsufficientInstallSpace(current.availableBytes, neededBytes)) return@use false
                if (action !in offeredPreparation(current.blockers)) continue
                if (action !in applicablePreparation(setOf(action), ssh.readPreparationDiagnostics())) return@use false
                val result = ssh.prepareCommand(checkNotNull(preparationCommand(action)), "", 120_000L).execute()
                if (result.timedOut || result.exitCode != 0) return@use false
            }
            true
        }
    }
}


/** A failed or missing SSH result calls for a fresh read, not a repeated write. */
internal suspend fun applyAndReinspect(apply: suspend () -> Boolean, recheck: suspend (Boolean) -> Unit) {
    val confirmed = try {
        apply()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: SshHostChanged) {
        throw failure
    } catch (_: Exception) {
        false
    }
    recheck(confirmed)
}

private fun pinnedWorkspace(config: SshEnvironmentConfig, fingerprint: String): SshRemoteWorkspace {
    if (config.assistantHostKey != fingerprint) throw SshHostChanged()
    return SshRemoteWorkspace(config.copy(remoteRootDir = "", assistantIds = emptySet()))
}

private val offeredPreparationOrder = listOf(JAVA_17_REQUIRED, REQUIRED_TOOLS_MISSING, LINGER_REQUIRED)
private val protectedBlockers = setOf(UNSUPPORTED_OS, UNSUPPORTED_ARCHITECTURE, INSTALL_PATH_CONFLICT,
    DEPLOYMENT_PENDING, UNSUPPORTED_DATA)

internal fun offeredPreparation(blockers: Collection<DalappHostBlocker>): Set<DalappHostBlocker> =
    if (blockers.any { it in protectedBlockers }) emptySet()
    else offeredPreparationOrder.filterTo(linkedSetOf()) { it in blockers }


internal fun applicablePreparation(offered: Set<DalappHostBlocker>, facts: Map<String, String>): Set<DalappHostBlocker> {
    if (facts["admin"] !in setOf("root", "sudo_available")) return emptySet()
    val supportedManager = facts["packageManager"] in setOf("apt", "dnf")
    val canFillTools = facts["missingTools"]?.split(',')?.any { it in packageTools } == true
    return offered.filterTo(linkedSetOf()) { action ->
        when (action) {
            JAVA_17_REQUIRED -> supportedManager
            REQUIRED_TOOLS_MISSING -> supportedManager && canFillTools
            LINGER_REQUIRED -> facts["init"] == "systemd" && facts["missingTools"]?.split(',')?.contains("loginctl") == false
            else -> false
        }
    }
}

private val packageTools = setOf("unzip", "sha256sum", "find", "flock", "mktemp")
private val diagnosedTools = packageTools + setOf("systemctl", "loginctl")
private val knownDistros = setOf("debian", "ubuntu", "linuxmint", "fedora", "rhel", "almalinux", "rocky", "centos", "amzn", "arch", "alpine", "opensuse-leap")

private val diagnosticsCommand = """
    PATH=/usr/bin:/bin
    export PATH
    distro=§(sed -n 's/^ID=//p' /etc/os-release 2>/dev/null | head -n 1 | tr -d '\"')
    package_manager=other
    if command -v apt-get >/dev/null 2>&1; then package_manager=apt
    elif command -v dnf >/dev/null 2>&1; then package_manager=dnf; fi
    admin=not_detected
    if [ "§(id -u)" -eq 0 ]; then admin=root
    elif command -v sudo >/dev/null 2>&1; then admin=sudo_available; fi
    init=other
    if [ "§(cat /proc/1/comm 2>/dev/null)" = systemd ]; then init=systemd; fi
    missing=
    for tool in ${diagnosedTools.joinToString(" ")}; do
        command -v "§tool" >/dev/null 2>&1 || missing="§missing§tool,"
    done
    printf 'distro=%s\npackageManager=%s\nadmin=%s\ninit=%s\nmissingTools=%s\n' "§distro" "§package_manager" "§admin" "§init" "§missing"
""".trimIndent().replace('§', '$')

private suspend fun SshRemoteWorkspace.readPreparationDiagnostics(): Map<String, String> {
    val result = prepareCommand(diagnosticsCommand, "", 15_000L).execute()
    check(!result.timedOut && result.exitCode == 0)
    return readPreparationFacts(result.stdout)
}

/** Forward only enumerated facts, never raw SSH output or site-specific strings. */
internal fun readPreparationFacts(output: String): Map<String, String> {
    val facts = output.lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
    fun value(key: String, allowed: Set<String>) = facts[key]?.takeIf { it in allowed } ?: "unknown"
    return buildMap {
        put("distro", value("distro", knownDistros))
        put("packageManager", value("packageManager", setOf("apt", "dnf", "other")))
        put("admin", value("admin", setOf("root", "sudo_available", "not_detected")))
        put("init", value("init", setOf("systemd", "other")))
        facts["missingTools"]?.let { put("missingTools", it.split(',').filter { tool -> tool in diagnosedTools }.distinct().joinToString(",")) }
    }
}

internal fun needsDifferentServer(blockers: Collection<DalappHostBlocker>): Boolean =
    UNSUPPORTED_OS in blockers || UNSUPPORTED_ARCHITECTURE in blockers

internal fun hasInsufficientInstallSpace(available: Long?, needed: Long?): Boolean =
    available != null && needed != null && available < needed

internal suspend fun deploymentFootprint(assets: AssetManager): Long = runInterruptible(Dispatchers.IO) {
    assets.open("dalapp-server.zip").use(::deploymentFootprint)
}

/** The remote staging directory holds the archive and a fresh unpacked release simultaneously. */
internal fun deploymentFootprint(input: InputStream): Long {
    var compressed = 0L
    val counted = object : FilterInputStream(input) {
        override fun read(): Int = input.read().also { if (it >= 0) compressed++ }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
            input.read(bytes, offset, length).also { if (it > 0) compressed += it }
    }
    val buffer = ByteArray(32 * 1024)
    var unpacked = 0L
    ZipInputStream(counted).use { archive ->
        while (archive.nextEntry != null) {
            while (true) {
                val count = archive.read(buffer)
                if (count < 0) break
                unpacked += count
            }
        }
        // Include any bytes after ZipInputStream has finished visiting entries.
        while (counted.read(buffer) >= 0) { /* Count only. */ }
    }
    return compressed + unpacked
}

private val commandPreamble = """
    set -eu
    PATH=/usr/bin:/bin
    export PATH
    as_admin() {
        if [ "§(id -u)" -eq 0 ]; then "§@"; else sudo -n -- "§@"; fi
    }
""".trimIndent()

private const val JAVA_APT = "openjdk-17-jre-headless"
private const val JAVA_DNF = "java-17-openjdk-headless"
private const val TOOLS_PACKAGES = "unzip coreutils findutils util-linux"

/**
 * Commands the owner can run by hand when the app cannot (for example sudo asks for a password).
 * Only the fixes the app itself knows; null when there is nothing safe to suggest.
 */
internal fun manualPreparationCommands(blockers: Collection<DalappHostBlocker>, facts: Map<String, String>?): String? {
    val sudo = if (facts?.get("admin") == "root") "" else "sudo "
    val manager = facts?.get("packageManager")
    fun install(apt: String, dnf: String) = when (manager) {
        "apt" -> "${sudo}apt-get install -y $apt"
        "dnf" -> "${sudo}dnf install -y $dnf"
        else -> null
    }
    return offeredPreparation(blockers).mapNotNull { action ->
        when (action) {
            JAVA_17_REQUIRED -> install(JAVA_APT, JAVA_DNF)
            REQUIRED_TOOLS_MISSING -> install(TOOLS_PACKAGES, TOOLS_PACKAGES)
            LINGER_REQUIRED -> "${sudo}loginctl enable-linger \"${'$'}USER\""
            else -> null
        }
    }.takeIf { it.isNotEmpty() }?.joinToString("\n")
}

private fun installPackages(apt: String, dnf: String) = """
    if command -v apt-get >/dev/null 2>&1; then
        as_admin env DEBIAN_FRONTEND=noninteractive apt-get -y --no-remove --no-upgrade --no-install-recommends install $apt
    elif command -v dnf >/dev/null 2>&1; then
        as_admin dnf -y --setopt=install_weak_deps=False install $dnf
    else
        exit 64
    fi
""".trimIndent()

internal fun preparationCommand(action: DalappHostBlocker): String? {
    val body = when (action) {
        JAVA_17_REQUIRED -> installPackages(JAVA_APT, JAVA_DNF)
        REQUIRED_TOOLS_MISSING -> """
            set --
            command -v unzip >/dev/null 2>&1 || set -- "§@" unzip
            if ! command -v sha256sum >/dev/null 2>&1 || ! command -v mktemp >/dev/null 2>&1; then
                set -- "§@" coreutils
            fi
            command -v find >/dev/null 2>&1 || set -- "§@" findutils
            command -v flock >/dev/null 2>&1 || set -- "§@" util-linux
            [ "§#" -ne 0 ] || exit 0
        """.trimIndent() + "\n" + installPackages("\"§@\"", "\"§@\"")
        LINGER_REQUIRED -> "as_admin loginctl enable-linger \"§(id -u)\""
        else -> return null
    }
    return (commandPreamble + "\n" + body).replace('§', '$')
}
