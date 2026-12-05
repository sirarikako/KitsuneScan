package com.kitsunescan.core.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
internal interface AssetDao {
    @Insert suspend fun insert(row: AssetRow)
    @Query("SELECT * FROM assets WHERE id = :id") suspend fun get(id: String): AssetRow?
    @Query("SELECT * FROM assets WHERE state IN ('WRITING','PREPARED','READY') ORDER BY createdAt")
    suspend fun recoverable(): List<AssetRow>
    @Query("UPDATE assets SET state = 'PREPARED', byteCount = :size, sha256 = :hash WHERE id = :id AND state = 'WRITING'")
    suspend fun prepare(id: String, size: Long, hash: String): Int
    @Query("UPDATE assets SET state = 'READY', error = NULL WHERE id = :id AND state = 'PREPARED'")
    suspend fun ready(id: String): Int
    @Query("UPDATE assets SET state = 'BROKEN', error = :reason WHERE id = :id AND state IN ('WRITING','PREPARED','READY')")
    suspend fun broken(id: String, reason: String): Int
}

@Dao
internal interface ImportDao {
    @Insert suspend fun insert(row: PendingImportRow)
    @Query("SELECT * FROM pending_imports WHERE error IS NULL ORDER BY createdAt, assetId")
    suspend fun pending(): List<PendingImportRow>
    @Query("SELECT * FROM pending_imports WHERE assetId = :id")
    suspend fun get(id: String): PendingImportRow?
    @Query("UPDATE pending_imports SET error = :message WHERE assetId = :id")
    suspend fun fail(id: String, message: String)
    @Query("DELETE FROM pending_imports WHERE assetId = :id")
    suspend fun complete(id: String): Int
    @Query("DELETE FROM pending_imports WHERE documentId = :documentId")
    suspend fun deleteForDocument(documentId: String)
    @Query("SELECT * FROM pending_imports ORDER BY createdAt, assetId")
    fun observe(): Flow<List<PendingImportRow>>
}

data class RecoverableDraft(
    val pageId: String, val documentId: String, val name: String, val position: Int, val updatedAt: Long
)

@Dao
internal interface DocumentDao {
    @Insert suspend fun insertDocument(row: DocumentRow)
    @Insert suspend fun insertPage(row: PageRow)
    @Insert suspend fun insertGeometry(row: GeometryRow)
    @Insert suspend fun insertRestoration(row: RestorationRow)
    @Insert suspend fun insertMask(row: MaskRow)
    @Insert suspend fun insertAdjustment(row: AdjustmentRow)
    @Insert suspend fun insertRevision(row: EditRevisionRow)
    @Insert suspend fun insertHead(row: PageHeadRow)
    @Insert suspend fun insertDraft(row: EditDraftRow)
    @Query("SELECT * FROM documents ORDER BY modifiedAt DESC, id")
    fun observeDocuments(): Flow<List<DocumentRow>>
    @Query("SELECT * FROM pages WHERE documentId = :documentId ORDER BY position")
    fun observePages(documentId: String): Flow<List<PageRow>>
    @Query("SELECT * FROM documents WHERE id = :id") suspend fun document(id: String): DocumentRow?
    @Query("SELECT * FROM pages WHERE id = :id") suspend fun page(id: String): PageRow?
    @Query("SELECT COALESCE(MAX(position), -1) + 1 FROM pages WHERE documentId = :documentId")
    suspend fun nextPosition(documentId: String): Int
    @Query("SELECT * FROM geometry WHERE id = :id") suspend fun geometry(id: String): GeometryRow?
    @Query("SELECT * FROM geometry WHERE pageId = :pageId AND transformJson = :identity LIMIT 1")
    suspend fun initialGeometry(pageId: String, identity: String = "{\"type\":\"identity\"}"): GeometryRow?
    @Query("SELECT * FROM restorations WHERE id = :id") suspend fun restoration(id: String): RestorationRow?
    @Query("SELECT * FROM masks WHERE id = :id") suspend fun mask(id: String): MaskRow?
    @Query("SELECT * FROM adjustments WHERE id = :id") suspend fun adjustment(id: String): AdjustmentRow?
    @Query("SELECT * FROM edit_revisions WHERE id = :id") suspend fun revision(id: String): EditRevisionRow?
    @Query("SELECT * FROM page_heads WHERE pageId = :id") suspend fun head(id: String): PageHeadRow?
    @Query("SELECT * FROM page_heads WHERE pageId = :id") fun observeHead(id: String): Flow<PageHeadRow?>
    @Query("SELECT * FROM edit_drafts WHERE pageId = :id") suspend fun draft(id: String): EditDraftRow?
    @Query("SELECT * FROM edit_drafts ORDER BY updatedAt DESC") fun observeDrafts(): Flow<List<EditDraftRow>>
    @Query("""SELECT d.pageId, p.documentId, doc.name, p.position, d.updatedAt
        FROM edit_drafts d JOIN pages p ON d.pageId = p.id JOIN documents doc ON p.documentId = doc.id
        WHERE d.workingRevisionId != d.baseRevisionId ORDER BY d.updatedAt DESC""")
    fun observeRecoverableDrafts(): Flow<List<RecoverableDraft>>
    @Query("UPDATE edit_drafts SET workingRevisionId = :revision, generation = generation + 1, updatedAt = :now WHERE pageId = :page AND token = :token AND generation = :expected")
    suspend fun advanceDraft(page: String, token: String, expected: Long, revision: String, now: Long): Int
    @Query("DELETE FROM edit_drafts WHERE pageId = :page AND token = :token AND generation = :expected")
    suspend fun deleteDraft(page: String, token: String, expected: Long): Int
    @Query("UPDATE page_heads SET revisionId = :revision, generation = generation + 1 WHERE pageId = :page AND generation = :expected")
    suspend fun advanceHead(page: String, expected: Long, revision: String): Int
    @Query("UPDATE documents SET modifiedAt = :now WHERE id = :id") suspend fun touch(id: String, now: Long)
    @Query("UPDATE documents SET name = :name, modifiedAt = :now WHERE id = :id")
    suspend fun rename(id: String, name: String, now: Long): Int
    @Query("SELECT COUNT(*) FROM pages WHERE documentId = :id")
    suspend fun countPages(id: String): Int
    @Query("SELECT * FROM pages WHERE documentId = :id ORDER BY position")
    suspend fun pages(id: String): List<PageRow>
    @Query("UPDATE pages SET position = :position WHERE id = :id")
    suspend fun setPosition(id: String, position: Int)
    @Query("DELETE FROM edit_drafts WHERE pageId = :pageId") suspend fun removeDraft(pageId: String)
    @Query("DELETE FROM page_heads WHERE pageId = :pageId") suspend fun removeHead(pageId: String)
    @Query("DELETE FROM edit_revisions WHERE pageId = :pageId") suspend fun removeRevisions(pageId: String)
    @Query("DELETE FROM masks WHERE geometryId IN (SELECT id FROM geometry WHERE pageId = :pageId)") suspend fun removeMasks(pageId: String)
    @Query("DELETE FROM restorations WHERE geometryId IN (SELECT id FROM geometry WHERE pageId = :pageId)") suspend fun removeRestorations(pageId: String)
    @Query("DELETE FROM adjustments WHERE pageId = :pageId") suspend fun removeAdjustments(pageId: String)
    @Query("DELETE FROM geometry WHERE pageId = :pageId") suspend fun removeGeometry(pageId: String)
    @Query("DELETE FROM pages WHERE id = :pageId") suspend fun removePage(pageId: String): Int
    @Query("DELETE FROM documents WHERE id = :documentId") suspend fun removeDocument(documentId: String): Int
    @Query("UPDATE documents SET draft = 0, modifiedAt = :now WHERE id = :id")
    suspend fun finishDocument(id: String, now: Long): Int
}

