package dev.piko.shared.upload

import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PikoTreeDatabase
import dev.piko.shared.data.PikoTreeDatabaseFactory
import dev.piko.shared.data.DesktopPikoTreeDatabaseFactory
import dev.piko.shared.smoke.FakePikPakServer
import dev.piko.shared.smoke.MemoryPreferences
import dev.piko.shared.smoke.awaitUntil
import dev.piko.shared.smoke.smoke
import io.github.nihildigit.pikpak.InMemorySessionStore
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.RateLimiter
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.http.HttpMethod
import io.ktor.http.encodedPath
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.RawSource

class UploadCoordinatorBatchControlTest {
    private open class StubSources : PikoUploadSources {
        override fun describe(uri: String): UploadSourceInfo? = UploadSourceInfo("$uri.bin", 0, 1)
        override fun readAt(uri: String, offset: Long, length: Int) = ByteArray(length)
        override fun open(uri: String, offset: Long): RawSource = Buffer()
        override fun listFolder(uri: String): UploadFolder? = null
    }

    @Test
    fun `pauseBatch resumeBatch and removeBatch never block caller while prepare is parked on IO and durable journal`() = smoke { scope ->
        val workDir = Files.createTempDirectory("piko-upload-nonblocking").toFile()
        val receiptEntered = CountDownLatch(1)
        val receiptRelease = CountDownLatch(1)
        val blockReceiptOnce = AtomicBoolean(true)
        val backingFactory = DesktopPikoTreeDatabaseFactory(workDir)
        val slowDurableFactory = object : PikoTreeDatabaseFactory {
            override fun open(account: String): PikoTreeDatabase {
                val delegate = backingFactory.open(account)
                return object : PikoTreeDatabase by delegate {
                    override fun execute(sql: String, bindings: List<Any?>) {
                        if (sql.contains("work_receipts") && blockReceiptOnce.compareAndSet(true, false)) {
                            receiptEntered.countDown()
                            receiptRelease.await(10, TimeUnit.SECONDS)
                        }
                        delegate.execute(sql, bindings)
                    }
                }
            }
        }

        val describeSecondEntered = Channel<Unit>(1)
        val describeSecondRelease = CompletableDeferred<Unit>()
        val describeBlockedOnce = AtomicBoolean(true)
        val sources = object : StubSources() {
            override fun describe(uri: String): UploadSourceInfo = runBlocking {
                if (uri == "second" && describeBlockedOnce.compareAndSet(true, false)) {
                    describeSecondEntered.send(Unit)
                    describeSecondRelease.await()
                }
                UploadSourceInfo("$uri.bin", 0, 1)
            }
        }

        val server = FakePikPakServer()
        val http = server.httpClient()
        val uploadRelease = CompletableDeferred<Unit>()
        http.plugin(HttpSend).intercept { request ->
            if (request.method == HttpMethod.Post && request.url.encodedPath.endsWith("/drive/v1/files")) {
                uploadRelease.await()
            }
            execute(request)
        }
        val client = PikPakClient(
            account = "edt@piko.dev",
            password = "pw",
            sessionStore = InMemorySessionStore(),
            httpClient = http,
            rateLimiter = RateLimiter(capacity = 1000, refillPerSecond = 1000.0),
        )
        val provider = server.provider(client)
        val prefs = MemoryPreferences()
        val driveRepo = PikoDriveRepository(
            provider,
            prefs,
            durableDatabaseFactory = slowDurableFactory,
        )
        val target = server.addFolder("target")
        val uploads = PikoUploadCoordinator(provider, prefs, sources, driveRepo, scope)
        try {
            awaitUntil("durable store and uploads restored") {
                !uploads.isRestoring.value && driveRepo.durableStore?.readyState?.value?.account == client.account
            }
            val accepted = assertIs<UploadEnqueueResult.Accepted>(
                uploads.enqueue(UploadSelection(files = listOf("first", "second")), target.id, target.name),
            )
            // Wait until first file queued & its durable receipt write is parked on IO, and second file is parked in describe()
            withTimeout(5_000) { describeSecondEntered.receive() }
            assertTrue(receiptEntered.await(5, TimeUnit.SECONDS), "receipt write should be active on IO")

            // Pause, resume, pause, and remove must all return immediately without blocking on IO/journal
            val mark = TimeSource.Monotonic.markNow()
            uploads.pauseBatch(accepted.preparationId)
            uploads.resumeBatch(accepted.preparationId)
            uploads.pauseBatch(accepted.preparationId)
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            assertTrue(elapsedMs < 500L, "Batch control calls blocked caller for ${elapsedMs}ms while IO/journal was parked")
            assertEquals(UploadStatus.PAUSED, uploads.tasks.value.values.single().status)

            val removeMark = TimeSource.Monotonic.markNow()
            uploads.removeBatch(accepted.preparationId)
            val removeElapsedMs = removeMark.elapsedNow().inWholeMilliseconds
            assertTrue(removeElapsedMs < 500L, "removeBatch blocked caller for ${removeElapsedMs}ms while IO/journal was parked")
            assertTrue(uploads.tasks.value.isEmpty())
        } finally {
            receiptRelease.countDown()
            describeSecondRelease.complete(Unit)
            uploadRelease.complete(Unit)
            driveRepo.durableStore?.close()
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `pauseAll for an account atomically pauses that account and leaves other accounts untouched`() = smoke { scope ->
        val server = FakePikPakServer()
        val http = server.httpClient()
        val uploadRelease = CompletableDeferred<Unit>()
        http.plugin(HttpSend).intercept { request ->
            if (request.method == HttpMethod.Post && request.url.encodedPath.endsWith("/drive/v1/files")) {
                uploadRelease.await()
            }
            execute(request)
        }
        val client = PikPakClient(
            account = "a@piko.dev",
            password = "pw",
            sessionStore = InMemorySessionStore(),
            httpClient = http,
            rateLimiter = RateLimiter(capacity = 1000, refillPerSecond = 1000.0),
        )
        val provider = server.provider(client)
        val prefs = MemoryPreferences()
        val existingOther = UploadTask(
            taskId = "other-task",
            account = "b@piko.dev",
            sourceUri = "other",
            fileName = "other.bin",
            size = 0,
            lastModifiedMs = 1,
            parentId = "",
            parentName = "root",
            status = UploadStatus.QUEUED,
        )
        prefs.uploadTasks = kotlinx.serialization.json.Json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(UploadTask.serializer()),
            listOf(existingOther),
        )
        val driveRepo = PikoDriveRepository(provider, prefs)
        val uploads = PikoUploadCoordinator(provider, prefs, StubSources(), driveRepo, scope)
        val target = server.addFolder("target")
        try {
            awaitUntil("restored") { !uploads.isRestoring.value && "other-task" in uploads.tasks.value }
            uploads.enqueue(UploadSelection(files = listOf("f1", "f2", "f3")), target.id, target.name)
            awaitUntil("three tasks queued for a@piko.dev") {
                uploads.tasks.value.values.count { it.account == "a@piko.dev" } == 3
            }
            uploads.pauseAll("a@piko.dev")
            assertTrue(
                uploads.tasks.value.values.filter { it.account == "a@piko.dev" }.all { it.status == UploadStatus.PAUSED },
                "All tasks for a@piko.dev should be paused",
            )
            assertEquals(
                UploadStatus.QUEUED,
                uploads.tasks.value.getValue("other-task").status,
                "Tasks belonging to other accounts must remain untouched",
            )
        } finally {
            uploadRelease.complete(Unit)
        }
    }
}
