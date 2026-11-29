package dev.piko.shared.data

import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.TaskPhase
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow

class SqliteTreeStoreV4RegressionTest {
    private fun fixture(block: (DesktopPikoTreeDatabaseFactory) -> Unit) {
        val dir = Files.createTempDirectory("piko-sqlite-v4-reg").toFile()
        try {
            block(DesktopPikoTreeDatabaseFactory(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun folder(id: String, parent: String = "", name: String = id) =
        FileStat(id = id, parentId = parent, name = name, kind = FileKind.FOLDER)

    private fun file(
        id: String,
        parent: String = "",
        name: String = "$id.mp4",
        size: Long = 1024L,
        hash: String = "HASH_$id",
        params: Map<String, String> = emptyMap(),
    ) = FileStat(
        id = id,
        parentId = parent,
        kind = FileKind.FILE,
        name = name,
        size = size.toString(),
        hash = hash,
        mimeType = "video/mp4",
        createdTime = "2026-01-01T00:00:00Z",
        modifiedTime = "2026-01-02T00:00:00Z",
        phase = TaskPhase.COMPLETE,
        params = params,
    )

    @Test
    fun laterCandidatePageUpdatesDurationOfEarlierSharedContent() = fixture { factory ->
        val db = factory.open("shared-content-pages")
        val index = DriveTreeIndex(database = db, ownerAccount = "shared-content-pages")
        try {
            val generation = index.beginCandidate()
            index.appendCandidate(generation, listOf(folder("d"), file("a", "d", hash = "SAME")))
            index.appendCandidate(generation, listOf(file("b", "d", hash = "SAME", params = mapOf("duration" to "12"))))
            index.commitCandidate(generation, 2048L, 100L)
            assertEquals("12000", db.scalarString("SELECT duration FROM tree_nodes WHERE generation=0 AND id='a'"))
            assertEquals(24_000L, index.sortContext().subtreeStats.getValue("d").physical.durationMillis)
        } finally {
            index.close()
        }
    }

    @Test
    fun compoundReadsKeepTheirDatabaseSnapshotAndPublishedProjection() = fixture { factory ->
        val index = DriveTreeIndex(database = factory.open("snapshot"), ownerAccount = "snapshot")
        val executor = Executors.newSingleThreadExecutor()
        try {
            index.putFiles(listOf(folder("d")))
            index.putFolderListing("d", listOf(file("a", "d", size = 10L)), complete = true)
            index.withReadState { captured ->
                assertEquals(10L, index.file("a")?.sizeBytes)
                executor.submit { index.putFiles(listOf(file("a", "d", size = 20L))) }.get(5, TimeUnit.SECONDS)
                assertEquals(10L, index.file("a")?.sizeBytes)
                index.withReadState { nested -> assertEquals(captured.revision, nested.revision) }
                assertEquals(10L, index.folderUsage("d")?.bytes)
            }
            assertEquals(20L, index.file("a")?.sizeBytes)
            assertEquals(20L, index.folderUsage("d")?.bytes)
        } finally {
            executor.shutdownNow()
            index.close()
        }
    }

    @Test
    fun inPlaceV3ToV4MigrationMigratesResumableCandidateReplacesLegacyIndexesAndPreservesData() = fixture { factory ->
        val account = "v3-migrate@piko.dev"
        // Build an exact v1.6.0 / schema_migration=3 database with live rows, content metadata,
        // instance timestamps, legacy bloated indexes, and an in-flight resumable candidate (generation=7).
        factory.open(account).use { raw ->
            raw.transaction {
                raw.execute("CREATE TABLE tree_meta (key TEXT PRIMARY KEY, value TEXT)")
                raw.execute("CREATE TABLE tree_nodes (generation INTEGER NOT NULL, id TEXT NOT NULL, parent TEXT NOT NULL, folder INTEGER NOT NULL, virtual INTEGER NOT NULL, name TEXT NOT NULL, norm_name TEXT NOT NULL, excluded INTEGER NOT NULL, bytes INTEGER NOT NULL, gcid TEXT, duration INTEGER, video INTEGER NOT NULL, payload TEXT NOT NULL, seq INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(generation,id))")
                raw.execute("CREATE INDEX tree_parent ON tree_nodes(generation,parent)")
                raw.execute("CREATE INDEX tree_content_key ON tree_nodes(gcid,bytes)")
                raw.execute("CREATE INDEX tree_folders ON tree_nodes(generation,folder)")
                raw.execute("CREATE INDEX tree_parent_folders ON tree_nodes(generation,parent,id) WHERE folder=1")
                raw.execute("CREATE INDEX tree_search ON tree_nodes(generation,excluded,norm_name,id,folder)")
                raw.execute("CREATE INDEX tree_names ON tree_nodes(generation,name)")
                raw.execute("CREATE INDEX tree_space_files ON tree_nodes(generation,parent,folder,excluded,bytes DESC)")
                raw.execute("CREATE TABLE tree_content (gcid TEXT NOT NULL, bytes INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(gcid,bytes))")
                raw.execute("CREATE TABLE tree_instances (id TEXT PRIMARY KEY, original_created INTEGER NOT NULL)")
                raw.execute("CREATE TABLE tree_restores (id TEXT PRIMARY KEY, gcid TEXT NOT NULL, bytes INTEGER NOT NULL, original_created INTEGER NOT NULL)")
                raw.execute("CREATE TABLE tree_coverage (id TEXT PRIMARY KEY, dirty INTEGER NOT NULL, seq INTEGER NOT NULL)")
                raw.execute("CREATE TABLE tree_vault (generation INTEGER NOT NULL, folder TEXT NOT NULL, id TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(generation,folder,id))")
                raw.execute("CREATE TABLE tree_vault_revision (folder TEXT PRIMARY KEY, seq INTEGER NOT NULL)")
                raw.execute("CREATE TABLE tree_vault_state (generation INTEGER NOT NULL, folder TEXT NOT NULL, manifest_id TEXT, PRIMARY KEY(generation,folder))")
                raw.execute("CREATE TABLE tree_deleted (id TEXT PRIMARY KEY, seq INTEGER NOT NULL)")
                raw.execute("CREATE INDEX tree_deleted_seq ON tree_deleted(seq)")
                raw.execute("CREATE TABLE tree_delta (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
                raw.execute("CREATE TABLE tree_overrides (id TEXT PRIMARY KEY, name TEXT, name_seq INTEGER NOT NULL DEFAULT 0, parent TEXT, parent_seq INTEGER NOT NULL DEFAULT 0)")
                raw.execute("CREATE TABLE tree_aggregate (folder TEXT NOT NULL, virtual INTEGER NOT NULL, bytes INTEGER NOT NULL, count INTEGER NOT NULL, duration INTEGER NOT NULL, known INTEGER NOT NULL, unknown INTEGER NOT NULL, PRIMARY KEY(folder,virtual))")
                raw.execute("CREATE TABLE tree_sources (id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
                raw.execute("CREATE TABLE tree_subtree (folder TEXT PRIMARY KEY, payload TEXT NOT NULL, usage_bytes INTEGER NOT NULL, usage_count INTEGER NOT NULL)")
                raw.execute("CREATE TABLE tree_direct_usage (folder TEXT PRIMARY KEY, bytes INTEGER NOT NULL, count INTEGER NOT NULL)")
                raw.execute("CREATE TABLE tree_legacy_sources(generation INTEGER NOT NULL,id INTEGER NOT NULL,value TEXT NOT NULL,PRIMARY KEY(generation,id))")
                raw.execute("CREATE TABLE tree_legacy_refs(generation INTEGER NOT NULL,id TEXT NOT NULL,ref INTEGER NOT NULL,PRIMARY KEY(generation,id))")
                raw.execute("CREATE TABLE tree_legacy_instances(generation INTEGER NOT NULL,id TEXT NOT NULL,created INTEGER NOT NULL,PRIMARY KEY(generation,id))")
                raw.execute("CREATE TABLE tree_legacy_content(generation INTEGER NOT NULL,gcid TEXT NOT NULL,bytes INTEGER NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(generation,gcid,bytes))")

                raw.execute("INSERT INTO tree_meta VALUES ('owner_account', ?)", listOf(account))
                raw.execute("INSERT INTO tree_meta VALUES ('schema_version', '1')")
                raw.execute("INSERT INTO tree_meta VALUES ('schema_migration', '3')")
                raw.execute("INSERT INTO tree_meta VALUES ('aggregate_version', '2')")
                raw.execute("INSERT INTO tree_meta VALUES ('complete', 'false')")
                raw.execute("INSERT INTO tree_meta VALUES ('sequence', '5')")
                raw.execute("INSERT INTO tree_meta VALUES ('candidate_resume_gen', '7')")
                raw.execute("INSERT INTO tree_meta VALUES ('candidate_resume_token', 'tok-page-2')")
                raw.execute("INSERT INTO tree_meta VALUES ('candidate_resume_first_sync', '2026-11-29T00:00:00Z')")
                raw.execute("INSERT INTO tree_meta VALUES ('candidate_resume_folders', '1')")
                raw.execute("INSERT INTO tree_meta VALUES ('candidate_resume_files', '1')")
                raw.execute("INSERT INTO tree_meta VALUES ('candidate_resume_baseline', '5')")

                val livePayload = """{"id":"live1","p":"","n":"live1.mp4","f":false,"s":"500","h":"LIVEHASH"}"""
                val stagedFolderPayload = """{"id":"d1","p":"","n":"d1","f":true,"s":"0","h":""}"""
                val stagedFilePayload = """{"id":"st1","p":"d1","n":"st1.mp4","f":false,"s":"900","h":"STAGEDHASH"}"""
                raw.execute(
                    "INSERT INTO tree_nodes VALUES (0,'live1','',0,0,'live1.mp4','live1.mp4',0,500,'LIVEHASH',15000,1,?,5)",
                    listOf(livePayload),
                )
                raw.execute(
                    "INSERT INTO tree_nodes VALUES (7,'d1','',1,0,'d1','d1',0,0,NULL,NULL,0,?,0)",
                    listOf(stagedFolderPayload),
                )
                raw.execute(
                    "INSERT INTO tree_nodes VALUES (7,'st1','d1',0,0,'st1.mp4','st1.mp4',0,900,'STAGEDHASH',NULL,1,?,0)",
                    listOf(stagedFilePayload),
                )
                raw.execute(
                    "INSERT INTO tree_content VALUES ('LIVEHASH', 500, ?)",
                    listOf("""{"durationMillis":15000}"""),
                )
                raw.execute("INSERT INTO tree_instances VALUES ('live1', 1700000000000)")
            }
        }

        // Open with v4 SqliteTreeStore: must migrate in-place without dropping tables.
        val db = factory.open(account)
        val index = DriveTreeIndex(database = db, ownerAccount = account)
        try {
            assertEquals("4", db.scalarString("SELECT value FROM tree_meta WHERE key='schema_migration'"))
            // Legacy indexes dropped & replaced.
            assertNull(db.scalarString("SELECT name FROM sqlite_master WHERE type='index' AND name='tree_names'"))
            assertNull(db.scalarString("SELECT name FROM sqlite_master WHERE type='index' AND name='tree_folders'"))
            assertNotNull(db.scalarString("SELECT name FROM sqlite_master WHERE type='index' AND name='tree_excluded'"))
            val stagingSql = assertNotNull(db.scalarString("SELECT sql FROM sqlite_master WHERE type='table' AND name='tree_staging_nodes'"))
            assertTrue(stagingSql.contains("WITHOUT ROWID", ignoreCase = true))
            val contentKeySql = assertNotNull(db.scalarString("SELECT sql FROM sqlite_master WHERE type='index' AND name='tree_content_key'"))
            assertTrue(contentKeySql.contains("WHERE generation=0 AND gcid IS NOT NULL", ignoreCase = true))

            // Generation > 0 rows moved out of tree_nodes into tree_staging_nodes.
            assertEquals("0", db.scalarString("SELECT COUNT(*) FROM tree_nodes WHERE generation>0"))
            assertEquals("2", db.scalarString("SELECT COUNT(*) FROM tree_staging_nodes WHERE generation=7"))

            // Existing live row, content metadata, and instance timestamp preserved.
            assertEquals(15_000L, index.contentMetadata(ContentKey("LIVEHASH", 500L))?.durationMillis)
            assertEquals(1_700_000_000_000L, index.originalCreatedAtMillis("live1"))
            assertEquals("live1", index.file("live1")?.id)

            // Resumable candidate survived migration and can commit cleanly.
            val resumed = assertNotNull(index.resumableCandidate())
            assertEquals(7L, resumed.generation)
            assertEquals("tok-page-2", resumed.pageToken)
            index.appendCandidate(resumed.generation, listOf(file("st2", "d1", size = 300L)))
            index.commitCandidate(resumed.generation, usageBytes = 1200L, syncedAtMillis = 999L, syncCursor = "c-v4")
            assertTrue(index.isComplete)
            assertNotNull(index.file("st1"))
            assertNotNull(index.file("st2"))
            assertEquals(1200L, index.folderUsage("")?.bytes)
        } finally {
            index.close()
        }
    }

    @Test
    fun explainQueryPlanVerifiesPartialAndCoveringIndexesOnHotQueries() = fixture { factory ->
        val db = factory.open("eqp-test")
        val index = DriveTreeIndex(database = db, ownerAccount = "eqp-test")
        try {
            val gen = index.beginCandidate()
            index.appendCandidate(
                gen,
                listOf(
                    folder("d1"),
                    file("f1", "d1", size = 2000L, hash = "GCID1"),
                    file("m1", "d1", name = ".piko-vault-1.json", size = 100L, hash = "MHASH"),
                ),
            )
            index.commitCandidate(gen, 2100L, 1000L)

            fun explain(sql: String, args: List<Any?> = emptyList()): String = buildString {
                db.query("EXPLAIN QUERY PLAN $sql", args).use { c ->
                    while (c.next()) {
                        appendLine(c.string(3).orEmpty())
                    }
                }
            }

            val putContentSelectPlan = explain(
                "SELECT DISTINCT parent FROM tree_nodes WHERE generation=0 AND gcid IS NOT NULL AND gcid=? AND bytes=?",
                listOf("GCID1", 2000L),
            )
            assertTrue(putContentSelectPlan.contains("tree_content_key"), "Expected tree_content_key in:\n$putContentSelectPlan")

            val putContentUpdatePlan = explain(
                "UPDATE tree_nodes SET duration=? WHERE generation=0 AND gcid IS NOT NULL AND gcid=? AND bytes=?",
                listOf(5000L, "GCID1", 2000L),
            )
            assertTrue(putContentUpdatePlan.contains("tree_content_key"), "Expected tree_content_key in:\n$putContentUpdatePlan")

            val childrenPlan = explain(
                "SELECT payload,duration FROM tree_nodes WHERE generation=0 AND parent=?",
                listOf("d1"),
            )
            assertTrue(childrenPlan.contains("tree_parent"), "Expected tree_parent in:\n$childrenPlan")

            val spacePlan = explain(
                "SELECT id,virtual,name,bytes FROM tree_nodes WHERE generation=0 AND parent=? AND folder=0 AND excluded=0 AND bytes>0 ORDER BY bytes DESC LIMIT ?",
                listOf("d1", 24),
            )
            assertTrue(spacePlan.contains("tree_space_files"), "Expected tree_space_files in:\n$spacePlan")
            assertFalse(spacePlan.contains("USE TEMP B-TREE FOR ORDER BY"), "Unexpected temp sort in:\n$spacePlan")

            val searchPlan = explain("SELECT id,norm_name,folder FROM tree_nodes WHERE generation=0 AND excluded=0")
            assertTrue(searchPlan.contains("COVERING INDEX tree_search"), "Expected covering tree_search in:\n$searchPlan")

            val foldersPlan = explain("SELECT payload FROM tree_nodes WHERE generation=0 AND folder=1")
            assertTrue(foldersPlan.contains("tree_parent_folders"), "Expected tree_parent_folders in:\n$foldersPlan")

            val manifestsPlan = explain("SELECT payload FROM tree_nodes WHERE generation=0 AND excluded=1 AND name LIKE '.piko-vault-%'")
            assertTrue(manifestsPlan.contains("tree_excluded"), "Expected tree_excluded in:\n$manifestsPlan")
        } finally {
            index.close()
        }
    }

    @Test
    fun midSyncPutContentDurationUpdateSurvivesCandidateCommitBothInProcessAndAcrossRestart() = fixture { factory ->
        val account = "mid-sync-duration"
        // Case 1: In-process duration probe arriving between appendCandidate and commitCandidate.
        var index = DriveTreeIndex(database = factory.open(account), ownerAccount = account)
        try {
            val seed = index.beginCandidate()
            index.appendCandidate(seed, listOf(folder("d1"), file("v1", "d1", size = 5000L, hash = "VH1")))
            index.commitCandidate(seed, 5000L, 100L)
            assertNull(index.file("v1")?.params?.get("duration"))

            val shadow = index.beginCandidate()
            index.appendCandidate(shadow, listOf(folder("d1"), file("v1", "d1", size = 5000L, hash = "VH1")))

            // Duration probed mid-sync after v1 was already staged with NULL duration.
            index.observeContentMetadata(ContentKey("VH1", 5000L), ContentMetadata(durationMillis = 91_000L))

            val changed = index.commitCandidate(shadow, 5000L, 200L)
            assertEquals(91.0, index.file("v1")?.params?.get("duration")?.toDoubleOrNull())
            assertEquals(91_000L, index.sortContext().subtreeStats.getValue("d1").physical.durationMillis)
            assertEquals(91_000L, index.contentMetadata(ContentKey("VH1", 5000L))?.durationMillis)
            // Live row already had 91_000 from putContent, so after reconciliation live == staged -> no spurious churn.
            assertTrue(changed.isEmpty() || "d1" in changed)
        } finally {
            index.close()
        }

        // Case 2: Crash-resumed candidate where duration was probed before restart.
        val resumeAcct = "mid-sync-duration-resume"
        index = DriveTreeIndex(database = factory.open(resumeAcct), ownerAccount = resumeAcct)
        try {
            val gen = index.beginCandidate()
            index.appendCandidate(
                gen,
                listOf(folder("d1"), file("v2", "d1", size = 6000L, hash = "VH2")),
                DriveTreeIndex.CandidateResumeCheckpoint(gen, "page-2", "2026-11-29T00:00:00Z", 1, 1),
            )
            // Probe duration before simulated crash.
            index.observeContentMetadata(ContentKey("VH2", 6000L), ContentMetadata(durationMillis = 44_000L))
            index.close()

            // Reopen and finish candidate commit.
            index = DriveTreeIndex(database = factory.open(resumeAcct), ownerAccount = resumeAcct)
            val resumed = assertNotNull(index.resumableCandidate())
            index.appendCandidate(resumed.generation, listOf(file("v3", "d1", size = 100L, hash = "VH3")))
            index.observeContentMetadata(ContentKey("VH3", 100L), ContentMetadata(durationMillis = 12_000L))
            index.commitCandidate(resumed.generation, 6000L, 300L)
            assertEquals(44.0, index.file("v2")?.params?.get("duration")?.toDoubleOrNull())
            assertEquals(56_000L, index.sortContext().subtreeStats.getValue("d1").physical.durationMillis)
        } finally {
            index.close()
        }
    }

    @Test
    fun commitCandidateNullSafeIsNotDiffHandlesNullToNonNullAndBack() = fixture { factory ->
        val db = factory.open("null-diff")
        val index = DriveTreeIndex(database = db, ownerAccount = "null-diff")
        try {
            // Seed file with empty hash (gcid=NULL) and NULL duration.
            val gen1 = index.beginCandidate()
            index.appendCandidate(gen1, listOf(folder("d1"), file("f1", "d1", size = 1000L, hash = "")))
            index.commitCandidate(gen1, 1000L, 100L)
            assertNull(db.scalarString("SELECT gcid FROM tree_nodes WHERE generation=0 AND id='f1'"))
            assertNull(db.scalarString("SELECT duration FROM tree_nodes WHERE generation=0 AND id='f1'"))

            // Shadow rebuild with identical NULL gcid & NULL duration -> 0 changed parents.
            val gen2 = index.beginCandidate()
            index.appendCandidate(gen2, listOf(folder("d1"), file("f1", "d1", size = 1000L, hash = "")))
            val changedSame = index.commitCandidate(gen2, 1000L, 200L)
            assertTrue(changedSame.isEmpty(), "Identical NULL columns must not produce false diffs: $changedSame")

            // Shadow rebuild transitions gcid NULL -> 'NEWGCID' and duration NULL -> 30_000ms.
            val gen3 = index.beginCandidate()
            index.appendCandidate(
                gen3,
                listOf(folder("d1"), file("f1", "d1", size = 1000L, hash = "NEWGCID", params = mapOf("duration" to "30"))),
            )
            val changedPopulated = index.commitCandidate(gen3, 1000L, 300L)
            assertTrue("d1" in changedPopulated, "NULL -> non-NULL transition must be detected")
            assertEquals("NEWGCID", db.scalarString("SELECT gcid FROM tree_nodes WHERE generation=0 AND id='f1'"))
            assertEquals("30000", db.scalarString("SELECT duration FROM tree_nodes WHERE generation=0 AND id='f1'"))

            // Shadow rebuild transitions gcid 'NEWGCID' -> NULL (empty hash) and duration 30000 -> NULL.
            val gen4 = index.beginCandidate()
            index.appendCandidate(gen4, listOf(folder("d1"), file("f1", "d1", size = 1000L, hash = "")))
            val changedCleared = index.commitCandidate(gen4, 1000L, 400L)
            assertTrue("d1" in changedCleared, "non-NULL -> NULL transition must be detected")
            assertNull(db.scalarString("SELECT gcid FROM tree_nodes WHERE generation=0 AND id='f1'"))
            assertNull(db.scalarString("SELECT duration FROM tree_nodes WHERE generation=0 AND id='f1'"))
        } finally {
            index.close()
        }
    }

    @Test
    fun bothAncestryRebuildAggregatesAndIncrementalListingPreserveSemanticsWithoutFullSubtreeWipe() = fixture { factory ->
        val raw = factory.open("incremental-agg")
        val executedSql = ArrayList<String>()
        val recording = object : PikoTreeDatabase by raw {
            override fun execute(sql: String, parameters: List<Any?>) {
                executedSql += sql
                raw.execute(sql, parameters)
            }
        }
        val index = DriveTreeIndex(database = recording, ownerAccount = "incremental-agg")
        try {
            // Build topology:
            // "" -> a -> sub -> f1 (1000B)
            // "" -> b
            // "" -> untouched1..untouched20
            val seed = index.beginCandidate()
            val items = mutableListOf(folder("a"), folder("b"), folder("sub", "a"), file("f1", "sub", size = 1000L))
            for (i in 1..20) items += folder("u$i")
            index.appendCandidate(seed, items)
            index.commitCandidate(seed, 1000L, 100L)
            assertEquals(1000L, index.folderUsage("a")?.bytes)
            assertEquals(0L, index.folderUsage("b")?.bytes)

            // 1. Move folder `sub` from `a` to `b`: must update BOTH old (`a`) and new (`b`) ancestors without wiping tree_subtree.
            executedSql.clear()
            index.applyChange(DriveChange.Moved(listOf("sub"), setOf("a"), "b"))
            assertFalse(executedSql.any { it.equals("DELETE FROM tree_subtree", ignoreCase = true) }, "Incremental folder move must not wipe tree_subtree")
            val subtreeWrites = executedSql.count { it.startsWith("INSERT OR REPLACE INTO tree_subtree") }
            assertTrue(subtreeWrites <= 5, "Expected only affected ancestor writes, got $subtreeWrites")
            assertEquals(0L, index.folderUsage("a")?.bytes)
            assertEquals(1000L, index.folderUsage("b")?.bytes)
            assertEquals(1000L, index.folderUsage("")?.bytes)

            // 2. Delete `sub`: must remove `sub` row from tree_subtree and zero out `b`.
            executedSql.clear()
            index.applyChange(DriveChange.Deleted(listOf("sub"), setOf("b")))
            assertFalse(executedSql.any { it.equals("DELETE FROM tree_subtree", ignoreCase = true) }, "Incremental folder delete must not wipe tree_subtree")
            assertNull(raw.scalarString("SELECT folder FROM tree_subtree WHERE folder='sub'"))
            assertEquals(0L, index.folderUsage("b")?.bytes)
            assertEquals(0L, index.folderUsage("")?.bytes)

            // 3. Diff-only listing(): adding 1 file to folder `a` with 10 unchanged siblings only writes the 1 new row.
            val siblings = (1..10).map { file("sib$it", "a", size = 100L) }
            index.putFolderListing("a", siblings, complete = true)
            executedSql.clear()
            index.putFolderListing("a", siblings + file("sib11", "a", size = 200L), complete = true)
            val nodeWrites = executedSql.count { it.startsWith("INSERT OR REPLACE INTO tree_nodes") }
            assertEquals(1, nodeWrites, "listing() must only write changed/new rows, not unchanged siblings")
            assertFalse(executedSql.any { it.contains("tree_observed", ignoreCase = true) }, "listing() must not create TEMP TABLE tree_observed")
            assertEquals(1200L, index.folderUsage("a")?.bytes)
        } finally {
            index.close()
        }
    }

    @Test
    fun rapidAccountSwitchActivationTokenRejectsStaleOpenAndClosesSupersededDatabase() {
        val treeDir = Files.createTempDirectory("piko-token-tree").toFile()
        val workDir = Files.createTempDirectory("piko-token-work").toFile()
        val realTree = DesktopPikoTreeDatabaseFactory(treeDir)
        val realWork = DesktopPikoTreeDatabaseFactory(workDir)
        val openStarted = CountDownLatch(1)
        val allowOpenFinish = CountDownLatch(1)
        val supersededClosed = AtomicInteger(0)
        val openCalls = AtomicInteger(0)

        val gatedTreeFactory = object : PikoTreeDatabaseFactory {
            override fun open(account: String): PikoTreeDatabase {
                val callNum = openCalls.incrementAndGet()
                val db = realTree.open(account)
                if (account == "A" && callNum == 1) {
                    openStarted.countDown()
                    check(allowOpenFinish.await(10, TimeUnit.SECONDS))
                    return object : PikoTreeDatabase by db {
                        override fun close() {
                            supersededClosed.incrementAndGet()
                            db.close()
                        }
                    }
                }
                return db
            }
        }

        val provider = object : PikoClientProvider {
            override val currentClient = MutableStateFlow<PikPakClient?>(null)
        }
        val repo = PikoDriveRepository(
            provider,
            treeDatabaseFactory = gatedTreeFactory,
            durableDatabaseFactory = realWork,
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            // Start slow enterAccount("A") on worker thread.
            val tokenA1 = repo.issueActivationTokenForTest()
            val slowA1 = executor.submit { repo.enterAccountWithTokenForTest("A", tokenA1) }
            assertTrue(openStarted.await(5, TimeUnit.SECONDS))

            // While A1 is mid-open, issue newer token for B (superseding A1 immediately).
            val tokenB = repo.issueActivationTokenForTest()

            // Let slow A1 finish opening: it must detect superseded token, close its DB handle, and not publish A1.
            allowOpenFinish.countDown()
            slowA1.get(5, TimeUnit.SECONDS)
            assertEquals(1, supersededClosed.get(), "Superseded DB handle opened by A1 must be closed immediately")
            assertFalse(repo.driveTreeIndex.isPersistent, "Superseded A1 must not publish its DriveTreeIndex")

            // Now apply current token B.
            repo.enterAccountWithTokenForTest("B", tokenB)
            assertEquals("B", repo.durableStore?.currentAccount)
            repo.driveTreeIndex.putFiles(listOf(file("file-b", "", size = 42L)))
            assertEquals("file-b", repo.driveTreeIndex.file("file-b")?.id)

            // Out-of-order stale token arriving after B is active must be rejected with zero durableStore/tree side effects.
            repo.enterAccountWithTokenForTest("STALE", tokenA1)
            assertEquals("B", repo.durableStore?.currentAccount, "Stale token must not touch durableStore")
            assertEquals("file-b", repo.driveTreeIndex.file("file-b")?.id, "Stale token must not disturb active tree")

            // Switch back to A cleanly (A -> B -> A).
            repo.enterAccount("A")
            assertEquals("A", repo.durableStore?.currentAccount)
            assertNull(repo.driveTreeIndex.file("file-b"))
            repo.driveTreeIndex.putFiles(listOf(file("file-a", "", size = 84L)))
            assertEquals("file-a", repo.driveTreeIndex.file("file-a")?.id)
        } finally {
            allowOpenFinish.countDown()
            executor.shutdownNow()
            repo.enterAccount(null)
            treeDir.deleteRecursively()
            workDir.deleteRecursively()
        }
    }

    @Test
    fun treeCanonicalizerIsThreadSafeBeforeAndAfterSaturationFreeze() {
        val canonicalizer = TreeCanonicalizer(maxEntries = 128, maxCharacters = 65536)
        val threads = 8
        val executor = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val errors = AtomicInteger(0)
        try {
            val futures = (0 until threads).map { tid ->
                executor.submit {
                    try {
                        check(start.await(5, TimeUnit.SECONDS))
                        for (i in 0 until 2000) {
                            val key = "mime-${i % 200}"
                            val out = canonicalizer.canonical(key)
                            if (out != key) errors.incrementAndGet()
                        }
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(0, errors.get(), "TreeCanonicalizer had concurrent race errors")
            // Post-saturation lookup returns identical value cleanly.
            assertEquals("mime-0", canonicalizer.canonical("mime-0"))
            assertEquals("post-cap-value", canonicalizer.canonical("post-cap-value"))
        } finally {
            executor.shutdownNow()
        }
    }
}
