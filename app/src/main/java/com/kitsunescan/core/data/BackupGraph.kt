package com.kitsunescan.core.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID

private const val DOCS = "SELECT id FROM documents WHERE draft=0"
private const val PAGES = "SELECT id FROM pages WHERE documentId IN ($DOCS)"
private const val GEOMETRY = "SELECT id FROM geometry WHERE pageId IN ($PAGES)"
private const val RESTORED = "FROM restorations WHERE geometryId IN ($GEOMETRY)"
private const val ASSETS = """SELECT sourceAssetId FROM pages WHERE id IN ($PAGES)
    UNION SELECT inputAssetId $RESTORED UNION SELECT outputAssetId $RESTORED
    UNION SELECT binaryReferenceAssetId $RESTORED UNION SELECT rgbReferenceAssetId $RESTORED"""

private class Table(val name: String, columns: String, val filter: String) {
    val fields = columns.split(" ")
}

// Version 1 has a fixed projection and dependency order. Never execute SQL or paths from a file.
private val tables = listOf(
    Table("documents", "id name createdAt modifiedAt draft", "draft=0"),
    Table("assets", "id kind state byteCount sha256 createdAt error", "id IN ($ASSETS)"),
    Table("pages", "id documentId position sourceAssetId pdfPageIndex", "id IN ($PAGES)"),
    Table("geometry", "id pageId width height transformJson physicalWidthMm physicalHeightMm physicalSource physicalMappingJson", "pageId IN ($PAGES)"),
    Table("restorations", "id geometryId inputAssetId outputAssetId modelId modelVersion modelSha256 configJson actualBackend width height aligned binaryReferenceAssetId whiteBackground rgbReferenceAssetId", "geometryId IN ($GEOMETRY)"),
    Table("masks", "id geometryId regionsJson strokesJson", "geometryId IN ($GEOMETRY)"),
    Table("adjustments", "id pageId parametersJson", "pageId IN ($PAGES)"),
    Table("edit_revisions", "id pageId geometryId restorationId maskId adjustmentId createdAt", "pageId IN ($PAGES)"),
    Table("page_heads", "pageId revisionId generation", "pageId IN ($PAGES)"),
    Table("edit_drafts", "pageId baseRevisionId baseGeneration workingRevisionId token generation updatedAt", "pageId IN ($PAGES)")
)

private const val MAX_ROW = 16 * 1024 * 1024

internal fun writeGraph(db: SupportSQLiteDatabase, file: File) {
    DataOutputStream(file.outputStream().buffered()).use { out ->
        for (table in tables) {
            val fields = table.fields.joinToString(",")
            db.query("SELECT $fields FROM ${table.name} WHERE ${table.filter} ORDER BY rowid").use { cursor ->
                while (cursor.moveToNext()) {
                    val row = JSONArray()
                    for (i in table.fields.indices) {
                        when (cursor.getType(i)) {
                            Cursor.FIELD_TYPE_NULL -> row.put(JSONObject.NULL)
                            Cursor.FIELD_TYPE_INTEGER -> row.put(cursor.getLong(i))
                            Cursor.FIELD_TYPE_FLOAT -> row.put(cursor.getDouble(i))
                            else -> row.put(cursor.getString(i))
                        }
                    }
                    val bytes = row.toString().toByteArray()
                    require(bytes.size <= MAX_ROW)
                    out.writeInt(bytes.size)
                    out.write(bytes)
                }
            }
            out.writeInt(0)
        }
    }
}

internal data class BackupAsset(val size: Long, val hash: String)

internal class BackupGraph(private val file: File) {
    val ids = mutableMapOf<String, String>()
    val documents = mutableSetOf<String>()
    val assets = linkedMapOf<String, BackupAsset>()
    val heads = mutableListOf<Pair<String, String>>()

    private fun rows(consume: (String, ContentValues) -> Unit) {
        DataInputStream(file.inputStream().buffered()).use { input ->
            for (table in tables) {
                while (true) {
                    val size = input.readInt()
                    if (size == 0) break
                    require(size in 1..MAX_ROW)
                    val row = JSONArray(String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8))
                    require(row.length() == table.fields.size)
                    val values = ContentValues()
                    table.fields.forEachIndexed { index, key ->
                        when (val value = row.get(index)) {
                            JSONObject.NULL -> values.putNull(key)
                            is String -> values.put(key, value)
                            is Number -> if (value is Double) values.put(key, value) else values.put(key, value.toLong())
                            else -> error("Invalid row")
                        }
                    }
                    consume(table.name, values)
                }
            }
            require(input.read() == -1)
        }
    }

    fun inspect() {
        val pages = mutableSetOf<String>()
        val revisions = mutableMapOf<String, String>()
        rows { table, row ->
            val id = row.getAsString("id").orEmpty()
            if (table != "page_heads" && table != "edit_drafts") {
                require(id.isNotEmpty() && ids.put(id, UUID.randomUUID().toString()) == null)
            }
            for (key in row.keySet()) {
                if (key.endsWith("Id") && key != "modelId" && row[key] != null) {
                    require(requireNotNull(row.getAsString(key)) in ids)
                }
            }
            when (table) {
                "documents" -> {
                    require(row.getAsInteger("draft") == 0 && !row.getAsString("name").isNullOrBlank())
                    documents.add(id)
                }
                "assets" -> {
                    require(UUID.fromString(id).toString() == id && row.getAsString("state") == "READY")
                    val asset = BackupAsset(requireNotNull(row.getAsLong("byteCount")), requireNotNull(row.getAsString("sha256")))
                    require(asset.size > 0 && asset.hash.length == 64)
                    assets[id] = asset
                }
                "pages" -> pages.add(id)
                "geometry", "restorations" -> require(requireNotNull(row.getAsInteger("width")) > 0 && requireNotNull(row.getAsInteger("height")) > 0)
                "edit_revisions" -> revisions[id] = requireNotNull(row.getAsString("pageId"))
                "page_heads" -> {
                    val page = requireNotNull(row.getAsString("pageId"))
                    val revision = requireNotNull(row.getAsString("revisionId"))
                    require(pages.remove(page) && revisions[revision] == page)
                    heads.add(ids.getValue(page) to ids.getValue(revision))
                }
            }
        }
        require(pages.isEmpty())
    }

    fun insert(db: SupportSQLiteDatabase) {
        rows { table, row ->
            for (key in row.keySet().toList()) {
                if (key == "id" || (key.endsWith("Id") && key != "modelId")) {
                    row.getAsString(key)?.let { row.put(key, ids.getValue(it)) }
                }
            }
            if (table == "edit_drafts") {
                // A restored backup has no live editor to release an unchanged draft.
                if (row.getAsString("workingRevisionId") == row.getAsString("baseRevisionId")) return@rows
                row.put("token", UUID.randomUUID().toString())
            }
            check(db.insert(table, SQLiteDatabase.CONFLICT_ABORT, row) != -1L)
        }
    }
}
