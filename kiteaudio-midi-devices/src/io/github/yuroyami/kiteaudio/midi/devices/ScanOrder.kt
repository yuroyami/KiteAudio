package io.github.yuroyami.kiteaudio.midi.devices

/**
 * Decides which of several overlapping scans of the device list may publish its result.
 *
 * A scan reads the list outside any lock, so an older one can finish last. It must then not
 * replace the newer list, because no later notification would correct it. Make every call under
 * the lock that guards the published list.
 */
internal class ScanOrder {
    private var started = 0L
    private var published = 0L

    /** Numbers a scan. Call it before the scan reads anything. */
    fun start(): Long = ++started

    /** True when no scan that started after [scan] has published. The caller then publishes. */
    fun mayPublish(scan: Long): Boolean {
        if (scan < published) return false
        published = scan
        return true
    }
}
