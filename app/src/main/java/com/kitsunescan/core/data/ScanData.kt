package com.kitsunescan.core.data

import android.content.Context
import com.kitsunescan.core.imaging.PageThumbnailCache
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.feature.importing.ImportCoordinator
import com.kitsunescan.feature.importing.ExternalImportQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.core.designsystem.persistedDefaultFilter
import com.kitsunescan.engine.ai.BatchRestorationManager
import com.kitsunescan.engine.ai.EngineLifecycleEvent
import com.kitsunescan.engine.ai.LocalRestorationAdapter
import com.kitsunescan.engine.ai.RestorationCoordinator
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Process-wide data owner: startup recovery precedes exposing repositories. */
class ScanData private constructor(
    val assets: AssetStore,
    val documents: DocumentRepository,
    val importer: ImportCoordinator,
    val renderer: PageRenderer,
    val thumbnails: PageThumbnailCache,
    val restoration: RestorationCoordinator,
    val outputPreferences: OutputPreferences,
    val aiPreferences: LocalAiPreferences,
    val models: ModelRepository,
    val localEngine: LocalRestorationAdapter,
    val batch: BatchRestorationManager
) {
    companion object {
        private val lock = Mutex()
        @Volatile private var instance: ScanData? = null

        /** Returns the already-initialized [ScanData] without triggering cold database startup. */
        fun peek(): ScanData? = instance

        suspend fun get(context: Context): ScanData = lock.withLock {
            instance?.let { return@withLock it }
            val appContext = context.applicationContext
            val db = ScanDatabase.open(appContext)
            var localEngine: LocalRestorationAdapter? = null
            var thumbnails: PageThumbnailCache? = null
            try {
                val root = File(appContext.filesDir, "scan-data")
                val store = AssetStore(db, root)
                store.recover()
                val outputPreferences = OutputPreferences(appContext)
                val aiPreferences = LocalAiPreferences(appContext)
                val cache = PageThumbnailCache()
                appContext.registerComponentCallbacks(cache)
                thumbnails = cache
                val repository = DocumentRepository(db, outputPreferences::documentDefault).apply {
                    onPagesDeleted = cache::evictPages
                }
                val importer = ImportCoordinator(db, store, repository) { persistedDefaultFilter(appContext) }
                val managedExternal = withContext(Dispatchers.IO) {
                    ExternalImportQueue.managedDocumentIds(appContext.filesDir)
                }
                importer.recoverPending(managedExternal)
                val renderer = PageRenderer(store)
                lateinit var modelRepository: ModelRepository
                val engine = LocalRestorationAdapter(
                    context = appContext,
                    assets = store,
                    renderer = renderer,
                    snapshotResolver = { pageId, geometryRevisionId ->
                        repository.renderSnapshotForGeometry(pageId, geometryRevisionId)
                    },
                    modelResolver = { ref -> modelRepository.resolveDescriptor(ref) },
                    isAppInBackground = { com.kitsunescan.KitsuneScanApplication.isInBackground }
                )
                localEngine = engine
                modelRepository = ModelRepository(
                    db = db,
                    modelsDir = File(root, "models"),
                    onDefaultModelChanged = {
                        // Deferred automatically if single-page or batch inference is active, then flushed once idle.
                        runCatching { engine.onLifecycle(EngineLifecycleEvent.MODEL_SWITCHED) }
                    },
                    validator = { descriptor -> engine.validateModel(descriptor) }
                )
                modelRepository.recoverStaging()
                if (!aiPreferences.hasMigratedLegacyLocalImportHtp()) {
                    modelRepository.enableHtpForLegacyLocalImports()
                    aiPreferences.markLegacyLocalImportHtpMigrated()
                }
                val batchManager = BatchRestorationManager(
                    db = db,
                    documents = repository,
                    models = modelRepository,
                    aiPreferences = aiPreferences,
                    engine = engine
                )
                batchManager.recoverInterruptedJobs()
                ScanData(
                    assets = store,
                    documents = repository,
                    importer = importer,
                    renderer = renderer,
                    thumbnails = cache,
                    restoration = RestorationCoordinator(repository, renderer),
                    outputPreferences = outputPreferences,
                    aiPreferences = aiPreferences,
                    models = modelRepository,
                    localEngine = engine,
                    batch = batchManager
                ).also { instance = it }
            } catch (error: Throwable) {
                thumbnails?.let { runCatching { appContext.unregisterComponentCallbacks(it) } }
                runCatching { localEngine?.close() }
                db.close()
                throw error
            }
        }
    }
}
