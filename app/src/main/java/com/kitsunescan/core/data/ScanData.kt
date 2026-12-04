package com.kitsunescan.core.data

import android.content.Context
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.feature.importing.ImportCoordinator
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.core.designsystem.persistedDefaultFilter
import com.kitsunescan.engine.ai.RestorationCoordinator
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Process-wide data owner: startup recovery precedes exposing repositories. */
class ScanData private constructor(val assets: AssetStore, val documents: DocumentRepository, val importer: ImportCoordinator, val renderer: PageRenderer, val restoration: RestorationCoordinator, val outputPreferences: OutputPreferences) {
    companion object {
        private val lock = Mutex()
        private var instance: ScanData? = null

        suspend fun get(context: Context): ScanData = lock.withLock {
            instance?.let { return@withLock it }
            val db = ScanDatabase.open(context)
            try {
                val store = AssetStore(db, File(context.applicationContext.filesDir, "scan-data"))
                store.recover()
                val outputPreferences = OutputPreferences(context)
                val repository = DocumentRepository(db, outputPreferences::documentDefault)
                val importer = ImportCoordinator(db, store, repository) { persistedDefaultFilter(context.applicationContext) }
                importer.recoverPending()
                val renderer = PageRenderer(store)
                ScanData(store, repository, importer, renderer, RestorationCoordinator(repository, renderer), outputPreferences).also { instance = it }
            } catch (error: Throwable) {
                db.close()
                throw error
            }
        }
    }
}
