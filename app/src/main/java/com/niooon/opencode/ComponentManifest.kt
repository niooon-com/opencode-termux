package com.niooon.opencode

import java.io.File

object ComponentManifest {

    data class Component(
        val id: String,
        val version: String,
        val label: String,
        val kind: String,
        val spec: String,
        val approxMb: Double
    )

    data class PendingPlan(
        val pending: List<Component>,
        val totalComponents: Int,
        val estimatedMb: Double,
        val isDeltaUpdate: Boolean
    )

    fun parse(raw: String): List<Component> {
        val result = ArrayList<Component>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val parts = trimmed.split("|")
            if (parts.size < 6) continue
            val id = parts[0].trim()
            val version = parts[1].trim()
            val label = parts[2].trim()
            val kind = parts[3].trim()
            val spec = parts[4].trim()
            val approxMb = parts[5].trim().toDoubleOrNull()?.coerceAtLeast(0.5) ?: 1.0
            if (id.isNotEmpty() && version.isNotEmpty() && kind.isNotEmpty()) {
                result.add(Component(id, version, label, kind, spec, approxMb))
            }
        }
        return result
    }

    /**
     * Compares bundled components against per-component version stamps inside Ubuntu.
     * Existing tools whose installed version matches are skipped on launch and updates.
     */
    fun buildPendingPlan(
        components: List<Component>,
        stampsDir: File,
        hadLegacyBootstrapStamp: Boolean
    ): PendingPlan {
        val pending = ArrayList<Component>()
        var matchedCount = 0
        for (comp in components) {
            val stampFile = File(stampsDir, comp.id)
            val installedVer = if (stampFile.isFile) {
                runCatching { stampFile.readText(Charsets.UTF_8).trim() }.getOrDefault("")
            } else {
                ""
            }
            if (installedVer == comp.version) {
                matchedCount++
            } else {
                pending.add(comp)
            }
        }
        val estMb = pending.sumOf { it.approxMb }
        val isDelta = matchedCount > 0 || hadLegacyBootstrapStamp
        return PendingPlan(
            pending = pending,
            totalComponents = components.size,
            estimatedMb = estMb,
            isDeltaUpdate = isDelta && pending.isNotEmpty()
        )
    }
}
