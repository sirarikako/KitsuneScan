package com.kitsunescan.feature.importing

import android.content.Intent
import android.net.Uri

internal const val MAX_EXTERNAL_IMAGES = 50

internal data class ExternalDocumentIntent(val kind: String?, val mimeType: String?, val uris: List<Uri>) {
    companion object {
        fun handles(intent: Intent) = intent.action in
            setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_VIEW)

        fun kindOf(type: String?): String? = when {
            type == "application/pdf" -> "PDF"
            type != null && type.startsWith("image/") && type.length > "image/".length -> "IMAGE"
            else -> null
        }

        fun parse(intent: Intent): ExternalDocumentIntent {
            require(handles(intent))
            val type = intent.type
            val kind = kindOf(type)
            // ACTION_VIEW can be resolved by Android using the provider's MIME without
            // copying that MIME to Intent.type. Defer that lookup until after grant checks.
            require(kind != null || (type == null && intent.action == Intent.ACTION_VIEW))
            require(kind != "PDF" || intent.action != Intent.ACTION_SEND_MULTIPLE)
            val limit = if (intent.action == Intent.ACTION_SEND_MULTIPLE) MAX_EXTERNAL_IMAGES else 1
            val uris = linkedSetOf<Uri>()
            fun add(uri: Uri?) {
                if (uri == null) return
                require(uri.scheme == "content" && !uri.authority.isNullOrBlank())
                uris.add(uri)
                require(uris.size <= limit)
            }
            if (intent.action == Intent.ACTION_VIEW) add(intent.data)
            if (intent.hasExtra(Intent.EXTRA_STREAM)) {
                if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                    requireNotNull(intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)).forEach(::add)
                } else {
                    add(requireNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)))
                }
            }
            intent.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) add(clip.getItemAt(i).uri)
            }
            add(intent.data)
            require(uris.isNotEmpty())
            return ExternalDocumentIntent(kind, type, uris.toList())
        }
    }
}
