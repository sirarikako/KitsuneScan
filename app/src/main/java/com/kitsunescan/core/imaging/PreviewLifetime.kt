package com.kitsunescan.core.imaging

/** A producer retires a published preview while active draws finish with the borrowed resource. */
internal class PreviewLifetime(private val dispose: () -> Unit) {
    private var retired = false
    private var readers = 0

    @Synchronized
    fun acquire(): Boolean {
        if (retired) return false
        readers++
        return true
    }

    @Synchronized
    fun release() {
        check(readers > 0)
        readers--
        if (retired && readers == 0) dispose()
    }

    @Synchronized
    fun retire() {
        if (retired) return
        retired = true
        if (readers == 0) dispose()
    }
}
