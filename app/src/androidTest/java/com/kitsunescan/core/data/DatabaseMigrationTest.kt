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
    @Test fun migrateV1WithoutLosingDocuments() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "migration-" + UUID.randomUUID() + ".db"
        val schema = instrumentation.context.assets.open("com.kitsunescan.core.data.ScanDatabase/1.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        try {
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
                sqlite.execSQL("INSERT INTO documents(id,name,createdAt,modifiedAt,draft) VALUES('old','Existing',1,1,1)")
                sqlite.version = 1
            }
            val db = Room.databaseBuilder(context, ScanDatabase::class.java, name)
                .addMigrations(ScanDatabase.MIGRATION_1_2, ScanDatabase.MIGRATION_2_3).build()
            try {
                assertEquals("Existing", db.documents().observeDocuments().first().single().name)
                assertTrue(db.imports().pending().isEmpty())
                assertTrue(db.models().all().isEmpty())
                assertEquals(3, db.openHelper.readableDatabase.version)
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun migrateV2ToV3PreservesDocumentsAndSupportsModelPackages() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "migration-v2-" + UUID.randomUUID() + ".db"
        val schema = instrumentation.context.assets.open("com.kitsunescan.core.data.ScanDatabase/2.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        try {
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
                sqlite.execSQL("INSERT INTO documents(id,name,createdAt,modifiedAt,draft) VALUES('v2doc','FromV2',2,2,0)")
                sqlite.version = 2
            }
            val db = Room.databaseBuilder(context, ScanDatabase::class.java, name)
                .addMigrations(ScanDatabase.MIGRATION_1_2, ScanDatabase.MIGRATION_2_3).build()
            try {
                assertEquals("FromV2", db.documents().observeDocuments().first().single().name)
                assertEquals(3, db.openHelper.readableDatabase.version)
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
}
