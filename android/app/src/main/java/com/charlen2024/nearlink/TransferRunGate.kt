package com.charlen2024.nearlink

import java.util.concurrent.atomic.AtomicBoolean

/** Prevents duplicate workers without coupling execution state to UI status text. */
internal class TransferRunGate {
    private val running = AtomicBoolean(false)

    fun tryStart(): Boolean = running.compareAndSet(false, true)

    fun finish() { running.set(false) }
}
