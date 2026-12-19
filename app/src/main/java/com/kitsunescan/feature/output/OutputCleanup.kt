package com.kitsunescan.feature.output

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

/** Keep the return from IO and the final state update inside the same non-cancellable scope. */
internal suspend fun finishOutputTask(
    temporary: File?,
    directory: Boolean = false,
    publish: () -> Unit
) = withContext(NonCancellable) {
    try {
        if (temporary != null) withContext(Dispatchers.IO) {
            if (directory) temporary.deleteRecursively() else temporary.delete()
        }
    } finally {
        publish()
    }
    Unit
}
