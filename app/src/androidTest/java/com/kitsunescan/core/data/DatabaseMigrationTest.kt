package com.kitsunescan.core.data

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DatabaseMigrationTest {
    private fun loadSchema(version: Int): JSONObject {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        return instrumentation.context.assets
            .open("com.kitsunescan.core.data.ScanDatabase/$version.json")
            .bufferedReader()
            .use { JSONObject(it.readText()).getJSONObject("database") }
    }

    private fun createDatabaseFromSchema(path: java.io.File, version: Int, seed: (SQLiteDatabase) -> Unit) {
        val schema = loadSchema(version)
        SQLiteDatabase.openOrCreateDatabase(path, null).use { sqlite ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                val table = e.getString("tableName")
                sqlite.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = e.optJSONArray("indices")
                if (indices != null) for (j in 0 until indices.length()) {
                    sqlite.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) sqlite.execSQL(setup.getString(i))
            seed(sqlite)
            sqlite.version = version
        }
    }

    @Test fun migrateV1WithoutLosingDocuments() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-" + UUID.randomUUID() + ".db"
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        try {
            createDatabaseFromSchema(path, 1) { sqlite ->
                sqlite.execSQL("INSERT INTO documents(id,name,createdAt,modifiedAt,draft) VALUES('old','Existing',1,1,1)")
            }
            val db = Room.databaseBuilder(context, ScanDatabase::class.java, name)
                .addMigrations(
                    ScanDatabase.MIGRATION_1_2,
                    ScanDatabase.MIGRATION_2_3,
                    ScanDatabase.MIGRATION_3_4,
                    ScanDatabase.MIGRATION_4_5, ScanDatabase.MIGRATION_5_6
                ).build()
            try {
                assertEquals("Existing", db.documents().observeDocuments().first().single().name)
                assertTrue(db.imports().pending().isEmpty())
                assertTrue(db.models().all().isEmpty())
                assertTrue(db.jobs().activeJobs().isEmpty())
                assertEquals(6, db.openHelper.readableDatabase.version)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun migrateV2ToV5PreservesDocumentsAndSupportsModelPackages() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-v2-" + UUID.randomUUID() + ".db"
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        try {
            createDatabaseFromSchema(path, 2) { sqlite ->
                sqlite.execSQL("INSERT INTO documents(id,name,createdAt,modifiedAt,draft) VALUES('v2doc','FromV2',2,2,0)")
            }
            val db = Room.databaseBuilder(context, ScanDatabase::class.java, name)
                .addMigrations(
                    ScanDatabase.MIGRATION_1_2,
                    ScanDatabase.MIGRATION_2_3,
                    ScanDatabase.MIGRATION_3_4,
                    ScanDatabase.MIGRATION_4_5, ScanDatabase.MIGRATION_5_6
                ).build()
            try {
                assertEquals("FromV2", db.documents().observeDocuments().first().single().name)
                assertEquals(6, db.openHelper.readableDatabase.version)
                val model = ModelPackageRow(
                    id = "m1",
                    displayName = "STRnet2",
                    version = "1",
                    sha256 = "a".repeat(64),
                    fileName = "m1.onnx",
                    byteCount = 1024L,
                    tile = 256,
                    isDefault = true,
                    installedAt = 10L
                )
                db.models().insert(model)
                assertEquals(model, db.models().defaultModel())
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun migrateV3ToV5PreservesModelsAndSupportsBatchJobs() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-v3-" + UUID.randomUUID() + ".db"
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        try {
            createDatabaseFromSchema(path, 3) { sqlite ->
                sqlite.execSQL("INSERT INTO documents(id,name,createdAt,modifiedAt,draft) VALUES('v3doc','FromV3',3,3,0)")
                sqlite.execSQL(
                    "INSERT INTO model_packages(id,displayName,version,sha256,fileName,byteCount,tile,format,precision,source,licenseSummary,supportsHtp,isDefault,installedAt) " +
                        "VALUES('m3','STRnet2','1','${"b".repeat(64)}','m3.onnx',2048,256,'ONNX','FP32','LOCAL_IMPORT','USER_IMPORTED_UNVERIFIED',0,1,30)"
                )
            }
            val db = Room.databaseBuilder(context, ScanDatabase::class.java, name)
                .addMigrations(
                    ScanDatabase.MIGRATION_1_2,
                    ScanDatabase.MIGRATION_2_3,
                    ScanDatabase.MIGRATION_3_4,
                    ScanDatabase.MIGRATION_4_5, ScanDatabase.MIGRATION_5_6
                ).build()
            try {
                assertEquals(6, db.openHelper.readableDatabase.version)
                assertEquals("FromV3", db.documents().observeDocuments().first().single().name)
                assertEquals("m3", db.models().defaultModel()?.id)

                val job = ProcessingJobRow(
                    id = "job-1",
                    documentId = "v3doc",
                    documentName = "FromV3",
                    modelId = "m3",
                    modelName = "STRnet2",
                    modelVersion = "1",
                    modelSha256 = "b".repeat(64),
                    backend = "AUTO",
                    serializedParameters = "{}",
                    status = BatchJobStatus.QUEUED,
                    totalItems = 1,
                    completedItems = 0,
                    failedItems = 0,
                    createdAt = 100L,
                    updatedAt = 100L
                )
                val item = ProcessingJobItemRow(
                    id = "item-1",
                    jobId = "job-1",
                    pageId = "page-1",
                    position = 0,
                    pageNumber = 1,
                    expectedHeadRevisionId = "rev-1",
                    expectedHeadGeneration = 0L,
                    expectedGeometryId = "geo-1",
                    status = BatchItemStatus.PENDING,
                    updatedAt = 100L
                )
                db.jobs().insertJob(job)
                db.jobs().insertItems(listOf(item))
                assertEquals(1, db.jobs().items("job-1").size)
                assertEquals(1, db.jobs().deleteJob("job-1"))
                assertTrue(db.jobs().items("job-1").isEmpty())
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun migrateV4KeepsLegacyRestorationAndRectangles() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-v4-" + UUID.randomUUID() + ".db"
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        try {
            val regions = "[[0.25,0.25,0.75,0.75]]"
            createDatabaseFromSchema(path, 4) { sqlite ->
                sqlite.execSQL("INSERT INTO assets(id,kind,state,createdAt) VALUES('img','IMAGE','READY',1)")
                sqlite.execSQL("INSERT INTO assets(id,kind,state,createdAt) VALUES('result','RESTORATION','READY',1)")
                sqlite.execSQL("INSERT INTO documents VALUES('doc','Legacy',1,1,0)")
                sqlite.execSQL("INSERT INTO pages(id,documentId,position,sourceAssetId) VALUES('page','doc',0,'img')")
                sqlite.execSQL("INSERT INTO geometry(id,pageId,width,height,transformJson,physicalSource) VALUES('geo','page',50,80,'{}','UNKNOWN')")
                sqlite.execSQL("INSERT INTO restorations VALUES('ai','geo','img','result','m','1','hash','{}','CPU',50,80,1)")
                sqlite.execSQL("INSERT INTO masks VALUES('rectangles','geo',?)", arrayOf(regions))
            }
            val db = Room.databaseBuilder(context, ScanDatabase::class.java, name)
                .addMigrations(ScanDatabase.MIGRATION_4_5, ScanDatabase.MIGRATION_5_6).build()
            try {
                val result = checkNotNull(db.documents().restoration("ai"))
                assertEquals("result", result.outputAssetId)
                assertNull(result.binaryReferenceAssetId)
                assertNull(result.whiteBackground)
                assertNull(result.rgbReferenceAssetId)
                val mask = checkNotNull(db.documents().mask("rectangles"))
                assertEquals(regions, mask.regionsJson)
                assertNull(mask.strokesJson)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun migrateV5PreservesBinaryReferenceAndExactMask() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "migration-v5-" + UUID.randomUUID() + ".db"
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        try {
            val regions = "[[0.250000000001,0.25,0.75,0.75]]"
            createDatabaseFromSchema(path, 5) { sqlite ->
                sqlite.execSQL("INSERT INTO assets(id,kind,state,createdAt) VALUES('img','IMAGE','READY',1)")
                sqlite.execSQL("INSERT INTO assets(id,kind,state,createdAt) VALUES('result','RESTORATION','READY',1)")
                sqlite.execSQL("INSERT INTO documents VALUES('doc','Legacy',1,1,0)")
                sqlite.execSQL("INSERT INTO pages(id,documentId,position,sourceAssetId) VALUES('page','doc',0,'img')")
                sqlite.execSQL("INSERT INTO geometry(id,pageId,width,height,transformJson,physicalSource) VALUES('geo','page',50,80,'{}','UNKNOWN')")
                sqlite.execSQL("INSERT INTO assets(id,kind,state,createdAt) VALUES('kbr','BINARY_REFERENCE','READY',1)")
                sqlite.execSQL("INSERT INTO restorations VALUES('ai','geo','img','result','m','1','hash','{}','CPU',50,80,1,'kbr',241)")
                sqlite.execSQL("INSERT INTO masks VALUES('rectangles','geo',?,NULL)", arrayOf(regions))
            }
            val db = Room.databaseBuilder(context, ScanDatabase::class.java, name)
                .addMigrations(ScanDatabase.MIGRATION_5_6).build()
            try {
                val result = checkNotNull(db.documents().restoration("ai"))
                assertEquals("result", result.outputAssetId)
                assertEquals("kbr", result.binaryReferenceAssetId)
                assertEquals(241, result.whiteBackground)
                assertNull(result.rgbReferenceAssetId)
                val mask = checkNotNull(db.documents().mask("rectangles"))
                assertEquals(regions, mask.regionsJson)
                assertNull(mask.strokesJson)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

}
