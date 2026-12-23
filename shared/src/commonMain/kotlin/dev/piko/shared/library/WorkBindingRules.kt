package dev.piko.shared.library

/**
 * Resolves cross-provider [WorkKeyAlias] chains (e.g. `bgm:123` -> `tmdb:tv:456`) with cycle protection.
 */
class WorkKeyAliasResolver(aliases: List<WorkKeyAlias>) {
    private val aliasMap: Map<String, String> = buildMap {
        // Latest alias wins if multiple entries define the same aliasKey.
        for (alias in aliases.sortedBy { it.createdAt }) {
            val from = alias.aliasKey.trim()
            val to = alias.canonicalKey.trim()
            if (from.isNotEmpty() && to.isNotEmpty() && from != to) {
                put(from, to)
            }
        }
    }

    /** Follows alias links until reaching the canonical key; breaks safely on cycles. */
    fun resolve(workKey: String): String {
        val trimmed = workKey.trim()
        if (trimmed.isEmpty()) return trimmed
        var current = trimmed
        val visited = HashSet<String>(4)
        while (visited.add(current)) {
            val next = aliasMap[current] ?: return current
            current = next
        }
        // Cycle detected: deterministically return lexicographically smallest key in the cycle.
        return visited.minOrNull() ?: trimmed
    }
}

/**
 * Guards against polluting global `gcid`-based bindings with small files (e.g. `.nfo`, `.txt`, tiny stubs)
 * or high-frequency `gcid`s that appear across many unrelated files (e.g. promo bumpers, empty files).
 */
object GcidGuard {
    /** Default minimum file size (64 KiB) below which a gcid is not trusted as a global work key. */
    const val DEFAULT_MIN_FILE_SIZE_BYTES: Long = 64L * 1024L

    /** Default maximum number of distinct files allowed to share a gcid before it is blacklisted. */
    const val DEFAULT_MAX_FREQUENCY: Int = 5

    /**
     * Scans a set of files and returns normalized uppercase `gcid`s that must be blacklisted because
     * they either belong to small files or appear more than [maxFrequency] times across distinct files.
     */
    fun detectBlacklistedGcids(
        files: List<LibraryFileInput>,
        minFileSizeBytes: Long = DEFAULT_MIN_FILE_SIZE_BYTES,
        maxFrequency: Int = DEFAULT_MAX_FREQUENCY,
        explicitBlacklist: Set<String> = emptySet(),
    ): Set<String> {
        val blacklisted = HashSet<String>()
        for (raw in explicitBlacklist) {
            raw.trim().takeIf { it.isNotEmpty() }?.uppercase()?.let { blacklisted.add(it) }
        }
        val fileIdsByGcid = HashMap<String, MutableSet<String>>()
        for (file in files) {
            if (file.isFolder) continue
            val gcid = file.gcid?.trim()?.takeIf { it.isNotEmpty() }?.uppercase() ?: continue
            if (file.sizeBytes in 0L until minFileSizeBytes) {
                blacklisted.add(gcid)
            }
            fileIdsByGcid.getOrPut(gcid) { HashSet() }.add(file.fileId)
        }
        for ((gcid, fileIds) in fileIdsByGcid) {
            if (fileIds.size > maxFrequency) {
                blacklisted.add(gcid)
            }
        }
        return blacklisted
    }

    /**
     * Sanitizes a [WorkBinding] against [blacklistedGcids] and [fileSizeBytes].
     * If the binding's `gcid` is blacklisted or too small, `gcid` is cleared so the binding falls back
     * to [WorkBinding.fallbackFileId]. Returns `null` if neither a valid `gcid` nor `fallbackFileId` remains.
     */
    fun sanitizeBinding(
        binding: WorkBinding,
        fileSizeBytes: Long? = null,
        blacklistedGcids: Set<String> = emptySet(),
        minFileSizeBytes: Long = DEFAULT_MIN_FILE_SIZE_BYTES,
    ): WorkBinding? {
        val gcid = binding.normalizedGcid
        val fallback = binding.normalizedFallbackFileId
        val gcidBlocked = gcid != null && (
            gcid in blacklistedGcids ||
                (fileSizeBytes != null && fileSizeBytes in 0L until minFileSizeBytes)
            )
        val effectiveGcid = if (gcidBlocked) null else gcid
        if (effectiveGcid == null && fallback == null) return null
        return if (effectiveGcid == binding.gcid && fallback == binding.fallbackFileId) {
            binding
        } else {
            binding.copy(gcid = effectiveGcid, fallbackFileId = fallback)
        }
    }
}

