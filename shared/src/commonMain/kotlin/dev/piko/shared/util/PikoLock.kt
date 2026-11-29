package dev.piko.shared.util

import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/** Reentrant lock for short, non-suspending critical sections. */
expect class PikoLock() {
    fun lock()
    fun unlock()
}

/** Thread-local reference storage. Setting null removes the current thread's entry. */
expect class PikoThreadLocal<T : Any>() {
    fun get(): T?
    fun set(value: T?)
}

/** Mutex paired with a condition variable for blocking wait/broadcast coordination. */
expect class PikoConditionLock() {
    fun lock()
    fun unlock()
    fun await()
    fun signalAll()
}

@OptIn(ExperimentalContracts::class)
inline fun <T> withPikoLock(lock: PikoLock, action: () -> T): T {
    contract { callsInPlace(action, InvocationKind.EXACTLY_ONCE) }
    lock.lock()
    try { return action() } finally { lock.unlock() }
}

@OptIn(ExperimentalContracts::class)
inline fun <T> withConditionLock(lock: PikoConditionLock, action: () -> T): T {
    contract { callsInPlace(action, InvocationKind.EXACTLY_ONCE) }
    lock.lock()
    try { return action() } finally { lock.unlock() }
}
