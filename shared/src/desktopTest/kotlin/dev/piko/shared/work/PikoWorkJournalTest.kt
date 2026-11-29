package dev.piko.shared.work

import dev.piko.shared.data.DesktopPikoTreeDatabaseFactory
import dev.piko.shared.data.PikoTreeDatabase
import dev.piko.shared.data.PikoTreeDatabaseFactory
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PikoWorkJournalTest {
    @Test
    fun recordReceiptsWritesBatchInSingleTransactionAndPreservesIdempotency() {
        val dir = Files.createTempDirectory("piko-work-journal-batch").toFile()
        val realFactory = DesktopPikoTreeDatabaseFactory(dir)
        val transactionCount = AtomicInteger(0)
        val executeCount = AtomicInteger(0)
        val countingFactory = object : PikoTreeDatabaseFactory {
            override fun open(account: String): PikoTreeDatabase {
                val db = realFactory.open(account)
                return object : PikoTreeDatabase by db {
                    override fun <T> transaction(block: () -> T): T {
                        transactionCount.incrementAndGet()
                        return db.transaction(block)
                    }

                    override fun execute(sql: String, parameters: List<Any?>) {
                        executeCount.incrementAndGet()
                        db.execute(sql, parameters)
                    }
                }
            }
        }
        val store = PikoDurableStore(countingFactory)
        val journal = PikoWorkJournal(store)
        try {
            val account = "batch-receipts@piko.dev"
            store.enterAccount(account)
            assertTrue(
                journal.upsertJob(
                    account = account,
                    workId = "work-1",
                    kind = WorkJobKind.INSTANT_SAVE,
                    status = WorkJobStatus.IN_PROGRESS,
                    payload = "{}",
                ),
            )
            transactionCount.set(0)
            executeCount.set(0)

            val entries = (0 until 50).associate { i -> "file:$i" to "fid-$i" }
            assertTrue(journal.recordReceipts(account, "work-1", entries, nowMs = 1000L))
            assertEquals(1, transactionCount.get(), "recordReceipts must commit all entries in a single transaction")
            assertEquals(50, executeCount.get())

            // Re-recording overlapping keys updates cleanly without duplicates.
            assertTrue(journal.recordReceipts(account, "work-1", mapOf("file:0" to "fid-0-updated", "dir:sub" to "dir-1"), nowMs = 2000L))
            val loaded = journal.loadReceipts(account, "work-1")
            assertEquals(51, loaded.size)
            assertEquals("fid-0-updated", loaded["file:0"])
            assertEquals("fid-49", loaded["file:49"])
            assertEquals("dir-1", loaded["dir:sub"])
        } finally {
            store.close()
            dir.deleteRecursively()
        }
    }
}
