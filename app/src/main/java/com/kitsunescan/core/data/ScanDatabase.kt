package com.kitsunescan.core.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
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
    @Query("SELECT * FROM restorations WHERE id = :id") suspend fun restoration(id: String): RestorationRow?
    @Query("SELECT * FROM masks WHERE id = :id") suspend fun mask(id: String): MaskRow?
    @Query("SELECT * FROM adjustments WHERE id = :id") suspend fun adjustment(id: String): AdjustmentRow?
    @Query("SELECT * FROM edit_revisions WHERE id = :id") suspend fun revision(id: String): EditRevisionRow?
    @Query("SELECT * FROM page_heads WHERE pageId = :id") suspend fun head(id: String): PageHeadRow?
    @Query("SELECT * FROM edit_drafts WHERE pageId = :id") suspend fun draft(id: String): EditDraftRow?
    @Query("SELECT * FROM edit_drafts ORDER BY updatedAt DESC") fun observeDrafts(): Flow<List<EditDraftRow>>
    @Query("UPDATE edit_drafts SET workingRevisionId = :revision, generation = generation + 1, updatedAt = :now WHERE pageId = :page AND token = :token AND generation = :expected")
    suspend fun advanceDraft(page: String, token: String, expected: Long, revision: String, now: Long): Int
    @Query("DELETE FROM edit_drafts WHERE pageId = :page AND token = :token AND generation = :expected")
    suspend fun deleteDraft(page: String, token: String, expected: Long): Int
    @Query("UPDATE page_heads SET revisionId = :revision, generation = generation + 1 WHERE pageId = :page AND generation = :expected")
    suspend fun advanceHead(page: String, expected: Long, revision: String): Int
    @Query("UPDATE documents SET modifiedAt = :now WHERE id = :id") suspend fun touch(id: String, now: Long)
    @Query("UPDATE documents SET draft = 0, modifiedAt = :now WHERE id = :id")
    suspend fun finishDocument(id: String, now: Long): Int
}

@Database(entities = [
    AssetRow::class, DocumentRow::class, PageRow::class, GeometryRow::class,
    RestorationRow::class, MaskRow::class, AdjustmentRow::class,
    EditRevisionRow::class, PageHeadRow::class, EditDraftRow::class
], version = 1, exportSchema = true)
abstract class ScanDatabase : RoomDatabase() {
    internal abstract fun assets(): AssetDao
    internal abstract fun documents(): DocumentDao

    companion object {
        internal fun open(context: Context): ScanDatabase =
            Room.databaseBuilder(context.applicationContext, ScanDatabase::class.java, "kitsunescan.db")
                .build() // Never silently fall back to destructive migrations.
    }
}
