package com.example.navigation

/**
 * Pure-Kotlin LRU pool of per-state routing engine instances (at most [maxOpenEngines] open at once).
 *
 * Keyed by normalized state/region code (e.g. `"or"`, `"wa"`, `"ca-north"`).
 * - Evicts and closes the least recently used instance before opening a new one when at capacity.
 * - Closes and recreates entries whenever [packsChangedTick] changes or the state's [packVersion]
 *   signature changes.
 *
 * Callers must hold the routing mutex around pool access and native calls so native Valhalla
 * operations are never concurrent.
 */
class ValhallaEnginePool<T : Any>(
    private val maxOpenEngines: Int = DEFAULT_MAX_OPEN,
    private val closeEngine: (T) -> Unit
) {
    init {
        require(maxOpenEngines >= 1) { "maxOpenEngines must be >= 1" }
    }

    private data class PoolEntry<T>(
        val stateCode: String,
        val engine: T,
        val packsTick: Long,
        val packVersion: String
    )

    // Access-ordered LinkedHashMap: first entry in iteration order is always the least recently used.
    private val entries = LinkedHashMap<String, PoolEntry<T>>(maxOpenEngines + 1, 0.75f, true)

    fun getOrCreate(
        stateCode: String,
        packsChangedTick: Long,
        packVersion: String,
        factory: () -> T?
    ): T? {
        val code = stateCode.trim().lowercase()
        if (code.isEmpty()) return null

        // Invalidate any cached engines opened under an earlier packsChangedTick.
        val staleTickKeys = entries.values
            .filter { it.packsTick != packsChangedTick }
            .map { it.stateCode }
        for (staleKey in staleTickKeys) {
            entries.remove(staleKey)?.let { safeClose(it.engine) }
        }

        val existing = entries[code]
        if (existing != null) {
            if (existing.packVersion == packVersion) {
                return existing.engine
            }
            entries.remove(code)?.let { safeClose(it.engine) }
        }

        // Evict & close LRU instance(s) BEFORE opening a new native engine so open count stays <= maxOpenEngines.
        while (entries.size >= maxOpenEngines && entries.isNotEmpty()) {
            val lruKey = entries.entries.first().key
            entries.remove(lruKey)?.let { safeClose(it.engine) }
        }

        val created = factory() ?: return null
        entries[code] = PoolEntry(
            stateCode = code,
            engine = created,
            packsTick = packsChangedTick,
            packVersion = packVersion
        )
        return created
    }

    fun isOpen(stateCode: String): Boolean = entries.containsKey(stateCode.trim().lowercase())

    fun openStateCodes(): List<String> = entries.keys.toList()

    fun size(): Int = entries.size

    fun evict(stateCode: String) {
        val code = stateCode.trim().lowercase()
        entries.remove(code)?.let { safeClose(it.engine) }
    }

    /**
     * R2: Closes every secondary engine in the pool while preserving [keepStateCode]
     * (or the most recently used engine if [keepStateCode] is null/not open).
     */
    fun evictExcept(keepStateCode: String? = null): List<String> {
        if (entries.size <= 1) return emptyList()
        val normalizedKeep = keepStateCode?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && entries.containsKey(it) }
            ?: entries.keys.lastOrNull()
            ?: return emptyList()
        val toEvict = entries.keys.filter { it != normalizedKeep }
        val closed = mutableListOf<String>()
        for (key in toEvict) {
            entries.remove(key)?.let {
                safeClose(it.engine)
                closed.add(key)
            }
        }
        return closed
    }

    fun closeAll() {
        val snapshot = entries.values.toList()
        entries.clear()
        for (entry in snapshot) {
            safeClose(entry.engine)
        }
    }

    private fun safeClose(engine: T) {
        runCatching { closeEngine(engine) }
    }

    companion object {
        const val DEFAULT_MAX_OPEN = 2
    }
}
