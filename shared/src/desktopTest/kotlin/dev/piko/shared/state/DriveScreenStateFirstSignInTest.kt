package dev.piko.shared.state

import dev.piko.shared.data.DesktopPikoTreeDatabaseFactory
import dev.piko.shared.data.PikoClientProvider
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.smoke.FakePikPakServer
import dev.piko.shared.smoke.MemoryPreferences
import dev.piko.shared.smoke.awaitUntil
import dev.piko.shared.smoke.smoke
import io.github.nihildigit.pikpak.PikPakClient
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DriveScreenStateFirstSignInTest {
    @Test
    fun firstSignInAsyncTreeInitDoesNotFreezeDriveLoading() = smoke { scope ->
        val dir = Files.createTempDirectory("piko-first-signin-race").toFile()
        val server = FakePikPakServer()
        val sample = server.addFile("welcome.mkv")
        val clientFlow = MutableStateFlow<PikPakClient?>(null)
        val provider = object : PikoClientProvider {
            override val currentClient = clientFlow
        }
        val prefs = MemoryPreferences()
        val repository = PikoDriveRepository(
            provider,
            prefs,
            treeDatabaseFactory = DesktopPikoTreeDatabaseFactory(dir),
        )
        val client = server.client(account = "first-user@example.com")
        try {
            // Simulate first sign-in: currentClient becomes non-null and DriveScreenState mounts on the first frame
            // before WorkspaceViewModel's async enterAccountAsync finishes opening SQLite and bumping accountGeneration.
            clientFlow.value = client
            val generationBeforeInit = repository.accountGeneration
            val state = DriveScreenState(repository, prefs, scope)

            repository.enterAccount(client.account)
            assertTrue(
                repository.accountGeneration > generationBeforeInit,
                "Persistent SQLite tree initialization should increment accountGeneration on first sign-in",
            )
            assertTrue(state.acceptsActions, "First sign-in tree initialization must not invalidate the active DriveScreenState")

            state.load()
            awaitUntil("首次登录后网盘根目录完成加载") {
                !state.isLoading && state.files.any { it.id == sample.id }
            }
            assertEquals(listOf(sample.id), state.files.map { it.id })
        } finally {
            repository.enterAccount(null)
            client.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun signOutAndReLoginSameAccountStillInvalidatesOldDriveScreenState() = smoke { scope ->
        val dir = Files.createTempDirectory("piko-aba-relogin").toFile()
        val server = FakePikPakServer()
        val clientA = server.client(account = "aba-user@example.com")
        val clientFlow = MutableStateFlow<PikPakClient?>(clientA)
        val provider = object : PikoClientProvider {
            override val currentClient = clientFlow
        }
        val prefs = MemoryPreferences()
        val repository = PikoDriveRepository(
            provider,
            prefs,
            treeDatabaseFactory = DesktopPikoTreeDatabaseFactory(dir),
        )
        try {
            repository.enterAccount(clientA.account)
            val oldState = DriveScreenState(repository, prefs, scope)
            assertTrue(oldState.acceptsActions)

            // Sign out -> sign back into the same account (ABA)
            clientFlow.value = null
            repository.enterAccount(null)
            yield()
            assertFalse(oldState.acceptsActions)

            clientFlow.value = clientA
            repository.enterAccount(clientA.account)
            assertFalse(oldState.acceptsActions, "Old DriveScreenState must remain invalidated after ABA re-login")
        } finally {
            repository.enterAccount(null)
            clientA.close()
            dir.deleteRecursively()
        }
    }
}
