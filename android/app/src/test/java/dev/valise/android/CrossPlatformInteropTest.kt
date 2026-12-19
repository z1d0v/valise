package dev.valise.android

import dev.valise.android.crypto.DeviceIdentity
import dev.valise.android.crypto.EncryptedFileStore
import dev.valise.android.sync.FastCdc
import dev.valise.android.sync.FolderConfig
import dev.valise.android.sync.SyncEngine
import dev.valise.android.sync.VaultStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class CrossPlatformInteropTest {
    private fun findRustValiseBinary(): File {
        val env = System.getenv("VALISE_BIN")?.takeIf { it.isNotBlank() }?.let { File(it) }
        val candidates = listOfNotNull(
            env,
            File("../../core/target/debug/valise"),
            File("../core/target/debug/valise"),
            File("../../core/target/release/valise"),
            File("../core/target/release/valise")
        )
        return candidates.firstOrNull { it.isFile && it.canExecute() }
            ?: File("../../core/target/debug/valise")
    }

    @Test
    fun testFastCdcMatchesDeterministicChunking() {
        val dir = Files.createTempDirectory("lv-cdc-test").toFile()
        try {
            val f = File(dir, "sample.bin")
            val data = ByteArray(256 * 1024)
            var x = 0x123456789abcdef0L
            for (i in data.indices) {
                x = x * 6364136223846793005L + 1L
                data[i] = (x ushr 56).toByte()
            }
            f.writeBytes(data)
            val chunked = FastCdc.chunkFile(f)
            assertEquals(data.size.toLong(), chunked.totalSize)
            assertTrue("Expected multiple FastCDC chunks", chunked.chunks.size >= 2)
            assertEquals(FastCdc.sha256Hex(data), chunked.fileHash)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun testKotlinAndroidClientSyncsMultiMbStreamingWithLiveRustDaemon() {
        val rustBin = findRustValiseBinary()
        assertTrue("Rust binary must be built before interop test", rustBin.exists())

        val serverDataDir = Files.createTempDirectory("lv-rust-srv").toFile()
        val serverDocs = File(serverDataDir, "docs").apply { mkdirs() }
        val androidDataDir = Files.createTempDirectory("lv-kotlin-phone").toFile()
        val androidDocs = File(androidDataDir, "docs").apply { mkdirs() }

        // Seed a 3.2 MiB binary file on Rust server (50+ FastCDC chunks -> multi-batch streaming!)
        val bigPayload = ByteArray(3 * 1024 * 1024 + 200 * 1024)
        var x = 0x55aa_33cc_1122_7788L
        for (i in bigPayload.indices) {
            x = x * 6364136223846793005L + 1442695040888963407L
            bigPayload[i] = (x ushr 56).toByte()
        }
        File(serverDocs, "video_clip.bin").writeBytes(bigPayload)
        File(serverDocs, "from_omarchy_server.txt").writeText("Hello Android from Omarchy Rust daemon!")
        File(androidDocs, "from_android_phone.txt").writeText("Hello Omarchy from Android Kotlin engine!")

        val syncPort = ServerSocket(0).use { it.localPort }
        val apiPort = ServerSocket(0).use { it.localPort }

        val addProc = ProcessBuilder(
            rustBin.absolutePath,
            "--data-dir", serverDataDir.absolutePath,
            "folder", "add", "documents", serverDocs.absolutePath
        ).redirectErrorStream(true).start()
        assertEquals(0, addProc.waitFor())

        val daemonProc = ProcessBuilder(
            rustBin.absolutePath,
            "--data-dir", serverDataDir.absolutePath,
            "daemon",
            "--name", "omarchy-test-server",
            "--port", syncPort.toString(),
            "--api-port", apiPort.toString(),
            "--open-pairing"
        ).redirectErrorStream(true).start()

        try {
            var ready = false
            for (i in 0 until 40) {
                try {
                    java.net.Socket("127.0.0.1", syncPort).close()
                    ready = true
                    break
                } catch (_: Exception) {
                    Thread.sleep(100)
                }
            }
            assertTrue("Rust daemon failed to listen on port $syncPort", ready)

            val phoneIdentity = DeviceIdentity.loadOrGeneratePair(androidDataDir)
            val phoneStore = VaultStore(File(androidDataDir, "vault_state.json"))
            phoneStore.upsertFolder(FolderConfig("documents", "Documents", androidDocs.absolutePath, true))
            val engine = SyncEngine(phoneIdentity, "pixel-test-android", phoneStore)

            val progressTicks = AtomicInteger(0)
            val res1 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = true) { p ->
                if (p.active) progressTicks.incrementAndGet()
            }
            assertTrue("Expected trusted session after pairing", res1.trusted)
            assertEquals(2, res1.filesPulled)
            assertEquals(1, res1.filesPushed)
            assertTrue("Expected live progress callbacks during multi-MB streaming", progressTicks.get() > 5)
            assertArrayEquals(bigPayload, File(androidDocs, "video_clip.bin").readBytes())
            assertEquals("Hello Android from Omarchy Rust daemon!", File(androidDocs, "from_omarchy_server.txt").readText())
            assertEquals("Hello Omarchy from Android Kotlin engine!", File(serverDocs, "from_android_phone.txt").readText())

            // Pinned-key follow-up edit from Android -> Rust
            Thread.sleep(30)
            File(androidDocs, "from_omarchy_server.txt").writeText("Updated on Android over Wi-Fi Direct!")
            val res2 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = false)
            assertTrue(res2.trusted)
            assertEquals("Updated on Android over Wi-Fi Direct!", File(serverDocs, "from_omarchy_server.txt").readText())
        } finally {
            daemonProc.destroyForcibly()
            daemonProc.waitFor()
            serverDataDir.deleteRecursively()
            androidDataDir.deleteRecursively()
        }
    }

    @Test
    fun testRustClientSyncsWithKotlinAndroidServerMode() {
        val rustBin = findRustValiseBinary()
        assertTrue("Rust binary must be built before interop test", rustBin.exists())

        val pcDataDir = Files.createTempDirectory("lv-rust-pc").toFile()
        val pcNotes = File(pcDataDir, "notes").apply { mkdirs() }
        val phoneDataDir = Files.createTempDirectory("lv-kotlin-srv").toFile()
        val phoneNotes = File(phoneDataDir, "notes").apply { mkdirs() }

        File(pcNotes, "pc_note.md").writeText("Written on Omarchy PC")
        File(phoneNotes, "phone_note.md").writeText("Written on Android BG Service")

        val phoneIdentity = DeviceIdentity.loadOrGeneratePair(phoneDataDir)
        val phoneStore = VaultStore(File(phoneDataDir, "vault_state.json"))
        phoneStore.upsertFolder(FolderConfig("notes", "Notes", phoneNotes.absolutePath, true))
        val phoneEngine = SyncEngine(phoneIdentity, "android-bg-server", phoneStore)

        val ss = ServerSocket(0)
        val phonePort = ss.localPort
        var serverErr: Throwable? = null
        val srvThread = Thread {
            try {
                ss.accept().use { sock ->
                    phoneEngine.handleIncomingSession(sock, pairingModeOpen = true)
                }
            } catch (t: Throwable) {
                serverErr = t
            }
        }
        srvThread.start()

        try {
            // Register folder on Rust PC and dial Android server via `lanvault sync --pair`
            val addProc = ProcessBuilder(
                rustBin.absolutePath,
                "--data-dir", pcDataDir.absolutePath,
                "folder", "add", "notes", pcNotes.absolutePath
            ).redirectErrorStream(true).start()
            assertEquals(0, addProc.waitFor())

            val syncProc = ProcessBuilder(
                rustBin.absolutePath,
                "--data-dir", pcDataDir.absolutePath,
                "sync", "127.0.0.1:$phonePort", "--name", "omarchy-pc", "--pair"
            ).redirectErrorStream(true).start()
            val out = syncProc.inputStream.bufferedReader().readText()
            val code = syncProc.waitFor()
            srvThread.join(10_000)

            if (serverErr != null) throw AssertionError("Android server error", serverErr)
            assertEquals("Rust sync failed: $out", 0, code)
            assertEquals("Written on Android BG Service", File(pcNotes, "phone_note.md").readText())
            assertEquals("Written on Omarchy PC", File(phoneNotes, "pc_note.md").readText())
        } finally {
            ss.close()
            pcDataDir.deleteRecursively()
            phoneDataDir.deleteRecursively()
        }
    }

    @Test
    fun testAndroidProtonStyleCatalogAndOnDemandFetchFromRustVault() {
        val rustBin = findRustValiseBinary()
        assertTrue("Rust binary must be built before interop test", rustBin.exists())

        val srvData = Files.createTempDirectory("lv-srv-vault").toFile()
        val srvVault = File(srvData, "vault").apply { mkdirs() }
        val phoneData = Files.createTempDirectory("lv-phone-vault").toFile()
        val phoneVault = File(phoneData, "vault").apply { mkdirs() }

        File(srvVault, "Docs").mkdirs()
        File(srvVault, "Videos").mkdirs()
        File(srvVault, "Docs/report.txt").writeText("Quarterly Report Q4")
        File(srvVault, "Videos/movie.bin").writeBytes(ByteArray(300_000) { (it % 251).toByte() })

        val syncPort = ServerSocket(0).use { it.localPort }
        val apiPort = ServerSocket(0).use { it.localPort }

        assertEquals(
            0,
            ProcessBuilder(rustBin.absolutePath, "--data-dir", srvData.absolutePath, "folder", "add", "vault", srvVault.absolutePath)
                .redirectErrorStream(true).start().waitFor()
        )

        val daemon = ProcessBuilder(
            rustBin.absolutePath, "--data-dir", srvData.absolutePath,
            "daemon", "--name", "omarchy-server", "--port", syncPort.toString(), "--api-port", apiPort.toString(), "--open-pairing"
        ).redirectErrorStream(true).start()

        try {
            var ready = false
            for (i in 0 until 40) {
                try {
                    java.net.Socket("127.0.0.1", syncPort).close()
                    ready = true
                    break
                } catch (_: Exception) {
                    Thread.sleep(100)
                }
            }
            assertTrue(ready)

            val phoneId = DeviceIdentity.loadOrGeneratePair(phoneData)
            val phoneStore = VaultStore(File(phoneData, "state.json"))
            phoneStore.upsertFolder(FolderConfig("vault", "My Files", phoneVault.absolutePath, true))
            val engine = SyncEngine(phoneId, "android-phone", phoneStore)

            // 1. Initial selective catalog sync: browsable tree arrives, ZERO bulk downloads!
            val r1 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = true, selectiveCatalogOnly = true)
            assertTrue(r1.trusted)
            assertEquals(0, r1.filesPulled)

            val rootItems = engine.browseDrive("")
            assertEquals(listOf("Docs", "Videos"), rootItems.map { it.name })
            val docsItems = engine.browseDrive("Docs")
            assertEquals(1, docsItems.size)
            assertEquals("report.txt", docsItems[0].name)
            assertTrue(!docsItems[0].isCached)

            // 2. User taps Docs/report.txt -> on-demand download of ONLY that file!
            val r2 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = false, selectiveCatalogOnly = true, onlyRelPath = "Docs/report.txt")
            assertEquals(1, r2.filesPulled)
            assertEquals("Quarterly Report Q4", File(phoneVault, "Docs/report.txt").readText())
            assertTrue(!File(phoneVault, "Videos/movie.bin").exists())

            // 3. User marks Videos folder "Available offline" -> next sync pulls it automatically!
            phoneStore.setPinned("Videos", true)
            val r3 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = false, selectiveCatalogOnly = true)
            assertEquals(1, r3.filesPulled)
            assertEquals(300_000L, File(phoneVault, "Videos/movie.bin").length())
        } finally {
            daemon.destroyForcibly()
            daemon.waitFor()
            srvData.deleteRecursively()
            phoneData.deleteRecursively()
        }
    }

    @Test
    fun testEncryptedAndroidCacheRoundtripWithLiveRustDaemon() {
        val rustBin = findRustValiseBinary()
        assertTrue("Rust binary must be built before interop test", rustBin.exists())

        val srvData = Files.createTempDirectory("lv-enc-srv").toFile()
        val srvVault = File(srvData, "vault").apply { mkdirs() }
        val phoneData = Files.createTempDirectory("lv-enc-phone").toFile()
        val phoneVault = File(phoneData, "vault").apply { mkdirs() }

        val secretFromServer = "TOP-SECRET-PASSPORT-SCAN-99887766"
        val secretFromPhone = "PRIVATE-MOBILE-NOTE-55443322"
        File(srvVault, "passport.txt").writeText(secretFromServer)

        val syncPort = ServerSocket(0).use { it.localPort }
        val apiPort = ServerSocket(0).use { it.localPort }
        assertEquals(
            0,
            ProcessBuilder(rustBin.absolutePath, "--data-dir", srvData.absolutePath, "folder", "add", "vault", srvVault.absolutePath)
                .redirectErrorStream(true).start().waitFor()
        )
        val daemon = ProcessBuilder(
            rustBin.absolutePath, "--data-dir", srvData.absolutePath,
            "daemon", "--name", "omarchy-srv", "--port", syncPort.toString(), "--api-port", apiPort.toString(), "--open-pairing"
        ).redirectErrorStream(true).start()

        try {
            var ready = false
            for (i in 0 until 40) {
                try {
                    java.net.Socket("127.0.0.1", syncPort).close()
                    ready = true
                    break
                } catch (_: Exception) {
                    Thread.sleep(100)
                }
            }
            assertTrue(ready)

            val phoneId = DeviceIdentity.loadOrGeneratePair(phoneData)
            val fileCrypto = EncryptedFileStore.loadOrCreateFileBacked(phoneData)
            val phoneStore = VaultStore(File(phoneData, "state.json"))
            phoneStore.upsertFolder(FolderConfig("vault", "My Files", phoneVault.absolutePath, true))

            // Write an encrypted file on Android before syncing
            fileCrypto.writeEncryptedFromStream(secretFromPhone.byteInputStream(), File(phoneVault, "mobile_note.txt"))

            val engine = SyncEngine(phoneId, "pixel-encrypted", phoneStore, fileCrypto)
            val r = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = true, selectiveCatalogOnly = false)
            assertTrue(r.trusted)
            assertEquals(1, r.filesPulled)
            assertEquals(1, r.filesPushed)

            // 1. On Android disk: file MUST be encrypted (starts with "VLS1" magic, zero plaintext!)
            val rawDiskBytes = File(phoneVault, "passport.txt").readBytes()
            assertTrue("Android file must start with VLS1 magic", String(rawDiskBytes, 0, 4) == "VLS1")
            assertTrue("Plaintext must NOT exist on Android disk!", !String(rawDiskBytes).contains(secretFromServer))

            // 2. Decrypting in RAM restores exact original bytes
            assertEquals(secretFromServer, String(fileCrypto.readDecryptedBytes(File(phoneVault, "passport.txt"))))

            // 3. Rust server received decrypted plaintext from Android's encrypted cache cleanly!
            assertEquals(secretFromPhone, File(srvVault, "mobile_note.txt").readText())
        } finally {
            daemon.destroyForcibly()
            daemon.waitFor()
            srvData.deleteRecursively()
            phoneData.deleteRecursively()
        }
    }

    @Test
    fun testEmptyFoldersSyncBidirectionallyBetweenRustAndAndroid() {
        val rustBin = findRustValiseBinary()
        assertTrue("Rust binary must be built before interop test", rustBin.exists())

        val srvData = Files.createTempDirectory("lv-dir-srv").toFile()
        val srvVault = File(srvData, "vault").apply { mkdirs() }
        val phoneData = Files.createTempDirectory("lv-dir-phone").toFile()
        val phoneVault = File(phoneData, "vault").apply { mkdirs() }

        // Empty folders on both sides
        File(srvVault, "Taxes/2026").mkdirs()
        File(phoneVault, "PhoneEmpty").mkdirs()

        val syncPort = ServerSocket(0).use { it.localPort }
        val apiPort = ServerSocket(0).use { it.localPort }
        assertEquals(
            0,
            ProcessBuilder(rustBin.absolutePath, "--data-dir", srvData.absolutePath, "folder", "add", "vault", srvVault.absolutePath)
                .redirectErrorStream(true).start().waitFor()
        )
        val daemon = ProcessBuilder(
            rustBin.absolutePath, "--data-dir", srvData.absolutePath,
            "daemon", "--name", "omarchy-srv", "--port", syncPort.toString(), "--api-port", apiPort.toString(), "--open-pairing"
        ).redirectErrorStream(true).start()

        try {
            var ready = false
            for (i in 0 until 40) {
                try {
                    java.net.Socket("127.0.0.1", syncPort).close()
                    ready = true
                    break
                } catch (_: Exception) {
                    Thread.sleep(100)
                }
            }
            assertTrue(ready)

            val phoneId = DeviceIdentity.loadOrGeneratePair(phoneData)
            val phoneStore = VaultStore(File(phoneData, "state.json"))
            phoneStore.upsertFolder(FolderConfig("vault", "My Files", phoneVault.absolutePath, true))
            val engine = SyncEngine(phoneId, "android-phone", phoneStore)

            val r = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = true, selectiveCatalogOnly = true)
            assertTrue(r.trusted)

            // Rust empty folder Taxes/2026 arrived on Android and is browsable!
            assertTrue(File(phoneVault, "Taxes/2026").isDirectory)
            assertEquals(listOf("PhoneEmpty", "Taxes"), engine.browseDrive("").map { it.name })
            assertEquals(listOf("2026"), engine.browseDrive("Taxes").map { it.name })

            // Android empty folder PhoneEmpty arrived on Rust!
            assertTrue(File(srvVault, "PhoneEmpty").isDirectory)
        } finally {
            daemon.destroyForcibly()
            daemon.waitFor()
            srvData.deleteRecursively()
            phoneData.deleteRecursively()
        }
    }

    @Test
    fun testRenameAndMoveSyncCleanlyBetweenAndroidAndRust() {
        val rustBin = findRustValiseBinary()
        assertTrue("Rust binary must be built before interop test", rustBin.exists())

        val srvData = Files.createTempDirectory("lv-mv-srv").toFile()
        val srvVault = File(srvData, "vault").apply { mkdirs() }
        val phoneData = Files.createTempDirectory("lv-mv-phone").toFile()
        val phoneVault = File(phoneData, "vault").apply { mkdirs() }

        File(srvVault, "Inbox").mkdirs()
        File(srvVault, "Archive").mkdirs()
        File(srvVault, "Inbox/draft.txt").writeText("Quarterly board memo v1")

        val syncPort = ServerSocket(0).use { it.localPort }
        val apiPort = ServerSocket(0).use { it.localPort }
        assertEquals(
            0,
            ProcessBuilder(rustBin.absolutePath, "--data-dir", srvData.absolutePath, "folder", "add", "vault", srvVault.absolutePath)
                .redirectErrorStream(true).start().waitFor()
        )
        val daemon = ProcessBuilder(
            rustBin.absolutePath, "--data-dir", srvData.absolutePath,
            "daemon", "--name", "omarchy-srv", "--port", syncPort.toString(), "--api-port", apiPort.toString(), "--open-pairing"
        ).redirectErrorStream(true).start()

        try {
            var ready = false
            for (i in 0 until 40) {
                try {
                    java.net.Socket("127.0.0.1", syncPort).close()
                    ready = true
                    break
                } catch (_: Exception) {
                    Thread.sleep(100)
                }
            }
            assertTrue(ready)

            val phoneId = DeviceIdentity.loadOrGeneratePair(phoneData)
            val phoneStore = VaultStore(File(phoneData, "state.json"))
            phoneStore.upsertFolder(FolderConfig("vault", "My Files", phoneVault.absolutePath, true))
            val engine = SyncEngine(phoneId, "android-phone", phoneStore)

            // 1. Initial catalog sync (draft.txt stays uncached on Android!)
            val r1 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = true, selectiveCatalogOnly = true)
            assertTrue(r1.trusted)
            assertTrue(!File(phoneVault, "Inbox/draft.txt").exists())

            // 2. Rename and move uncached file on Android -> sync back to Rust (zero re-download, Rust reuses local chunks!)
            val renamed = engine.renameDriveEntry("Inbox/draft.txt", "final.txt")
            assertEquals("Inbox/final.txt", renamed)
            val moved = engine.moveDriveEntry("Inbox/final.txt", "Archive")
            assertEquals("Archive/final.txt", moved)

            val r2 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = false, selectiveCatalogOnly = true)
            assertTrue(r2.trusted)

            // Rust server now has Archive/final.txt with exact content and removed Inbox/draft.txt!
            assertTrue(File(srvVault, "Archive/final.txt").isFile)
            assertEquals("Quarterly board memo v1", File(srvVault, "Archive/final.txt").readText())
            assertTrue(!File(srvVault, "Inbox/draft.txt").exists())
        } finally {
            daemon.destroyForcibly()
            daemon.waitFor()
            srvData.deleteRecursively()
            phoneData.deleteRecursively()
        }
    }
}