/**
 * Pure M:N binding merge rules enforcing:
 * 1. M:N `gcid <-> workKey` (a single gcid can bind to multiple works; a single work can bind to multiple gcids).
 * 2. Manual override immunity: once a file identity has any [BindingSource.MANUAL] binding, subsequent
 *    [BindingSource.AUTO] re-extractions for that file identity are ignored and cannot overwrite or erase it.
 * 3. Blacklisted/small-file `gcid` sanitization via [GcidGuard].
 */
object WorkBindingMerger {

    private data class BindingSlot(
        val fileIdentityKey: String,
        val workKey: String,
        val unitKey: String?,
        val partIndex: Int?,
        val role: BindingRole,
    )

    private fun WorkBinding.slotKey(aliasResolver: WorkKeyAliasResolver): BindingSlot? {
        val fileKey = fileIdentityKey ?: return null
        return BindingSlot(
            fileIdentityKey = fileKey,
            workKey = aliasResolver.resolve(workKey),
            unitKey = unitKey?.trim()?.takeIf { it.isNotEmpty() },
            partIndex = partIndex,
            role = role,
        )
    }

    /**
     * Merges [incoming] bindings into [existing] bindings.
     *
     * - Existing [BindingSource.MANUAL] bindings grant immunity to their file identity against all incoming
     *   [BindingSource.AUTO] bindings.
     * - Incoming [BindingSource.MANUAL] bindings supersede any existing [BindingSource.AUTO] bindings for the
     *   same file identity while allowing M:N manual bindings to coexist across distinct `(workKey, unitKey, partIndex, role)` slots.
     * - Incoming [BindingSource.AUTO] bindings update matching auto slots when `extractorVersion` is newer or
     *   equal with greater-or-equal confidence, and add new M:N auto slots for non-manual files.
     */
    fun merge(
        existing: List<WorkBinding>,
        incoming: List<WorkBinding>,
        aliases: List<WorkKeyAlias> = emptyList(),
        blacklistedGcids: Set<String> = emptySet(),
        fileSizesByFileId: Map<String, Long> = emptyMap(),
        minFileSizeBytes: Long = GcidGuard.DEFAULT_MIN_FILE_SIZE_BYTES,
    ): List<WorkBinding> {
        val resolver = WorkKeyAliasResolver(aliases)
        val result = LinkedHashMap<BindingSlot, WorkBinding>()
        val manualFileIdentities = HashSet<String>()

        fun sanitize(binding: WorkBinding): WorkBinding? {
            val size = binding.normalizedFallbackFileId?.let { fileSizesByFileId[it] }
            val cleaned = GcidGuard.sanitizeBinding(binding, size, blacklistedGcids, minFileSizeBytes) ?: return null
            val resolvedWorkKey = resolver.resolve(cleaned.workKey)
            return if (resolvedWorkKey == cleaned.workKey) cleaned else cleaned.copy(workKey = resolvedWorkKey)
        }

        // Seed existing bindings.
        for (raw in existing) {
            val binding = sanitize(raw) ?: continue
            val slot = binding.slotKey(resolver) ?: continue
            result[slot] = binding
            if (binding.source == BindingSource.MANUAL) {
                manualFileIdentities.add(slot.fileIdentityKey)
            }
        }

        // Apply incoming bindings.
        val incomingManualFiles = HashSet<String>()
        val sanitizedIncoming = incoming.mapNotNull { sanitize(it) }
        for (binding in sanitizedIncoming) {
            if (binding.source == BindingSource.MANUAL) {
                binding.fileIdentityKey?.let { incomingManualFiles.add(it) }
            }
        }

        // If a file receives manual bindings in this batch, clear its prior AUTO bindings first.
        if (incomingManualFiles.isNotEmpty()) {
            val iter = result.entries.iterator()
            while (iter.hasNext()) {
                val (slot, current) = iter.next()
                if (slot.fileIdentityKey in incomingManualFiles && current.source == BindingSource.AUTO) {
                    iter.remove()
                }
            }
            manualFileIdentities.addAll(incomingManualFiles)
        }

        for (binding in sanitizedIncoming) {
            val slot = binding.slotKey(resolver) ?: continue
            when (binding.source) {
                BindingSource.MANUAL -> {
                    result[slot] = binding
                }
                BindingSource.AUTO -> {
                    // Manual override immunity: AUTO re-extraction never touches manually-bound files.
                    if (slot.fileIdentityKey in manualFileIdentities) continue
                    val prev = result[slot]
                    if (prev == null) {
                        result[slot] = binding
                    } else if (prev.source == BindingSource.AUTO) {
                        val shouldReplace = binding.extractorVersion > prev.extractorVersion ||
                            (binding.extractorVersion == prev.extractorVersion && binding.confidence >= prev.confidence)
                        if (shouldReplace) {
                            result[slot] = binding
                        }
                    }
                }
            }
        }

        return result.values.toList()
    }
}
