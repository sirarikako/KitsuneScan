package com.kitsunescan.core.data

import androidx.room.withTransaction
import com.kitsunescan.core.storage.AssetStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// A full backup reads immutable files after its database snapshot transaction has ended.
internal val assetExportLock = Mutex()

internal class AssetGarbageCollector(
    private val db: ScanDatabase,
    private val store: AssetStore,
    private val protectedImports: () -> Set<String>
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun markAtStartup() {
        db.withTransaction {
            db.assets().pruneUnusedRestorations(null)
            db.assets().markLegacyOrphans()
        }
    }

    fun schedule() {
        scope.launch {
            try {
                drain()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Defer to the next deletion or startup. Never fail an already committed edit.
            }
        }
    }

    suspend fun drain() {
        val pending = db.assets().pendingGarbage()
        if (pending.isEmpty()) return
        // A live share journal uses deterministic asset IDs to suppress replay of deleted pages.
        val protected = protectedImports()
        for (id in pending) {
            if (id in protected) continue
            try {
                assetExportLock.withLock { store.collectGarbage(id) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // One inaccessible file must not block independent deletions.
            }
        }
    }
}
