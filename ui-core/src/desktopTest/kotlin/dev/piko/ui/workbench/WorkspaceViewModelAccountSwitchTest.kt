package dev.piko.ui.workbench

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.piko.shared.auth.SecretVault
import dev.piko.shared.data.DesktopPikoTreeDatabaseFactory
import dev.piko.shared.data.PikoClientManager
import dev.piko.shared.data.PikoClientProvider
import dev.piko.shared.data.PikoCredentials
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PikoSessionStore
import dev.piko.shared.data.PikoTreeDatabase
import dev.piko.shared.data.PikoTreeDatabaseFactory
import dev.piko.shared.data.SavedAccounts
import dev.piko.shared.download.PikoDownloadCoordinator
import dev.piko.shared.download.PikoDownloadStorage
import dev.piko.shared.media.PikoMediaRepository
import dev.piko.shared.preferences.PreferenceSettings
import dev.piko.shared.preferences.StoredPikoPreferences
import dev.piko.shared.presentation.DriveWorkspace
import dev.piko.shared.upload.PikoUploadSources
import dev.piko.shared.upload.UploadFolder
import dev.piko.shared.upload.UploadSourceInfo
import dev.piko.ui.PikoServices
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.Session
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class WorkspaceViewModelAccountSwitchTest {
    private class MapSettings : PreferenceSettings {
        private val map = LinkedHashMap<String, String>()
        override var downloadDirectoryPath: String = "/tmp/piko-test"
            private set

        override fun get(key: String, default: String): String = map[key] ?: default
        override fun set(key: String, value: String) {
            map[key] = value
        }

        override fun remove(key: String) {
            map.remove(key)
        }

        override fun keysWithPrefix(prefix: String): List<String> = map.keys.filter { it.startsWith(prefix) }
        override fun setDownloadDirectory(path: String) {
            downloadDirectoryPath = path
        }
    }

    private class DummyVault : SecretVault {
        override fun read(key: String): ByteArray? = null
        override fun write(key: String, data: ByteArray) = Unit
        override fun delete(key: String) = Unit
    }

    private class EmptySessionStore : PikoSessionStore {
        private var saved = SavedAccounts()
        override suspend fun loadAccounts(): SavedAccounts = saved
        override suspend fun saveAccounts(accounts: SavedAccounts) {
            saved = accounts
        }

        override suspend fun loadCredentials(account: String): PikoCredentials? = null
        override suspend fun saveCredentials(account: String, password: String) = Unit
        override suspend fun clearCredentials(account: String) = Unit
        override suspend fun load(account: String): Session? = null
        override suspend fun save(account: String, session: Session) = Unit
        override suspend fun clear(account: String) = Unit
        override suspend fun loadArchivePasswords(account: String): String = ""
        override suspend fun saveArchivePasswords(account: String, serialized: String) = Unit
    }

    private class TempDownloadStorage(private val directory: File) : PikoDownloadStorage {
        override fun forDirectory(directory: String?): PikoDownloadStorage =
            if (directory.isNullOrBlank()) this else TempDownloadStorage(File(directory))

        override fun pathFor(fileName: String): String = directory.resolve(fileName).absolutePath
        override suspend fun downloadTarget(fileName: String): String =
            directory.resolve(fileName).also { it.parentFile?.mkdirs() }.absolutePath

        override suspend fun commit(fileName: String, downloadedPath: String): String = downloadedPath
        override suspend fun existingLength(fileName: String): Long = directory.resolve(fileName).length()
        override suspend fun exists(fileName: String): Boolean = directory.resolve(fileName).exists()
        override suspend fun delete(path: String): Boolean = File(path).delete()
        override suspend fun locate(fileName: String): String? =
            directory.resolve(fileName).takeIf { it.exists() }?.absolutePath

        override suspend fun pruneEmptyFolders(folder: String) = Unit
    }

    private object NoUploadSources : PikoUploadSources {
        override fun describe(uri: String): UploadSourceInfo? = null
        override fun readAt(uri: String, offset: Long, length: Int): ByteArray = ByteArray(0)
        override fun open(uri: String, offset: Long) = throw UnsupportedOperationException("unused")
        override fun listFolder(uri: String): UploadFolder? = null
    }

    @Test
    fun `async account activation runs enterAccount on IO without blocking caller and drops stale switches`() = runBlocking {
        val tempDir = Files.createTempDirectory("piko-vm-activator").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val wsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val accountA = "a@piko.dev"
        val accountB = "b@piko.dev"

        val activeAccount = AtomicReference(accountA)
        val openStartedForA = CountDownLatch(1)
        val releaseOpenForA = CountDownLatch(1)
        val blockFirstA = AtomicBoolean(true)
        val openEvents = CopyOnWriteArrayList<Pair<String, Thread>>()
        val workspaceEvents = CopyOnWriteArrayList<String>()

        val backingFactory = DesktopPikoTreeDatabaseFactory(tempDir)
        val gatedFactory = object : PikoTreeDatabaseFactory {
            override fun open(account: String): PikoTreeDatabase {
                openEvents.add(account to Thread.currentThread())
                if (account == accountA && blockFirstA.compareAndSet(true, false)) {
                    openStartedForA.countDown()
                    releaseOpenForA.await(10, TimeUnit.SECONDS)
                }
                return backingFactory.open(account)
            }
        }
        val provider = object : PikoClientProvider {
            override val currentClient: StateFlow<PikPakClient?> = MutableStateFlow(null)
        }
        val repository = PikoDriveRepository(provider, treeDatabaseFactory = gatedFactory)
        val driveWorkspace = DriveWorkspace(repository, backgroundScope = wsScope)

        try {
            val callerThread = Thread.currentThread()
            val mainThread = kotlinx.coroutines.withContext(Dispatchers.Main) { Thread.currentThread() }
            val startMark = TimeSource.Monotonic.markNow()
            val jobA1 = WorkspaceAccountActivator.launchActivation(
                scope = scope,
                account = accountA,
                isStillBound = { activeAccount.get() == accountA },
                launchRepositoryActivation = repository::enterAccountAsync,
                enterWorkspace = { acct ->
                    assertEquals(mainThread, Thread.currentThread(), "Workspace binding must run on Main")
                    driveWorkspace.bindActivatedAccount(acct)
                    workspaceEvents.add("A1:$acct")
                },
            )
            val launchElapsedMs = startMark.elapsedNow().inWholeMilliseconds
            assertTrue(
                launchElapsedMs < 500L,
                "launchActivation must return immediately without blocking on SQLite open (took ${launchElapsedMs}ms)",
            )
            assertTrue(driveWorkspace.contexts.contextsFlow.value.isNotEmpty(), "Workspace contexts remain usable during async open")
            assertTrue(openStartedForA.await(5, TimeUnit.SECONDS), "repository.enterAccountAsync should start on IO")
            val firstOpenThread = openEvents.first { it.first == accountA }.second
            assertNotEquals(callerThread, firstOpenThread, "enterAccountAsync must run on Dispatchers.IO, not caller thread")

            // Simulate rapid A -> B -> A while A1 is still blocked inside open():
            // A1 is superseded by B and then A2, so A1 must NOT run enterWorkspace after A1 unblocks.
            activeAccount.set(accountB)
            val jobB = WorkspaceAccountActivator.launchActivation(
                scope = scope,
                account = accountB,
                isStillBound = { activeAccount.get() == accountB },
                launchRepositoryActivation = repository::enterAccountAsync,
                enterWorkspace = { acct ->
                    assertEquals(mainThread, Thread.currentThread(), "Workspace binding must run on Main")
                    driveWorkspace.bindActivatedAccount(acct)
                    workspaceEvents.add("B:$acct")
                },
            )
            jobB.cancel()

            activeAccount.set(accountA)
            val jobA2 = WorkspaceAccountActivator.launchActivation(
                scope = scope,
                account = accountA,
                isStillBound = { activeAccount.get() == accountA },
                launchRepositoryActivation = repository::enterAccountAsync,
                enterWorkspace = { acct ->
                    assertEquals(mainThread, Thread.currentThread(), "Workspace binding must run on Main")
                    driveWorkspace.bindActivatedAccount(acct)
                    workspaceEvents.add("A2:$acct")
                },
            )

            releaseOpenForA.countDown()
            withTimeout(5_000) {
                jobA1.join()
                jobA2.join()
            }

            assertFalse("A1:$accountA" in workspaceEvents, "Superseded activation A1 must not publish workspace state")
            assertFalse("B:$accountB" in workspaceEvents, "Cancelled activation B must not publish workspace state")
            assertFalse(openEvents.any { it.first == accountB }, "Superseded B token must skip opening B database")
            assertEquals(listOf("A2:$accountA"), workspaceEvents, "Only latest active activation A2 should complete")
            assertTrue(driveWorkspace.tabsFlow.value.isNotEmpty())

            // Default DriveService.enterAccountAsync returns null after synchronous activation; workspace must still bind on Main.
            val syncEvents = CopyOnWriteArrayList<String>()
            val syncJob = WorkspaceAccountActivator.launchActivation(
                scope = scope,
                account = accountA,
                isStillBound = { activeAccount.get() == accountA },
                launchRepositoryActivation = { null },
                enterWorkspace = { acct ->
                    assertEquals(mainThread, Thread.currentThread(), "Synchronous repo activation must still bind workspace on Main")
                    syncEvents.add(acct)
                },
            )
            withTimeout(5_000) { syncJob.join() }
            assertEquals(listOf(accountA), syncEvents)
        } finally {
            releaseOpenForA.countDown()
            repository.enterAccount(null)
            driveWorkspace.close()
            scope.cancel()
            wsScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `stale WorkspaceViewModel skips enterAccount and clears cleanly`() = runBlocking {
        val tempDir = Files.createTempDirectory("piko-vm-stale").toFile()
        val dlDir = File(tempDir, "downloads").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val openCount = CopyOnWriteArrayList<String>()
        val factory = object : PikoTreeDatabaseFactory {
            override fun open(account: String): PikoTreeDatabase {
                openCount.add(account)
                error("Stale WorkspaceViewModel must never open tree DB")
            }
        }
        val prefs = StoredPikoPreferences(MapSettings()) { DummyVault() }
        val clientManager = PikoClientManager(EmptySessionStore(), scope, restoreLocallyImmediately = true)
        val media = PikoMediaRepository(clientManager, prefs)
        val downloads = PikoDownloadCoordinator(clientManager, prefs, TempDownloadStorage(dlDir), scope, mediaRepository = media)
        val services = PikoServices(
            platformPreferences = prefs,
            clientManager = clientManager,
            downloadManager = downloads,
            mediaRepository = media,
            uploadSources = NoUploadSources,
            treeDatabaseFactory = factory,
        )
        val store = ViewModelStore()
        try {
            val owner = object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = store
            }
            val vm = ViewModelProvider.create(
                owner,
                viewModelFactory { initializer { WorkspaceViewModel(services, "stale@piko.dev") } },
            )[WorkspaceViewModel::class]
            vm.awaitAccountActivation()
            assertTrue(openCount.isEmpty(), "Stale WorkspaceViewModel must not invoke repository.enterAccount")
            assertTrue(vm.contexts.contextsFlow.value.isNotEmpty())
        } finally {
            store.clear()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
