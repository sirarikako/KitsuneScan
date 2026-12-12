package com.kitsunescan.feature.output

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Journal the one pending row so process death can be recovered before another save. */
internal class GalleryWriter(context: Context) {
    private val resolver = context.contentResolver
    private val journal = context.getSharedPreferences("gallery_output", Context.MODE_PRIVATE)
    private val images = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val path = "${Environment.DIRECTORY_PICTURES}/KitsuneScan"
    private val includePending = Bundle().apply {
        putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
    }

    data class Interrupted(val saved: Int, val total: Int)

    suspend fun recover(): Interrupted? = writerLock.withLock { recoverLocked() }

    private fun recoverLocked(): Interrupted? {
        val total = journal.getInt("total", 0)
        if (total == 0) return null
        var saved = journal.getInt("saved", 0)
        val recorded = journal.getString("uri", null)?.let(Uri::parse)
        val pendingName = journal.getString("pending", null)
        if (recorded != null) {
            checkNotNull(resolver.query(recorded, arrayOf(Media.IS_PENDING), includePending, null)).use { cursor ->
                if (cursor.moveToFirst()) {
                    if (cursor.getInt(0) == 0) saved++ else resolver.delete(recorded, null, null)
                }
            }
        } else if (pendingName != null) {
            val query = Bundle(includePending).apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                    "${Media.DISPLAY_NAME} = ? AND ${Media.RELATIVE_PATH} = ?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(pendingName, "$path/"))
            }
            checkNotNull(resolver.query(images, arrayOf(Media._ID), query, null)).use { cursor ->
                while (cursor.moveToNext()) {
                    val uri = ContentUris.withAppendedId(images, cursor.getLong(0))
                    resolver.delete(uri, null, null)
                }
            }
        }
        check(journal.edit().clear().commit())
        return Interrupted(saved, total)
    }

    suspend fun save(total: Int, write: suspend (GalleryBatch) -> Unit) = writerLock.withLock {
        recoverLocked()
        check(journal.edit().putInt("total", total).putInt("saved", 0).commit())
        val batch = GalleryBatch()
        try {
            write(batch)
        } finally {
            // Keep the journal if a provider failure prevented the pending row from being removed.
            if (journal.getString("pending", null) == null) check(journal.edit().clear().commit())
        }
    }

    inner class GalleryBatch {
        suspend fun publish(filename: String, onPublished: () -> Unit = {}, write: suspend (OutputStream) -> Unit) {
            currentCoroutineContext().ensureActive()
            val marker = "KitsuneScan-pending-${UUID.randomUUID()}.png"
            check(journal.edit().putString("pending", marker).commit())
            var uri: Uri? = null
            var published = false
            try {
                val item = checkNotNull(resolver.insert(images, ContentValues().apply {
                    put(Media.DISPLAY_NAME, marker)
                    put(Media.MIME_TYPE, "image/png")
                    put(Media.RELATIVE_PATH, path)
                    put(Media.IS_PENDING, 1)
                }))
                uri = item
                check(journal.edit().putString("uri", item.toString()).commit())
                checkNotNull(resolver.openOutputStream(item, "w")).use { write(it) }
                currentCoroutineContext().ensureActive()
                check(resolver.update(item, ContentValues().apply {
                    put(Media.DISPLAY_NAME, filename)
                    put(Media.IS_PENDING, 0)
                }, null, null) == 1)
                published = true
                onPublished()
            } finally {
                if (!published && uri != null) resolver.delete(uri, null, null)
                val update = journal.edit().remove("pending").remove("uri")
                if (published) update.putInt("saved", journal.getInt("saved", 0) + 1)
                check(update.commit())
            }
        }
    }

    private companion object {
        val writerLock = Mutex()
    }
}
