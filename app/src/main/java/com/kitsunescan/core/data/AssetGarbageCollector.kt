package com.kitsunescan.core.data

import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import com.kitsunescan.core.storage.AssetStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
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
        try {
            db.withTransaction {
                db.assets().abandonInterruptedRestores()
                db.assets().pruneUnusedRestorations(null)
                db.assets().markLegacyOrphans()
            }
        } catch (_: SQLiteException) {
            // A failed sweep (e.g. disk full) rolls back. Retry only at the next cold start.
        }
    }

    // One process-wide worker. Keep at most one follow-up pass while a backup blocks unlink.
    private val requests by lazy {
        val queue = Channel<Unit>(Channel.CONFLATED)
        scope.launch {
            for (request in queue) try {
                drain()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Defer to the next deletion or startup. Never fail an already committed edit.
            }
        }
        queue
    }

    fun scheduleLegacyCompaction(repository: DocumentRepository, marker: java.io.File) {
        scope.launch {
            try {
                repository.compactLegacyHistory(marker)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed query or marker write leaves the pass eligible for retry.
            }
        }
    }

    fun schedule() {
        requests.trySend(Unit)
    }

    suspend fun drain() {
        val pending = db.assets().pendingGarbage()
        if (pending.isEmpty()) return
        // A live share journal uses deterministic asset IDs to suppress replay of deleted pages.
        val protectedIds = protectedImports()
        for (id in pending) {
            if (id in protectedIds) continue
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
