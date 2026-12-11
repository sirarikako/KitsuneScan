package com.kitsunescan.feature.importing

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.UUID

/** Installed in the test APK so URI checks exercise an actual cross-package grant. */
class ShareFixtureProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val source = requireNotNull(context)
        require(callingPackage == "com.kitsunescan")
        return when (method) {
            "publish" -> {
                val payload = requireNotNull(extras)
                val extension = if (payload.getString("mime") == "application/pdf") "pdf" else "png"
                val uri = ROOT.buildUpon().appendPath("${UUID.randomUUID()}.$extension").build()
                file(uri).writeBytes(requireNotNull(payload.getByteArray("bytes")))
                if (payload.getBoolean("grant", true)) {
                    source.grantUriPermission("com.kitsunescan", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                Bundle().apply { putParcelable("uri", uri) }
            }
            "revoke" -> {
                val uri = Uri.parse(requireNotNull(arg))
                source.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                file(uri).delete()
                null
            }
            else -> super.call(method, arg, extras)
        }
    }

    private fun file(uri: Uri): File {
        val name = requireNotNull(uri.lastPathSegment)
        require(name.matches(Regex("[0-9a-f-]{36}\\.(png|pdf)")))
        return File(requireNotNull(context).cacheDir, name)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri: Uri) = if (uri.lastPathSegment?.endsWith(".pdf") == true) "application/pdf" else "image/png"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) =
        throw UnsupportedOperationException()

    companion object {
        val ROOT: Uri = Uri.parse("content://com.kitsunescan.test.external-fixtures")
    }
}
