package com.kitsunescan.core.data

import android.content.Context
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.feature.importing.ImportCoordinator
import com.kitsunescan.engine.renderer.PageRenderer
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Process-wide data owner: startup recovery precedes exposing repositories. */
class ScanData private constructor(val assets: AssetStore, val documents: DocumentRepository, val importer: ImportCoordinator, val renderer: PageRenderer) {
    companion object {
        private val lock = Mutex()
        private var instance: ScanData? = null

        suspend fun get(context: Context): ScanData = lock.withLock {
            instance?.let { return@withLock it }
            val db = ScanDatabase.open(context)
            try {
                val store = AssetStore(db, File(context.applicationContext.filesDir, "scan-data"))
                store.recover()
                val repository = DocumentRepository(db)
                val importer = ImportCoordinator(db, store, repository)
                importer.recoverPending()
                ScanData(store, repository, importer, PageRenderer(store)).also { instance = it }
            } catch (error: Throwable) {
                db.close()
                throw error
            }
        }
    }
}
