package dev.valise.android

import dev.valise.android.crypto.DeviceIdentity
import dev.valise.android.crypto.EncryptedFileStore
import dev.valise.android.sync.RustCoreBridge
import dev.valise.android.sync.RustVaultStore
import dev.valise.android.sync.SyncEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.valise_uniffi.MobileInboundCallback
import uniffi.valise_uniffi.MobileSyncResult
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class CrossPlatformInteropTest {

    private fun findRustValiseBinary(): File {
        val env = System.getenv("VALISE_BIN")?.takeIf { it.isNotBlank() }?.let { File(it) }
        val candidates = listOfNotNull(
            env,
            File("../../core/target/release/valise"),
            File("../core/target/release/valise"),
            File("../../core/target/debug/valise"),
            File("../core/target/debug/valise")
        )
        return candidates.firstOrNull { it.isFile && it.canExecute() }
            ?: File("../../core/target/release/valise")
    }

    private fun waitForPort(port: Int, timeoutSteps: Int = 80): Boolean {
        for (i in 0 until timeoutSteps) {
            try {
                java.net.Socket("127.0.0.1", port).close()
                return true
            } catch (_: Exception) {
                Thread.sleep(100)
            }
        }
        return false
    }

    private fun createTestAndroidEngine(
        phoneData: File,
        phoneVault: File,
        deviceName: String
    ): Triple<SyncEngine, RustVaultStore, EncryptedFileStore> {
        phoneData.mkdirs()
        phoneVault.mkdirs()
        val id = DeviceIdentity.loadOrGeneratePair(phoneData)
        val fileCrypto = EncryptedFileStore.loadOrCreateFileBacked(phoneData)
        val native = RustCoreBridge.getOrCreate(phoneData, phoneVault, deviceName, id, fileCrypto)
        val store = RustVaultStore(native, phoneVault)
        val engine = SyncEngine(native, phoneVault, fileCrypto, File(phoneData, "import_tmp"))
        return Triple(engine, store, fileCrypto)
    }

    @Test
    fun testUniFFIAndroidClientSyncsMultiMbStreamingAndVls4EncryptionWithLiveRustDaemon() {
        val rustBin = findRustValiseBinary()
        assertTrue("Rust binary must be built before interop test", rustBin.exists())

        val serverDataDir = Files.createTempDirectory("valise-rust-srv").toFile()
        val serverVault = File(serverDataDir, "vault").apply { mkdirs() }
        val phoneDataDir = Files.createTempDirectory("valise-uniffi-phone").toFile()
        val phoneVault = File(phoneDataDir, "vault").apply { mkdirs() }

        // Seed a 3.2 MiB binary file on Rust server (50+ FastCDC chunks -> multi-batch streaming)
        val bigPayload = ByteArray(3 * 1024 * 1024 + 200 * 1024)
        var x = 0x55aa_33cc_1122_7788L
        for (i in bigPayload.indices) {
            x = x * 6364136223846793005L + 1442695040888963407L
            bigPayload[i] = (x ushr 56).toByte()
        }
        val secretServerNote = "TOP-SECRET-PASSPORT-SCAN-99887766"
        val secretPhoneNote = "PRIVATE-MOBILE-NOTE-55443322"

        File(serverVault, "video_clip.bin").writeBytes(bigPayload)
        File(serverVault, "passport.txt").writeText(secretServerNote)

        val syncPort = ServerSocket(0).use { it.localPort }
        val apiPort = ServerSocket(0).use { it.localPort }

        assertEquals(
            0,
            ProcessBuilder(
                rustBin.absolutePath,
                "--data-dir", serverDataDir.absolutePath,
                "folder", "add", "vault", serverVault.absolutePath
            ).redirectErrorStream(true).start().waitFor()
        )

        val daemonProc = ProcessBuilder(
            rustBin.absolutePath,
            "--data-dir", serverDataDir.absolutePath,
            "daemon",
            "--name", "linux-test-server",
            "--port", syncPort.toString(),
            "--api-port", apiPort.toString(),
            "--open-pairing"
        ).apply { environment()["VALISE_DISABLE_MDNS"] = "1" }.redirectErrorStream(true).start()

        try {
            assertTrue("Rust daemon failed to listen on port $syncPort", waitForPort(syncPort))

            val (engine, _, fileCrypto) = createTestAndroidEngine(phoneDataDir, phoneVault, "android-uniffi-test")
            engine.importStreamToVault("mobile_note.txt", secretPhoneNote.byteInputStream())

            val progressTicks = AtomicInteger(0)
            val res1 = engine.syncWithPeer(
                host = "127.0.0.1",
                port = syncPort,
                trustPeerNow = true,
                selectiveCatalogOnly = false
            ) { p ->
                if (p.active) progressTicks.incrementAndGet()
            }

            assertTrue("Expected trusted session after pairing", res1.trusted)
            assertEquals(2, res1.filesPulled)
            assertEquals(1, res1.filesPushed)
            assertFalse("Plaintext filename must never appear on Android disk", File(phoneVault, "passport.txt").exists())

            // Verify opaque VLS4 encrypted blobs on Android disk decrypt byte-for-byte via EncryptedFileStore
            val clipBlob = engine.resolveCachedFile("video_clip.bin")
            assertNotNull("Expected opaque VLS4 blob for video_clip.bin", clipBlob)
            assertArrayEquals(bigPayload, fileCrypto.readDecryptedBytes(clipBlob!!))

            val passportBlob = engine.resolveCachedFile("passport.txt")
            assertNotNull(passportBlob)
            val rawDisk = passportBlob!!.readBytes()
            assertEquals("VLS4", String(rawDisk, 0, 4))
            assertFalse("Plaintext must never appear in VLS4 disk bytes", String(rawDisk).contains(secretServerNote))
            assertEquals(secretServerNote, String(fileCrypto.readDecryptedBytes(passportBlob)))

            // Verify Rust server received decrypted mobile note
            assertEquals(secretPhoneNote, File(serverVault, "mobile_note.txt").readText())

            // Follow-up edit on Android -> Rust (pinned identity, zero re-pairing)
            Thread.sleep(30)
            engine.importStreamToVault("passport.txt", "UPDATED-FROM-ANDROID-UNIFFI".byteInputStream())
            val res2 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = false, selectiveCatalogOnly = false)
            assertTrue(res2.trusted)
            assertEquals("UPDATED-FROM-ANDROID-UNIFFI", File(serverVault, "passport.txt").readText())
        } finally {
            daemonProc.destroyForcibly()
            daemonProc.waitFor()
            serverDataDir.deleteRecursively()
            phoneDataDir.deleteRecursively()
        }
    }

    @Test
    fun testRustClientSyncsWithUniFFIAndroidInboundListener() {
        val rustBin = findRustValiseBinary()
        assertTrue("Rust binary must be built before interop test", rustBin.exists())

        val pcDataDir = Files.createTempDirectory("valise-rust-pc").toFile()
        val pcVault = File(pcDataDir, "vault").apply { mkdirs() }
        val phoneDataDir = Files.createTempDirectory("valise-uniffi-srv").toFile()
        val phoneVault = File(phoneDataDir, "vault").apply { mkdirs() }

        File(pcVault, "pc_note.md").writeText("Written on Linux PC")

        val (engine, _, _) = createTestAndroidEngine(phoneDataDir, phoneVault, "android-inbound-srv")
        engine.importStreamToVault("phone_note.md", "Written on Android UniFFI".byteInputStream())

        val latch = CountDownLatch(1)
        val callbackResult = AtomicReference<MobileSyncResult?>(null)
        val boundPort = engine.native.startInboundListener(
            port = 0u,
            pairingOpen = true,
            progressCb = null,
            inboundCb = object : MobileInboundCallback {
                override fun onSessionComplete(result: MobileSyncResult) {
                    callbackResult.set(result)
                    latch.countDown()
                }
            }
        ).toInt()

        try {
            assertEquals(
                0,
                ProcessBuilder(
                    rustBin.absolutePath,
                    "--data-dir", pcDataDir.absolutePath,
                    "folder", "add", "vault", pcVault.absolutePath
                ).redirectErrorStream(true).start().waitFor()
            )

            val syncProc = ProcessBuilder(
                rustBin.absolutePath,
                "--data-dir", pcDataDir.absolutePath,
                "sync", "127.0.0.1:$boundPort", "--name", "linux-pc", "--pair"
            ).redirectErrorStream(true).start()
            val out = syncProc.inputStream.bufferedReader().readText()
            val code = syncProc.waitFor()

            assertEquals("Rust sync failed: $out", 0, code)
            assertTrue("Expected inbound callback firing", latch.await(5, TimeUnit.SECONDS))
            assertTrue("Inbound session should be trusted", callbackResult.get()?.trusted == true)
            assertEquals("Written on Android UniFFI", File(pcVault, "phone_note.md").readText())
            assertTrue(engine.browseDrive("").any { it.name == "pc_note.md" })
        } finally {
            engine.native.stopInboundListener()
            pcDataDir.deleteRecursively()
            phoneDataDir.deleteRecursively()
        }
    }

    @Test
    fun testUniFFIAndroidSelectiveCatalogOnDemandFetchPinningAndWipe() {
        val rustBin = findRustValiseBinary()
        assertTrue("Rust binary must be built before interop test", rustBin.exists())

        val srvData = Files.createTempDirectory("valise-sel-srv").toFile()
        val srvVault = File(srvData, "vault").apply { mkdirs() }
        val phoneData = Files.createTempDirectory("valise-sel-phone").toFile()
        val phoneVault = File(phoneData, "vault").apply { mkdirs() }

        File(srvVault, "Docs").mkdirs()
        File(srvVault, "Videos").mkdirs()
        File(srvVault, "Docs/report.txt").writeText("Quarterly Report Q4")
        val movieBytes = ByteArray(300_000) { (it % 251).toByte() }
        File(srvVault, "Videos/movie.bin").writeBytes(movieBytes)

        val syncPort = ServerSocket(0).use { it.localPort }
        val apiPort = ServerSocket(0).use { it.localPort }
        assertEquals(
            0,
            ProcessBuilder(rustBin.absolutePath, "--data-dir", srvData.absolutePath, "folder", "add", "vault", srvVault.absolutePath)
                .redirectErrorStream(true).start().waitFor()
        )
        val daemon = ProcessBuilder(
            rustBin.absolutePath, "--data-dir", srvData.absolutePath,
            "daemon", "--name", "linux-server", "--port", syncPort.toString(), "--api-port", apiPort.toString(), "--open-pairing"
        ).apply { environment()["VALISE_DISABLE_MDNS"] = "1" }.redirectErrorStream(true).start()

        try {
            assertTrue(waitForPort(syncPort))
            val (engine, store, fileCrypto) = createTestAndroidEngine(phoneData, phoneVault, "android-selective")

            // 1. Initial selective catalog sync: browsable tree arrives, ZERO bulk downloads
            val r1 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = true, selectiveCatalogOnly = true)
            assertTrue(r1.trusted)
            assertEquals(0, r1.filesPulled)
            assertEquals(0L, r1.bytesReceived)
            assertEquals(listOf("Docs", "Videos"), engine.browseDrive("").map { it.name })
            val docsItems = engine.browseDrive("Docs")
            assertEquals(1, docsItems.size)
            assertEquals("report.txt", docsItems[0].name)
            assertFalse(docsItems[0].isCached)

            // 2. On-demand download of ONLY Docs/report.txt
            val r2 = engine.syncWithPeer(
                "127.0.0.1", syncPort,
                trustPeerNow = false,
                selectiveCatalogOnly = true,
                onlyRelPath = "Docs/report.txt"
            )
            assertEquals(1, r2.filesPulled)
            val reportBlob = engine.resolveCachedFile("Docs/report.txt")
            assertNotNull(reportBlob)
            assertEquals("Quarterly Report Q4", String(fileCrypto.readDecryptedBytes(reportBlob!!)))
            assertNull(engine.resolveCachedFile("Videos/movie.bin"))

            // 3. Pin Videos folder -> next sync downloads it automatically
            store.setPinned("Videos", true)
            val r3 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = false, selectiveCatalogOnly = true)
            assertEquals(1, r3.filesPulled)
            val movieBlob = engine.resolveCachedFile("Videos/movie.bin")
            assertNotNull(movieBlob)
            assertArrayEquals(movieBytes, fileCrypto.readDecryptedBytes(movieBlob!!))

            // 4. Clear unpinned cache frees Docs/report.txt while keeping pinned Videos/movie.bin
            val freedUnpinned = engine.clearUnpinnedCache()
            assertEquals(1, freedUnpinned)
            assertNull(engine.resolveCachedFile("Docs/report.txt"))
            assertNotNull(engine.resolveCachedFile("Videos/movie.bin"))

            // 5. Travel wipe removes ALL local cached blobs & pins without emitting delete tombstones!
            val wiped = engine.wipeAllCacheAndPins()
            assertEquals(1, wiped)
            assertNull(engine.resolveCachedFile("Videos/movie.bin"))
            assertTrue(store.listPinnedPaths().isEmpty())

            // Re-sync confirms server files are completely untouched (no tombstones!)
            val r4 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = false, selectiveCatalogOnly = true)
            assertTrue(r4.trusted)
            assertTrue(File(srvVault, "Docs/report.txt").isFile)
            assertTrue(File(srvVault, "Videos/movie.bin").isFile)
        } finally {
            daemon.destroyForcibly()
            daemon.waitFor()
            srvData.deleteRecursively()
            phoneData.deleteRecursively()
        }
    }

    @Test
    fun testUniFFIAndroidEmptyFoldersRenameMoveLegacyMigrationAndBatchedCatalog() {
        val rustBin = findRustValiseBinary()
        assertTrue("Rust binary must be built before interop test", rustBin.exists())

        val srvData = Files.createTempDirectory("valise-op-srv").toFile()
        val srvVault = File(srvData, "vault").apply { mkdirs() }
        val phoneData = Files.createTempDirectory("valise-op-phone").toFile()
        val phoneVault = File(phoneData, "vault").apply { mkdirs() }

        // Seed 520 files (> INDEX_BATCH_SIZE = 500) + empty folder + remote-only binary
        val bulkDir = File(srvVault, "Library").apply { mkdirs() }
        for (i in 0 until 520) {
            File(bulkDir, "doc_%04d.txt".format(i)).writeText("Document number $i")
        }
        File(srvVault, "Taxes/2026").mkdirs()
        File(srvVault, "Archive").mkdirs()
        val remoteBin = ByteArray(512 * 1024) { ((it * 31) and 0xFF).toByte() }
        File(srvVault, "draft.bin").writeBytes(remoteBin)

        val syncPort = ServerSocket(0).use { it.localPort }
        val apiPort = ServerSocket(0).use { it.localPort }
        assertEquals(
            0,
            ProcessBuilder(rustBin.absolutePath, "--data-dir", srvData.absolutePath, "folder", "add", "vault", srvVault.absolutePath)
                .redirectErrorStream(true).start().waitFor()
        )
        val daemon = ProcessBuilder(
            rustBin.absolutePath, "--data-dir", srvData.absolutePath,
            "daemon", "--name", "linux-srv", "--port", syncPort.toString(), "--api-port", apiPort.toString(), "--open-pairing"
        ).apply { environment()["VALISE_DISABLE_MDNS"] = "1" }.redirectErrorStream(true).start()

        try {
            assertTrue(waitForPort(syncPort))
            val (engine, _, fileCrypto) = createTestAndroidEngine(phoneData, phoneVault, "android-opaque")

            // Seed legacy pre-0.9.3 mirrored folder/file on Android and migrate to opaque blobs
            File(phoneVault, "Legacy").mkdirs()
            File(phoneVault, "EmptyLegacy").mkdirs()
            fileCrypto.writeEncryptedFromStream(
                "MIGRATED-SECRET-123".byteInputStream(),
                File(phoneVault, "Legacy/secret.txt")
            )
            engine.migrateLegacyMirroredFilesToBlobs()
            assertFalse(File(phoneVault, "Legacy").exists())
            assertFalse(File(phoneVault, "EmptyLegacy").exists())

            engine.createFolder("Receipts/2026")
            engine.importStreamToVault("Private/tax.txt", "TAX-BODY-2026".byteInputStream())

            // 1. Batched catalog sync across 521+ remote files transfers ZERO remote bytes
            val r1 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = true, selectiveCatalogOnly = true)
            assertTrue(r1.trusted)
            assertEquals(0, r1.filesPulled)
            assertEquals(2, r1.filesPushed)
            assertEquals(520, engine.browseDrive("Library").size)
            assertEquals("MIGRATED-SECRET-123", File(srvVault, "Legacy/secret.txt").readText())
            assertEquals("TAX-BODY-2026", File(srvVault, "Private/tax.txt").readText())
            assertTrue(File(srvVault, "EmptyLegacy").isDirectory)
            assertTrue(File(srvVault, "Receipts/2026").isDirectory)
            assertTrue(engine.browseDrive("Taxes").any { it.name == "2026" && it.isDir })

            // 2. Rename & move a REMOTE-ONLY file (never downloaded to phone!) -> zero bytes sent!
            assertEquals("final.bin", engine.renameDriveEntry("draft.bin", "final.bin"))
            assertEquals("Archive/final.bin", engine.moveDriveEntry("final.bin", "Archive"))
            val r2 = engine.syncWithPeer("127.0.0.1", syncPort, trustPeerNow = false, selectiveCatalogOnly = true)
            assertTrue(r2.trusted)
            assertEquals(0L, r2.bytesSent)
            assertTrue(File(srvVault, "Archive/final.bin").isFile)
            assertFalse(File(srvVault, "draft.bin").exists())
            assertArrayEquals(remoteBin, File(srvVault, "Archive/final.bin").readBytes())

            // 3. Delete removes catalog entry and garbage-collects local blob
            val taxBlob = engine.resolveCachedFile("Private/tax.txt")
            assertNotNull(taxBlob)
            engine.deleteDriveEntry("Private/tax.txt")
            assertFalse("Deleted blob must be GC'd", taxBlob!!.exists())
        } finally {
            daemon.destroyForcibly()
            daemon.waitFor()
            srvData.deleteRecursively()
            phoneData.deleteRecursively()
        }
    }

    @Test
    fun testUniFFIAndroidSyncsThroughZeroKnowledgeBlindAnchorDaemon() {
        val rustBin = findRustValiseBinary()
        assertTrue("Rust binary must be built before interop test", rustBin.exists())

        val pcData = Files.createTempDirectory("valise-zk-pc").toFile()
        val pcVault = File(pcData, "vault").apply { mkdirs() }
        val anchorData = Files.createTempDirectory("valise-zk-anchor").toFile()
        val anchorVault = File(anchorData, "vault").apply { mkdirs() }
        val phoneData = Files.createTempDirectory("valise-zk-phone").toFile()
        val phoneVault = File(phoneData, "vault").apply { mkdirs() }

        val pcSecret = "ULTRA-PRIVATE-LEGAL-DEED-2026-XYZ"
        val mobileSecret = "MOBILE-RECEIPT-THROUGH-BLIND-ANCHOR"
        File(pcVault, "Legal").mkdirs()
        File(pcVault, "Legal/deed.txt").writeText(pcSecret)

        val pcPort = ServerSocket(0).use { it.localPort }
        val pcApiPort = ServerSocket(0).use { it.localPort }
        val anchorPort = ServerSocket(0).use { it.localPort }
        val anchorApiPort = ServerSocket(0).use { it.localPort }

        assertEquals(
            0,
            ProcessBuilder(rustBin.absolutePath, "--data-dir", pcData.absolutePath, "folder", "add", "vault", pcVault.absolutePath)
                .redirectErrorStream(true).start().waitFor()
        )
        assertEquals(
            0,
            ProcessBuilder(rustBin.absolutePath, "--data-dir", anchorData.absolutePath, "folder", "add", "vault", anchorVault.absolutePath)
                .redirectErrorStream(true).start().waitFor()
        )

        val pcDaemon = ProcessBuilder(
            rustBin.absolutePath, "--data-dir", pcData.absolutePath,
            "daemon", "--name", "workstation", "--port", pcPort.toString(), "--api-port", pcApiPort.toString(), "--open-pairing"
        ).apply { environment()["VALISE_DISABLE_MDNS"] = "1" }.redirectErrorStream(true).start()

        val anchorDaemon = ProcessBuilder(
            rustBin.absolutePath, "--data-dir", anchorData.absolutePath,
            "daemon", "--name", "home-blind-anchor", "--port", anchorPort.toString(), "--api-port", anchorApiPort.toString(),
            "--open-pairing", "--blind-anchor"
        ).apply { environment()["VALISE_DISABLE_MDNS"] = "1" }.redirectErrorStream(true).start()

        try {
            assertTrue("PC daemon failed to start", waitForPort(pcPort))
            assertTrue("Blind Anchor daemon failed to start", waitForPort(anchorPort))

            val (phoneEngine, phoneStore, fileCrypto) = createTestAndroidEngine(phoneData, phoneVault, "android-zk-phone")
            assertNull("Fresh phone has no VaultKey yet", phoneEngine.vaultKeyFingerprint())

            // 1. Phone pairs with Workstation -> automatically receives VaultKey!
            val pairPc = phoneEngine.syncWithPeer("127.0.0.1", pcPort, trustPeerNow = true, selectiveCatalogOnly = true)
            assertTrue(pairPc.trusted)
            assertFalse(pairPc.peerIsBlindAnchor)
            val vkFp = phoneEngine.vaultKeyFingerprint()
            assertNotNull("Phone must adopt VaultKey automatically from Workstation", vkFp)

            // 2. Workstation syncs Legal/deed.txt up to the Zero-Knowledge Blind Anchor
            val pcToAnchor = ProcessBuilder(
                rustBin.absolutePath, "--data-dir", pcData.absolutePath,
                "sync", "127.0.0.1:$anchorPort", "--name", "workstation", "--pair"
            ).redirectErrorStream(true).start()
            val pcOut = pcToAnchor.inputStream.bufferedReader().readText()
            assertEquals("PC->BlindAnchor sync failed: $pcOut", 0, pcToAnchor.waitFor())

            // Verify Blind Anchor NEVER received vault.key and NEVER stores plaintext filenames or content!
            assertFalse("Blind Anchor must NEVER store vault.key", File(anchorData, "vault.key").exists())
            assertFalse("Blind Anchor must NEVER store plaintext folder", File(anchorVault, "Legal").exists())
            val blindFiles = anchorVault.walkTopDown().filter { it.isFile }.toList()
            assertTrue("Blind Anchor must store opaque ciphertext chunks", blindFiles.isNotEmpty())
            for (bf in blindFiles) {
                val raw = String(bf.readBytes())
                assertFalse("Blind Anchor disk leaked filename!", raw.contains("deed.txt"))
                assertFalse("Blind Anchor disk leaked plaintext!", raw.contains(pcSecret))
            }

            // 3. Phone pushes a new file directly to Blind Anchor AND pulls Legal/deed.txt on demand from Blind Anchor!
            phoneEngine.importStreamToVault("Mobile/receipt.txt", mobileSecret.byteInputStream())
            val phoneToAnchor = phoneEngine.syncWithPeer(
                "127.0.0.1", anchorPort,
                trustPeerNow = true,
                selectiveCatalogOnly = true,
                onlyRelPath = "Legal/deed.txt"
            )
            assertTrue(phoneToAnchor.trusted)
            assertTrue("Phone must detect peer is a Blind Anchor", phoneToAnchor.peerIsBlindAnchor)
            assertTrue(
                "TrustedPeer record must persist isBlindAnchor=true",
                phoneStore.listTrustedPeers().any { it.deviceName == "home-blind-anchor" && it.isBlindAnchor }
            )
            assertEquals(1, phoneToAnchor.filesPulled)
            // Blind Anchor sees 2 opaque encrypted entries (Mobile dir + Mobile/receipt.txt) without knowing which is a folder
            assertEquals(2, phoneToAnchor.filesPushed)

            val deedBlob = phoneEngine.resolveCachedFile("Legal/deed.txt")
            assertNotNull("On-demand pull from Blind Anchor must cache VLS4 blob", deedBlob)
            assertEquals(pcSecret, String(fileCrypto.readDecryptedBytes(deedBlob!!)))

            // 4. Workstation pulls phone's new file back from the Blind Anchor (PC & Phone never spoke for this file!)
            val pcPull = ProcessBuilder(
                rustBin.absolutePath, "--data-dir", pcData.absolutePath,
                "sync", "127.0.0.1:$anchorPort", "--name", "workstation"
            ).redirectErrorStream(true).start()
            val pcPullOut = pcPull.inputStream.bufferedReader().readText()
            assertEquals("PC pull from BlindAnchor failed: $pcPullOut", 0, pcPull.waitFor())
            assertEquals(mobileSecret, File(pcVault, "Mobile/receipt.txt").readText())
        } finally {
            pcDaemon.destroyForcibly()
            anchorDaemon.destroyForcibly()
            pcDaemon.waitFor()
            anchorDaemon.waitFor()
            pcData.deleteRecursively()
            anchorData.deleteRecursively()
            phoneData.deleteRecursively()
        }
    }

    @Test
    fun testTrustedWifiFingerprintStableAcrossDhcpRenews() {
        val sub1 = dev.valise.android.network.TrustedWifiGuard.ipv4SubnetCidr(
            java.net.InetAddress.getByName("10.0.42.114"),
            24
        )
        val sub2 = dev.valise.android.network.TrustedWifiGuard.ipv4SubnetCidr(
            java.net.InetAddress.getByName("10.0.42.189"),
            24
        )
        assertEquals("10.0.42.0/24", sub1)
        assertEquals(sub1, sub2)

        val homeA = dev.valise.android.network.TrustedWifiGuard.buildFingerprint(
            "10.0.42.1",
            sub1,
            listOf("10.0.42.1", "1.1.1.1")
        )
        val homeB = dev.valise.android.network.TrustedWifiGuard.buildFingerprint(
            "10.0.42.1",
            sub2,
            listOf("1.1.1.1", "10.0.42.1")
        )
        val cafe = dev.valise.android.network.TrustedWifiGuard.buildFingerprint(
            "172.16.0.1",
            "172.16.0.0/24",
            listOf("172.16.0.1")
        )
        assertTrue(homeA != null && homeA.length == 64)
        assertEquals("Same home network across DHCP IP change & DNS ordering must match", homeA, homeB)
        assertTrue("Different network must produce different fingerprint", homeA != cafe)
    }
}
