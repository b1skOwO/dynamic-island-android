package jp.co.kosku.dynamicisland.core.time

/** Abstraction over a monotonic clock so sync logic is unit-testable on the JVM. */
fun interface MonotonicClock {
    fun nowMs(): Long
}
