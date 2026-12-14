package jp.co.kosku.dynamicisland.core.time

import android.os.SystemClock

/** [MonotonicClock] backed by [SystemClock.elapsedRealtime]. */
object SystemMonotonicClock : MonotonicClock {
    override fun nowMs(): Long = SystemClock.elapsedRealtime()
}
