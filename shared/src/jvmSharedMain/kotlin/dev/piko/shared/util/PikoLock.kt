package dev.piko.shared.util

import java.util.concurrent.locks.ReentrantLock

actual class PikoLock actual constructor() {
    private val delegate = ReentrantLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}

actual class PikoThreadLocal<T : Any> actual constructor() {
    private val delegate = ThreadLocal<T?>()
    actual fun get(): T? = delegate.get()
    actual fun set(value: T?) {
        if (value == null) delegate.remove() else delegate.set(value)
    }
}

actual class PikoConditionLock actual constructor() {
    private val delegate = ReentrantLock()
    private val condition = delegate.newCondition()

    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
    actual fun await() = condition.awaitUninterruptibly()
    actual fun signalAll() = condition.signalAll()
}
