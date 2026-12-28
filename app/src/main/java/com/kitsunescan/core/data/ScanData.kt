package com.kitsunescan.core.data

import android.content.Context
import com.kitsunescan.core.storage.AssetStore
import com.kitsunescan.core.storage.ThumbnailStore
import com.kitsunescan.feature.importing.ImportCoordinator
import com.kitsunescan.feature.importing.ExternalImportQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.kitsunescan.engine.renderer.PageRenderer
import com.kitsunescan.engine.ai.BatchRestorationManager
import com.kitsunescan.engine.ai.EngineLifecycleEvent
import com.kitsunescan.engine.ai.LocalRestorationAdapter
import com.kitsunescan.engine.ai.RestorationCoordinator
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Process-wide data owner: startup recovery precedes exposing repositories. */
class ScanData private constructor(
    internal val database: ScanDatabase,
    val assets: AssetStore,
    val documents: DocumentRepository,
    val importer: ImportCoordinator,
    val renderer: PageRenderer,
    internal val thumbnails: ThumbnailCoordinator,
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
            try {
                val root = File(appContext.filesDir, "scan-data")
                withContext(Dispatchers.IO) {
                    File(root, "backup-work").deleteRecursively()
                    val now = System.currentTimeMillis()
                    val age = android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
                    runCatching { recoverStorageTemps(appContext.cacheDir, now - age, now) }
                    Unit
                }
                val store = AssetStore(db, root)
                store.recover()
                val outputPreferences = OutputPreferences(appContext)
                val aiPreferences = LocalAiPreferences(appContext)
                val repository = DocumentRepository(db, outputPreferences::documentDefault)
                val importer = ImportCoordinator(db, store, repository)
                val managedExternal = withContext(Dispatchers.IO) {
                    ExternalImportQueue.managedDocumentIds(appContext.filesDir)
                }
                importer.recoverPending(managedExternal)
                try {
                    db.documents().releaseUnchangedDrafts()
                    val managedJournals = withContext(Dispatchers.IO) {
                        ExternalImportQueue.managedDocumentIds(appContext.filesDir, requireListing = true)
                    }
                    importer.retireOldFailures(managedJournals)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Retry at the next cold start, including when journals cannot be listed.
                }
                val renderer = PageRenderer(store)
                val thumbnailStore = ThumbnailStore(File(root, "thumbnails"))
                val thumbnails = ThumbnailCoordinator(
                    store = thumbnailStore,
                    documents = repository,
                    renderer = renderer,
                    maintenanceState = SharedPrefsThumbnailMaintenanceState(appContext)
                )
                repository.thumbnailLifecycle = thumbnails
                thumbnails.scheduleMaintenance()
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
                val garbage = AssetGarbageCollector(db, store) {
                    ExternalImportQueue.managedDocumentIds(appContext.filesDir, requireListing = true)
                        .flatMap { importer.externalAssetIds(it) }.toSet()
                }
                garbage.markAtStartup()
                repository.requestAssetCleanup = garbage::schedule
                garbage.schedule()
                garbage.scheduleLegacyCompaction(repository, File(root, "legacy-revisions-v1.done"))
                ScanData(
                    database = db,
                    assets = store,
                    documents = repository,
                    importer = importer,
                    renderer = renderer,
                    thumbnails = thumbnails,
                    restoration = RestorationCoordinator(repository, renderer),
                    outputPreferences = outputPreferences,
                    aiPreferences = aiPreferences,
                    models = modelRepository,
                    localEngine = engine,
                    batch = batchManager
                ).also { instance = it }
            } catch (error: Throwable) {
                runCatching { localEngine?.close() }
                db.close()
                throw error
            }
        }
    }
}
