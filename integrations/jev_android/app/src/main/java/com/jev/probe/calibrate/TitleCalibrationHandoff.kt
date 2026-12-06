package com.jev.probe.calibrate

import android.graphics.Bitmap

internal const val WECHAT_PACKAGE = "com.tencent.mm"
internal const val QQ_PACKAGE = "com.tencent.mobileqq"

internal object TitleCalibrationTarget {
    fun isSupported(packageName: String): Boolean {
        val normalized = packageName.trim()
        return normalized == WECHAT_PACKAGE || normalized == QQ_PACKAGE
    }

    fun label(packageName: String): String = when (packageName.trim()) {
        WECHAT_PACKAGE -> "微信"
        QQ_PACKAGE -> "QQ"
        else -> packageName.trim()
    }
}

data class PendingTitleScreenshot(
    val bitmap: Bitmap,
    val targetPackage: String
)

/**
 * A single package/value slot whose two fields are always replaced and consumed
 * together. Keeping this generic lets the lifecycle contract be tested without
 * constructing an Android Bitmap.
 */
internal class OneShotValueHandoff<T>(
    private val dispose: (T) -> Unit = {}
) {
    private val lock = Any()
    private var pending: Pair<String, T>? = null

    fun put(value: T, key: String) {
        val replaced = synchronized(lock) {
            val old = pending?.second
            pending = key.trim() to value
            old
        }
        if (replaced != null && replaced !== value) dispose(replaced)
    }

    fun peekKey(): String = synchronized(lock) { pending?.first.orEmpty() }

    fun take(): Pair<String, T>? = synchronized(lock) {
        val current = pending
        pending = null
        current
    }

    fun clear() {
        val removed = synchronized(lock) {
            val current = pending
            pending = null
            current
        }
        removed?.second?.let(dispose)
    }
}

/**
 * Carries one screenshot from the accessibility service to the calibration
 * Activity. Bitmaps cannot go through an Intent (transaction size limits), so a
 * single in-process slot is used. The package and bitmap are kept as one value:
 * consuming a screenshot can never leave a stale package from an older launch.
 */
object TitleCalibrationHandoff {
    private val slot = OneShotValueHandoff<Bitmap> { bitmap ->
        if (!bitmap.isRecycled) bitmap.recycle()
    }

    fun put(target: Bitmap, pkg: String) {
        slot.put(target, pkg)
    }

    /** Takes ownership of the pending image and the package it belongs to. */
    fun takePending(): PendingTitleScreenshot? = slot.take()?.let { (pkg, bitmap) ->
        PendingTitleScreenshot(bitmap, pkg)
    }

    fun clear() {
        slot.clear()
    }
}
