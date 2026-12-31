package dev.piko.shared.presentation

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.AccountDriveLocation
import dev.piko.shared.data.DriveLibrary
import dev.piko.shared.data.ImportPreviewLocation
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PikoPathBreadcrumb
import dev.piko.shared.data.PinnedTabCrumb
import dev.piko.shared.data.PinnedTabRecord
import dev.piko.shared.data.PinnedTabs
import dev.piko.shared.smoke.FakePikPakServer
import dev.piko.shared.smoke.MemoryCacheStore
import dev.piko.shared.smoke.MemoryPreferences
import dev.piko.shared.smoke.awaitUntil
import dev.piko.shared.smoke.smoke
import dev.piko.shared.sync.PinnedTabSync
import dev.piko.shared.sync.RemoteSettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PinnedTabsWorkspaceTest {
    private val root = PikoDriveRepository.ROOT_BREADCRUMB

    @Test
    fun `account home wraps My Drive and parent navigation keeps the account path`() = smoke { scope ->
        val provider = FakePikPakServer().provider()
        val account = provider.currentClient.value!!.account
        val accountCrumb = AccountDriveLocation.accountCrumb(account, "Personal")
        val accountHome = listOf(DriveLibrary.ACCOUNTS.crumb)
        val workspace = DriveWorkspace(
            PikoDriveRepository(provider, MemoryPreferences()),
            backgroundScope = scope,
            homeStack = accountHome,
            accountDisplayName = { "Personal" },
        )
        val folder = PikoPathBreadcrumb("folder", "Folder")

        assertEquals(accountHome, workspace.folderStackFlow.value)
        workspace.updateFolderStack(listOf(root, folder))
        assertEquals(accountHome + accountCrumb + root + folder, workspace.folderStackFlow.value)
        workspace.navigateToFolder(root)
        assertEquals(accountHome + accountCrumb + root, workspace.folderStackFlow.value)
        assertEquals(root, workspace.popFolder())
        assertEquals(accountHome + accountCrumb, workspace.folderStackFlow.value)
        assertEquals(accountCrumb, workspace.popFolder())
        assertEquals(accountHome, workspace.folderStackFlow.value)
        workspace.close()
    }

    @Test
    fun `pin protects every close path and unpin restores closing`() = smoke { scope ->
        val server = FakePikPakServer()
        val workspace = DriveWorkspace(PikoDriveRepository(server.provider(), MemoryPreferences()), backgroundScope = scope)
        val pinned = workspace.openTab(listOf(DriveLibrary.STARRED.crumb))
        val keep = workspace.openTab(listOf(root))
        workspace.openImportDraftContext(false)
        assertTrue(workspace.togglePinTab(pinned))
        assertTrue(workspace.isTabPinned(pinned))
        assertFalse(workspace.contexts.canClose(pinned))
        assertFalse(workspace.closeTab(pinned))
        assertNull(workspace.closeContext(pinned))
        assertNull(workspace.contexts.close(pinned))
        workspace.contextsFlow.value.map { it.id }.filter { it != keep }.forEach(workspace::closeContext)
        assertEquals(setOf(pinned, keep), workspace.contextsFlow.value.map { it.id }.toSet())
        assertTrue(workspace.togglePinTab(pinned))
        assertTrue(workspace.canCloseContext(pinned))
        assertTrue(workspace.closeTab(pinned))
        workspace.close()
    }

    @Test
    fun `pins form a leading section and outside jumps never overwrite pinned browsers`() = smoke { scope ->
        val workspace = DriveWorkspace(PikoDriveRepository(FakePikPakServer().provider(), MemoryPreferences()), backgroundScope = scope)
        val first = workspace.activeTabId.value
        val second = workspace.openTab(listOf(DriveLibrary.STARRED.crumb))
        assertTrue(workspace.togglePinTab(second))
        assertEquals(second, workspace.contextsFlow.value.first().id)
        assertTrue(workspace.togglePinTab(first))
        assertEquals(listOf(second, first), workspace.tabsFlow.value.map { it.id })
        assertTrue(workspace.moveContext(second, 100))
        assertEquals(listOf(first, second), workspace.tabsFlow.value.map { it.id })
        // Dragging across the boundary is clamped to the appropriate section.
        val ordinary = workspace.openTab(listOf(root))
        workspace.moveContext(ordinary, 0)
        assertEquals(ordinary, workspace.contextsFlow.value.last().id)
        workspace.closeTab(ordinary)
        val pinnedStacks = workspace.tabsFlow.value.associate { it.id to it.stack }
        val libraryEntry = assertNotNull(workspace.pushLibrary(DriveLibrary.RECENT))
        assertFalse(workspace.isTabPinned(libraryEntry.tabId))
        assertNotEquals(first, libraryEntry.tabId)
        pinnedStacks.forEach { (id, stack) -> assertEquals(stack, workspace.tabsFlow.value.first { it.id == id }.stack) }
        assertTrue(workspace.togglePinTab(libraryEntry.tabId))
        val beforeEntry = workspace.tabsFlow.value.associate { it.id to it.stack }
        val target = listOf(root, PikoPathBreadcrumb("outside-target", "Target"))
        val token = workspace.enterPrimaryWithToken(target)
        assertFalse(workspace.isTabPinned(token.tabId))
        beforeEntry.forEach { (id, stack) -> assertEquals(stack, workspace.tabsFlow.value.first { it.id == id }.stack) }
        workspace.close()
    }

    @Test
    fun `saved tabs restore their fixed state even before the pin ledger was flushed`() = smoke { scope ->
        val server = FakePikPakServer()
        val provider = server.provider()
        val cache = MemoryCacheStore()
        val repository = PikoDriveRepository(provider, MemoryPreferences())
        val first = DriveWorkspace(repository, cache, scope)
        val id = first.openTab(listOf(DriveLibrary.STARRED.crumb))
        assertTrue(first.togglePinTab(id))
        val pinId = first.tabsFlow.value.first { it.id == id }.pinId!!
        val account = provider.currentClient.value!!.account
        val key = "drive-tabs-" + account.replace(Regex("[^A-Za-z0-9._@-]"), "_") + ".json"
        while (cache.read(key)?.contains(pinId) != true) delay(20)
        first.close()
        val restored = DriveWorkspace(repository, cache, scope)
        assertTrue(restored.restoreLocation())
        assertTrue(restored.isTabPinned(id))
        assertEquals(id, restored.tabsFlow.value.first().id)
        assertFalse(restored.canCloseContext(id))
        assertEquals(pinId, restored.pinnedTabs.activeRecords().single().pinId)
        restored.close()
    }

    @Test
    fun `sessions and import previews cannot be pinned`() = smoke { scope ->
        val workspace = DriveWorkspace(PikoDriveRepository(FakePikPakServer().provider(), MemoryPreferences()), backgroundScope = scope)
        val report = workspace.openTab(listOf(DriveLibrary.DUPLICATES.crumb))
        val preview = workspace.openTab(listOf(root, PikoPathBreadcrumb(ImportPreviewLocation("", "preview").id, "Preview")))
        val draft = workspace.openImportDraftContext()
        listOf(report, preview, draft).forEach {
            assertFalse(workspace.canPinTab(it))
            assertFalse(workspace.togglePinTab(it))
        }
        workspace.close()
    }

    @Test
    fun `remote incomplete breadcrumbs are repaired without navigation history`() = smoke { scope ->
        val server = FakePikPakServer()
        val parent = server.addFolder("Parent")
        val child = server.addFolder("Child", parent.id)
        val provider = server.provider()
        val workspace = DriveWorkspace(PikoDriveRepository(provider, MemoryPreferences()), backgroundScope = scope)
        val active = workspace.activeTabId.value
        val account = provider.currentClient.value!!.account
        workspace.pinnedTabs.mergeAndSnapshot(mapOf("remote" to PinnedTabRecord(
            "remote", listOf(PinnedTabCrumb("", root.name), PinnedTabCrumb(child.id, child.name)), updatedAt = System.currentTimeMillis(),
        )), expectedAccount = account)
        awaitUntil("parent breadcrumbs repaired") {
            workspace.tabsFlow.value.firstOrNull { it.pinId == "remote" }?.stack?.map { it.id } == listOf("", parent.id, child.id)
        }
        val tab = workspace.tabsFlow.value.first { it.pinId == "remote" }
        assertEquals(FolderHistory(), tab.history)
        assertEquals(active, workspace.activeTabId.value)
        workspace.close()
    }

    private class MemoryRemote : RemoteSettingsStore {
        var text: String? = null
        override suspend fun read(account: String) = text
        override suspend fun write(account: String, text: String, stamp: Long) { this.text = text }
    }

    @Test
    fun `two devices merge pins navigation and unpin tombstones without stealing focus`() = smoke { scope ->
        val server = FakePikPakServer()
        val one = server.addFolder("One")
        val two = server.addFolder("Two")
        val three = server.addFolder("Three")
        val provider = server.provider()
        val a = DriveWorkspace(PikoDriveRepository(provider, MemoryPreferences()), backgroundScope = scope)
        val b = DriveWorkspace(PikoDriveRepository(provider, MemoryPreferences()), backgroundScope = scope)
        val aId = a.openTab(listOf(root, PikoPathBreadcrumb(one.id, one.name)))
        val bId = b.openTab(listOf(root, PikoPathBreadcrumb(two.id, two.name)))
        assertTrue(a.togglePinTab(aId))
        assertTrue(b.togglePinTab(bId))
        val remote = MemoryRemote()
        val aSync = PinnedTabSync(provider, remote, a.pinnedTabs, scope, flowOf(true))
        val bSync = PinnedTabSync(provider, remote, b.pinnedTabs, scope, flowOf(true))
        assertTrue(aSync.syncNow())
        assertTrue(bSync.syncNow())
        assertTrue(aSync.syncNow())
        awaitUntil("both devices retain two fixed directories") {
            a.tabsFlow.value.count { it.isPinned } == 2 && b.tabsFlow.value.count { it.isPinned } == 2
        }
        assertEquals(aId, a.activeTabId.value)
        assertEquals(bId, b.activeTabId.value)
        val pinId = a.tabsFlow.value.first { it.id == aId }.pinId!!
        val remoteAId = b.tabsFlow.value.first { it.pinId == pinId }.id
        val remoteHistory = b.tabsFlow.value.first { it.id == remoteAId }.history
        a.updateFolderStack(listOf(root, PikoPathBreadcrumb(three.id, three.name)))
        assertTrue(aSync.syncNow())
        assertTrue(bSync.syncNow())
        awaitUntil("pinned navigation propagates without adding history") {
            b.tabsFlow.value.first { it.id == remoteAId }.stack.last().id == three.id
        }
        assertEquals(remoteHistory, b.tabsFlow.value.first { it.id == remoteAId }.history)
        assertEquals(bId, b.activeTabId.value)
        assertTrue(a.togglePinTab(aId))
        assertTrue(aSync.syncNow())
        assertTrue(bSync.syncNow())
        assertTrue(aSync.syncNow())
        awaitUntil("remote tombstone unpins in place") { !b.isTabPinned(remoteAId) }
        assertTrue(b.tabsFlow.value.any { it.id == remoteAId })
        assertFalse(b.pinnedTabs.activeRecords().any { it.pinId == pinId })
        assertEquals(a.pinnedTabs.awaitAccountReady(provider.currentClient.value!!.account), b.pinnedTabs.awaitAccountReady(provider.currentClient.value!!.account))
        assertEquals(bId, b.activeTabId.value)
        a.close()
        b.close()
    }

    @Test
    fun `equal timestamp tombstones win and cached records remain account owned`() = smoke { scope ->
        val stamp = System.currentTimeMillis()
        val pin = PinnedTabRecord("pin", listOf(PinnedTabCrumb("", "Root")), updatedAt = stamp)
        val tombstone = pin.copy(pinned = false)
        val a = mapOf(pin.pinId to pin)
        val b = mapOf(pin.pinId to tombstone)
        assertEquals(PinnedTabs.union(a, b, stamp), PinnedTabs.union(b, a, stamp))
        assertFalse(PinnedTabs.union(a, b, stamp).getValue("pin").pinned)
        assertEquals(a, PinnedTabs.decode(PinnedTabs.encode(a)))
        assertTrue(PinnedTabs.union(emptyMap(), b, stamp + 91L * 24 * 60 * 60 * 1_000).isEmpty())
        val cache = MemoryCacheStore()
        val tabs = PinnedTabs(cache, scope, saveDelayMillis = 0)
        tabs.switchAccount("a")
        tabs.awaitAccountReady("a")
        tabs.upsert(pin.pinId, pin.crumbs)
        awaitUntil("account ledger published") { tabs.flow.value.isNotEmpty() }
        tabs.switchAccount("b")
        assertTrue(tabs.awaitAccountReady("b")!!.isEmpty())
        assertNull(tabs.mergeAndSnapshot(a, expectedAccount = "a"))
    }

    @Test
    fun `tab notes persist across restart sync across devices and decode legacy json`() = smoke { scope ->
        val legacyJson = """[{"pinId":"legacy","crumbs":[{"id":"","name":"Root"}],"order":0,"pinned":true,"updatedAt":100}]"""
        val decodedLegacy = assertNotNull(PinnedTabs.decode(legacyJson))
        assertEquals("", decodedLegacy.getValue("legacy").note)

        val server = FakePikPakServer()
        val folder = server.addFolder("Projects")
        val provider = server.provider()
        val cache = MemoryCacheStore()
        val repository = PikoDriveRepository(provider, MemoryPreferences())
        val first = DriveWorkspace(repository, cache, scope)
        val pinnedTab = first.openTab(listOf(root, PikoPathBreadcrumb(folder.id, folder.name)))
        val plainTab = first.openTab(listOf(DriveLibrary.STARRED.crumb))
        assertTrue(first.togglePinTab(pinnedTab))
        assertTrue(first.setTabNote(pinnedTab, "  Work assets  "))
        assertTrue(first.setTabNote(plainTab, "Quick check"))
        assertEquals("Work assets", first.tabsFlow.value.first { it.id == pinnedTab }.note)
        assertEquals("Work assets", first.tabsFlow.value.first { it.id == pinnedTab }.displayTitle)
        assertEquals("Quick check", first.tabsFlow.value.first { it.id == plainTab }.note)
        assertEquals("Quick check", first.tabsFlow.value.first { it.id == plainTab }.displayTitle)
        assertEquals("Work assets", first.pinnedTabs.activeRecords().single().note)

        first.flushPersistence()
        val pinId = first.tabsFlow.value.first { it.id == pinnedTab }.pinId!!
        val remote = MemoryRemote()
        val aSync = PinnedTabSync(provider, remote, first.pinnedTabs, scope, flowOf(true))
        assertTrue(aSync.syncNow())

        val peer = DriveWorkspace(PikoDriveRepository(provider, MemoryPreferences()), backgroundScope = scope)
        val bSync = PinnedTabSync(provider, remote, peer.pinnedTabs, scope, flowOf(true))
        assertTrue(bSync.syncNow())
        awaitUntil("pinned tab note synced to peer") {
            peer.tabsFlow.value.firstOrNull { it.pinId == pinId }?.note == "Work assets"
        }

        // Clearing note propagates and persists cleanly
        assertTrue(first.setTabNote(plainTab, "   "))
        assertEquals("", first.tabsFlow.value.first { it.id == plainTab }.note)
        assertEquals(first.tabsFlow.value.first { it.id == plainTab }.title, first.tabsFlow.value.first { it.id == plainTab }.displayTitle)
        first.flushPersistence()
        first.close()

        val restored = DriveWorkspace(repository, cache, scope)
        assertTrue(restored.restoreLocation())
        assertEquals("Work assets", restored.tabsFlow.value.first { it.id == pinnedTab }.note)
        assertEquals("", restored.tabsFlow.value.first { it.id == plainTab }.note)
        restored.close()
        peer.close()
    }

    @Test
    fun `restoreLocation waits for pinned tabs before switching active tab and contexts`() = smoke { scope ->
        val server = FakePikPakServer()
        val provider = server.provider()
        val repository = PikoDriveRepository(provider, MemoryPreferences())
        val backing = MemoryCacheStore()
        val initial = DriveWorkspace(repository, backing, scope)
        val savedTabId = initial.openTab(listOf(root, PikoPathBreadcrumb("folder-1", "Folder 1")))
        initial.closeTab(initial.tabsFlow.value.first { it.id != savedTabId }.id)
        initial.flushPersistence()
        initial.close()

        val pinnedReadEntered = CompletableDeferred<Unit>()
        val allowPinnedRead = CompletableDeferred<Unit>()
        val gatedCache = object : PikoCacheStore by backing {
            override suspend fun read(key: String): String? {
                if (key.startsWith("pinned-tabs-")) {
                    pinnedReadEntered.complete(Unit)
                    allowPinnedRead.await()
                }
                return backing.read(key)
            }
        }

        val restored = DriveWorkspace(repository, gatedCache, scope)
        val placeholderId = restored.activeTabId.value
        assertNotEquals(savedTabId, placeholderId)
        val restoreJob = scope.async { restored.restoreLocation() }
        pinnedReadEntered.await()
        repeat(5) { yield() }

        // While waiting for pinned tabs, activeTabId/contexts/tabsFlow must remain on the placeholder tab
        // so the hosting DriveScreen is not disposed mid-restore.
        assertEquals(placeholderId, restored.activeTabId.value)
        assertEquals(listOf(placeholderId), restored.contextsFlow.value.map { it.id })
        assertEquals(listOf(placeholderId), restored.tabsFlow.value.map { it.id })

        allowPinnedRead.complete(Unit)
        assertTrue(restoreJob.await())
        assertEquals(savedTabId, restored.activeTabId.value)
        assertEquals(listOf(savedTabId), restored.contextsFlow.value.map { it.id })
        assertEquals(listOf(savedTabId), restored.tabsFlow.value.map { it.id })
        restored.close()
    }
}
