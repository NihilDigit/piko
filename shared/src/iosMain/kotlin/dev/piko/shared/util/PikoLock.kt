@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.piko.shared.util

import platform.Foundation.NSCondition
import platform.Foundation.NSLock
import platform.Foundation.NSRecursiveLock
import platform.Foundation.NSThread

actual class PikoLock actual constructor() {
    private val delegate = NSRecursiveLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}

actual class PikoThreadLocal<T : Any> actual constructor() {
    private val mapLock = NSLock()
    private val values = HashMap<NSThread, T>()

    actual fun get(): T? {
        val thread = NSThread.currentThread
        mapLock.lock()
        return try {
            values[thread]
        } finally {
            mapLock.unlock()
        }
    }

    actual fun set(value: T?) {
        val thread = NSThread.currentThread
        mapLock.lock()
        try {
            if (value == null) values.remove(thread) else values[thread] = value
        } finally {
            mapLock.unlock()
        }
    }
}

actual class PikoConditionLock actual constructor() {
    private val delegate = NSCondition()

    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
    actual fun await() = delegate.wait()
    actual fun signalAll() = delegate.broadcast()
}
