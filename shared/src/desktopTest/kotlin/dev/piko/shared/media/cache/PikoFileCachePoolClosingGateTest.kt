package dev.piko.shared.media.cache

import dev.piko.shared.media.testing.FakePikPakCloud
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class PikoFileCachePoolClosingGateTest {
    private val blockSize = 256 * 1024

    private class BlockingFlushStore(
        private val delegate: PersistentFileStore,
        private val onFlushEntered: CompletableDeferred<Unit>?,
        private val releaseFlush: CompletableDeferred<Unit>?,
    ) : PersistentFileStore by delegate {
        override suspend fun flush() {
            if (onFlushEntered != null && releaseFlush != null) {
                onFlushEntered.complete(Unit)
                releaseFlush.await()
            }
            delegate.flush()
        }
    }

    @Test
    fun closingGateDecouplesLockForUnrelatedOpsWhileSerializingSameKeyAndPreservingProgress() = runBlocking {
        val root = Files.createTempDirectory("piko-closing-gate").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cloud = FakePikPakCloud(ByteArray(blockSize * 2) { 0x5A })
            val client = cloud.provider.currentClient.value!!
            val keyA = PikoFileCachePool.identity(client.account, "GCID_A", (blockSize * 2).toLong())
            val flushEntered = CompletableDeferred<Unit>()
            val releaseFlush = CompletableDeferred<Unit>()
            val openCounts = ConcurrentHashMap<String, AtomicInteger>()

            val pool = PikoFileCachePool(
                scope = scope,
                nowMillis = { 1_000_000L },
                target = { root.resolve("$it.data").path },
                storeFactory = { path, key, size, storeScope, durable ->
                    openCounts.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
                    val base = persistentFileStore(path, key, size, storeScope, durable)
                    if (key == keyA && !flushEntered.isCompleted) {
                        BlockingFlushStore(base, flushEntered, releaseFlush)
                    } else {
                        base
                    }
                },
            )

            val block0 = ByteArray(blockSize) { ((it * 5 + 3) % 251).toByte() }
            val leaseA = pool.acquire(
                client = client,
                fileId = "file-a",
                gcid = "GCID_A",
                size = (blockSize * 2).toLong(),
                name = "alpha.mkv",
                retained = true,
                owner = "task-a",
                retainForPlayback = true,
            )
            leaseA.entry.store.write(keyA, 0L, block0)
            val pathA = leaseA.entry.store.path

            val releaseAJob = launch(Dispatchers.IO) { leaseA.release() }
            withTimeout(2_000) { flushEntered.await() }

            // 1. While keyA is blocked in flush()/close(), progressSnapshot() and unrelated keyB acquire()
            // must complete immediately without contending on PikoFileCachePool.lock, and keyA progress must not flicker to 0.
            val snapStart = TimeSource.Monotonic.markNow()
            val snapshot = withTimeout(500) { pool.progressSnapshot() }
            assertTrue(snapStart.elapsedNow().inWholeMilliseconds < 250, "progressSnapshot() blocked while keyA was flushing")
            assertEquals(blockSize.toLong(), snapshot[keyA]?.heldBytes)

            val acquireBStart = TimeSource.Monotonic.markNow()
            val leaseB = withTimeout(500) {
                pool.acquire(
                    client = client,
                    fileId = "file-b",
                    gcid = "GCID_B",
                    size = blockSize.toLong(),
                    name = "beta.mkv",
                    retained = true,
                    owner = "task-b",
                )
            }
            assertTrue(acquireBStart.elapsedNow().inWholeMilliseconds < 250, "unrelated acquire(keyB) blocked while keyA was flushing")
            leaseB.release()

            // prune() while keyA is closing must protect keyA via activePathsLocked().
            pool.prune()
            assertTrue(File(pathA).exists())

            // 2. Same-key operations (cachedCoverage, readCachedBytes, progress, acquire) must wait on ClosingGate
            // and never reopen SparseFileStore or read stale on-disk .blocks/.pplay mid-flush.
            val coverageDeferred = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                pool.cachedCoverage(
                    account = client.account,
                    gcid = "GCID_A",
                    totalBytes = (blockSize * 2).toLong(),
                    windowStartByte = 0L,
                    windowLengthBytes = 4096L,
                )
            }
            val readDeferred = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                pool.readCachedBytes(
                    account = client.account,
                    gcid = "GCID_A",
                    totalBytes = (blockSize * 2).toLong(),
                    offset = 512L,
                    length = 4096,
                )
            }
            val progressDeferred = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                pool.progress(client.account, "GCID_A", (blockSize * 2).toLong())
            }
            val reacquireDeferred = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                pool.acquire(
                    client = client,
                    fileId = "file-a",
                    gcid = "GCID_A",
                    size = (blockSize * 2).toLong(),
                    name = "alpha.mkv",
                    retained = true,
                    owner = "task-a-resume",
                )
            }

            // Confirm none of the same-key operations bypassed ClosingGate while flush is held.
            assertFalse(coverageDeferred.isCompleted)
            assertFalse(readDeferred.isCompleted)
            assertFalse(progressDeferred.isCompleted)
            assertFalse(reacquireDeferred.isCompleted)
            assertEquals(1, openCounts[keyA]?.get(), "Must not reopen SparseFileStore while keyA is closing")

            // Unblock keyA's flush/close -> all same-key waiters must observe flushed data.
            releaseFlush.complete(Unit)
            withTimeout(2_000) { releaseAJob.join() }

            val coverage = withTimeout(2_000) { coverageDeferred.await() }
            assertEquals(blockSize.toLong(), coverage.cachedBytes)
            assertTrue(coverage.windowCached)

            val bytes = withTimeout(2_000) { readDeferred.await() }
            assertNotNull(bytes)
            assertContentEquals(block0.copyOfRange(512, 512 + 4096), bytes)

            assertEquals(blockSize.toLong(), withTimeout(2_000) { progressDeferred.await() })

            val leaseA2 = withTimeout(2_000) { reacquireDeferred.await() }
            assertEquals(blockSize.toLong(), leaseA2.entry.store.heldBytes.value)
            leaseA2.release()
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun poolCloseSealsAdmissionAndDrainsInFlightClosingGates() = runBlocking {
        val root = Files.createTempDirectory("piko-pool-close-drain").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cloud = FakePikPakCloud(ByteArray(blockSize) { 7 })
            val client = cloud.provider.currentClient.value!!
            val keyA = PikoFileCachePool.identity(client.account, "GCID_CLOSE", blockSize.toLong())
            val flushEntered = CompletableDeferred<Unit>()
            val releaseFlush = CompletableDeferred<Unit>()

            val pool = PikoFileCachePool(
                scope = scope,
                nowMillis = { 2_000_000L },
                target = { root.resolve("$it.data").path },
                storeFactory = { path, key, size, storeScope, durable ->
                    val base = persistentFileStore(path, key, size, storeScope, durable)
                    if (key == keyA) BlockingFlushStore(base, flushEntered, releaseFlush) else base
                },
            )

            val leaseA = pool.acquire(
                client = client,
                fileId = "file-close",
                gcid = "GCID_CLOSE",
                size = blockSize.toLong(),
                name = "close.mkv",
                retained = true,
                owner = "task-close",
            )
            leaseA.entry.store.write(keyA, 0L, ByteArray(blockSize) { 9 })
            val releaseJob = launch(Dispatchers.IO) { leaseA.release() }
            withTimeout(2_000) { flushEntered.await() }

            val closeJob = launch(Dispatchers.IO) { pool.close() }
            // Wait deterministically until pool.close() has acquired lock and sealed admission.
            withTimeout(2_000) {
                while (true) {
                    val rejected = try {
                        val extra = pool.acquire(client, "file-x", "GCID_X", blockSize.toLong(), "x.mkv")
                        extra.release()
                        false
                    } catch (_: CancellationException) {
                        true
                    }
                    if (rejected) break
                }
            }
            assertFalse(closeJob.isCompleted, "pool.close() must drain active ClosingGate before finishing")
            assertFailsWith<CancellationException> {
                pool.acquire(client, "file-y", "GCID_Y", blockSize.toLong(), "y.mkv")
            }

            releaseFlush.complete(Unit)
            withTimeout(2_000) { releaseJob.join() }
            withTimeout(2_000) { closeJob.join() }
            assertEquals(blockSize.toLong(), persistedFileBytes(leaseA.entry.store.path, keyA, blockSize.toLong()))
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }
}