@Dao
internal interface ModelPackageDao {
    @Insert suspend fun insert(row: ModelPackageRow)
    @Query("SELECT * FROM model_packages ORDER BY isDefault DESC, installedAt DESC, id")
    fun observeAll(): Flow<List<ModelPackageRow>>
    @Query("SELECT * FROM model_packages ORDER BY isDefault DESC, installedAt DESC, id")
    suspend fun all(): List<ModelPackageRow>
    @Query("SELECT * FROM model_packages WHERE id = :id")
    suspend fun get(id: String): ModelPackageRow?
    @Query("SELECT * FROM model_packages WHERE sha256 = :sha256 ORDER BY isDefault DESC, installedAt DESC LIMIT 1")
    suspend fun bySha256(sha256: String): ModelPackageRow?
    @Query("SELECT * FROM model_packages WHERE sha256 = :sha256 AND tile = :tile LIMIT 1")
    suspend fun bySha256AndTile(sha256: String, tile: Int): ModelPackageRow?
    @Query("SELECT * FROM model_packages WHERE isDefault = 1 LIMIT 1")
    suspend fun defaultModel(): ModelPackageRow?
    @Query("UPDATE model_packages SET isDefault = 0 WHERE isDefault = 1")
    suspend fun clearDefault()
    @Query("UPDATE model_packages SET isDefault = 1 WHERE id = :id")
    suspend fun markDefault(id: String): Int
    @Query("DELETE FROM model_packages WHERE id = :id")
    suspend fun delete(id: String): Int
}

@Database(entities = [
    AssetRow::class, DocumentRow::class, PageRow::class, GeometryRow::class,
    RestorationRow::class, MaskRow::class, AdjustmentRow::class,
    EditRevisionRow::class, PageHeadRow::class, EditDraftRow::class, PendingImportRow::class,
    ModelPackageRow::class
], version = 3, exportSchema = true)
abstract class ScanDatabase : RoomDatabase() {
    internal abstract fun assets(): AssetDao
    internal abstract fun documents(): DocumentDao
    internal abstract fun imports(): ImportDao
    internal abstract fun models(): ModelPackageDao

    companion object {
        internal val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `pending_imports` (`assetId` TEXT NOT NULL, `documentId` TEXT NOT NULL, `dpi` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `error` TEXT, PRIMARY KEY(`assetId`), FOREIGN KEY(`assetId`) REFERENCES `assets`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION, FOREIGN KEY(`documentId`) REFERENCES `documents`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_pending_imports_documentId` ON `pending_imports` (`documentId`)")
            }
        }
        internal val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `model_packages` (`id` TEXT NOT NULL, `displayName` TEXT NOT NULL, `version` TEXT NOT NULL, `sha256` TEXT NOT NULL, `fileName` TEXT NOT NULL, `byteCount` INTEGER NOT NULL, `tile` INTEGER NOT NULL, `format` TEXT NOT NULL, `precision` TEXT NOT NULL, `source` TEXT NOT NULL, `licenseSummary` TEXT NOT NULL, `supportsHtp` INTEGER NOT NULL, `isDefault` INTEGER NOT NULL, `installedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_model_packages_sha256_tile` ON `model_packages` (`sha256`, `tile`)"
                )
            }
        }
        internal fun open(context: Context): ScanDatabase =
            Room.databaseBuilder(context.applicationContext, ScanDatabase::class.java, "kitsunescan.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build() // Never silently fall back to destructive migrations.
    }
}
