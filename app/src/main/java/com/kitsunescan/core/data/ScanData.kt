package com.kitsunescan.core.data

import android.content.Context
import com.kitsunescan.core.storage.AssetStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Process-wide data owner: startup recovery precedes exposing repositories. */
class ScanData private constructor(val assets: AssetStore, val documents: DocumentRepository) {
    companion object {
        private val lock = Mutex()
        private var instance: ScanData? = null

        suspend fun get(context: Context): ScanData = lock.withLock {
            instance?.let { return@withLock it }
            val db = ScanDatabase.open(context)
            try {
                val store = AssetStore(db, File(context.applicationContext.filesDir, "scan-data"))
                store.recover()
                ScanData(store, DocumentRepository(db)).also { instance = it }
            } catch (error: Throwable) {
                db.close()
                throw error
            }
        }
    }
}
