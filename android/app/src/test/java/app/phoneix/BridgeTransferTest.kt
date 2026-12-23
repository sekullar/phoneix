package app.phoneix

import app.phoneix.FileTransferPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BridgeTransferTest {
    private val MB = 1024L * 1024L

    private fun snap(
        wifi: Boolean = false,
        hotspot: Boolean = false,
        mobile: Boolean = false,
        vpn: Boolean = false,
        metered: Boolean = false
    ) = HostPlan.Snap(wifi, hotspot, mobile, vpn, metered)

    @Test fun folderSanitizationMatchesDesktopRules() {
        assertEquals("Viola", FileTransferPolicy.safeFolder("Viola"))
        assertEquals("Viola_2026-01.mix 1", FileTransferPolicy.safeFolder("Viola_2026-01.mix 1"))
        assertEquals("Viola", FileTransferPolicy.safeFolder("  Viola  "))
        assertEquals("a".repeat(40), FileTransferPolicy.safeFolder("a".repeat(60)))
        assertEquals("", FileTransferPolicy.safeFolder(".."))
        assertEquals("", FileTransferPolicy.safeFolder("../Viola"))
        assertEquals("", FileTransferPolicy.safeFolder("Viola/Sub"))
        assertEquals("", FileTransferPolicy.safeFolder("Viola\\Sub"))
        assertEquals("", FileTransferPolicy.safeFolder("Viola..Music"))
        assertEquals("", FileTransferPolicy.safeFolder("."))
        assertEquals("", FileTransferPolicy.safeFolder("CON"))
        assertEquals("Viola", FileTransferPolicy.safeFolder("Viola!@#"))
        assertEquals("", FileTransferPolicy.safeFolder(null))
    }

    @Test fun validateArgsChecksLimitsAndFormats() {
        assertNull(
            FileTransferPolicy.validateArgs(
                listOf("content://media/external/audio/media/1"),
                listOf("0123456789abcdef"),
                listOf("song.mp3")
            )
        )
        assertEquals("badargs", FileTransferPolicy.validateArgs(emptyList(), emptyList(), emptyList()))
        assertEquals(
            "badargs",
            FileTransferPolicy.validateArgs(
                listOf("file:///sdcard/a.mp3"),
                listOf("0123456789abcdef"),
                listOf("a.mp3")
            )
        )
        assertEquals(
            "badargs",
            FileTransferPolicy.validateArgs(
                listOf("content://media/1"),
                listOf("not-hex-16"),
                listOf("a.mp3")
            )
        )
        // duplicate id rejected
        assertEquals(
            "badargs",
            FileTransferPolicy.validateArgs(
                listOf("content://media/1", "content://media/2"),
                listOf("0123456789abcdef", "0123456789ABCDEF"),
                listOf("a.mp3", "b.mp3")
            )
        )
        // > 500 -> toomany
        val uris = (1..501).map { "content://media/external/audio/media/$it" }
        val ids = (1..501).map { "%016x".format(it) }
        val names = (1..501).map { "track-$it.mp3" }
        assertEquals("toomany", FileTransferPolicy.validateArgs(uris, ids, names))
    }

    @Test fun lanOnlyWaitsOnTailscaleMobileMeteredOrOfflineAndResumesOnWifiOrHotspot() {
        // Unmetered Wi-Fi -> SEND
        assertEquals(
            FileTransferPolicy.PathDecision(Action.SEND),
            FileTransferPolicy.decidePath(true, snap(wifi = true, metered = false), paired = true, via = "lan")
        )
        // Phone's own hotspot (even while mobile data is active/metered) -> SEND
        assertEquals(
            FileTransferPolicy.PathDecision(Action.SEND),
            FileTransferPolicy.decidePath(true, snap(hotspot = true, mobile = true, metered = true), paired = true, via = "lan")
        )
        // Mobile data + Tailscale -> WAIT("lan")
        assertEquals(
            FileTransferPolicy.PathDecision(Action.WAIT, "lan"),
            FileTransferPolicy.decidePath(true, snap(mobile = true, vpn = true, metered = true), paired = true)
        )
        // Metered Wi-Fi (e.g. another phone's hotspot) without own hotspot -> WAIT("lan")
        assertEquals(
            FileTransferPolicy.PathDecision(Action.WAIT, "lan"),
            FileTransferPolicy.decidePath(true, snap(wifi = true, metered = true), paired = true)
        )
        // Completely offline -> WAIT("lan")
        assertEquals(
            FileTransferPolicy.PathDecision(Action.WAIT, "lan"),
            FileTransferPolicy.decidePath(true, snap(), paired = true)
        )
        // Explicitly reported tailscale via -> WAIT("lan")
        assertEquals(
            FileTransferPolicy.PathDecision(Action.WAIT, "lan"),
            FileTransferPolicy.decidePath(true, snap(wifi = true, metered = false), paired = true, via = "tailscale")
        )
        // Wi-Fi ok but PC unreachable -> WAIT("pc")
        assertEquals(
            FileTransferPolicy.PathDecision(Action.WAIT, "pc"),
            FileTransferPolicy.decidePath(true, snap(wifi = true, metered = false), paired = true, pcReachable = false)
        )
        // Unpaired -> WAIT("pc")
        assertEquals(
            FileTransferPolicy.PathDecision(Action.WAIT, "pc"),
            FileTransferPolicy.decidePath(true, snap(wifi = true, metered = false), paired = false)
        )
    }

    @Test fun nonLanOnlyAllowsMobileTailscaleAndWaitsOnlyWhenOfflineOrPcUnreachable() {
        assertEquals(
            FileTransferPolicy.PathDecision(Action.SEND),
            FileTransferPolicy.decidePath(false, snap(mobile = true, vpn = true, metered = true), paired = true)
        )
        assertEquals(
            FileTransferPolicy.PathDecision(Action.WAIT, "pc"),
            FileTransferPolicy.decidePath(false, snap(), paired = true)
        )
        assertEquals(
            FileTransferPolicy.PathDecision(Action.WAIT, "pc"),
            FileTransferPolicy.decidePath(false, snap(wifi = true), paired = true, pcReachable = false)
        )
    }

    @Test fun lanOnlyNeverIncludesTailscaleOrMagicDnsHosts() {
        val raw = listOf("192.168.1.50", "100.77.13.66", "10.0.0.5")
        val dns = "pc.example.ts.net"
        assertEquals(
            listOf("192.168.1.50", "10.0.0.5"),
            FileTransferPolicy.hostsFor(raw, dns, snap(mobile = true, vpn = true, metered = true), HostPlan.REMOTE_ONLY, lanOnly = true)
        )
        // Only remote hosts known -> empty list when lanOnly
        assertTrue(
            FileTransferPolicy.hostsFor(listOf("100.77.13.66"), dns, snap(wifi = true), HostPlan.AUTO, lanOnly = true).isEmpty()
        )
        // Non-lanOnly uses HostPlan.order
        assertEquals(
            listOf("100.77.13.66", dns, "192.168.1.50", "10.0.0.5"),
            FileTransferPolicy.hostsFor(raw, dns, snap(mobile = true, vpn = true, metered = true), HostPlan.AUTO, lanOnly = false)
        )
    }

    @Test fun alignedHaveTruncatesToChunkBoundaryAndHandlesExactMultiples() {
        assertEquals(0L, FileTransferPolicy.alignedHave(0L, 5 * MB))
        assertEquals(0L, FileTransferPolicy.alignedHave(500_000L, 5 * MB))
        assertEquals(1 * MB, FileTransferPolicy.alignedHave(1 * MB + 300_000L, 5 * MB))
        assertEquals(2 * MB, FileTransferPolicy.alignedHave(2 * MB, 5 * MB))
        assertEquals(1 * MB, FileTransferPolicy.alignedHave(2 * MB, 2 * MB))
        assertEquals(0L, FileTransferPolicy.alignedHave(1 * MB, 0L))
    }

    @Test fun batchSnapshotCountsDoneIncludingSkippedAndTracksBytes() {
        val batch = TransferBatch(
            batchId = "batch01",
            app = "viola",
            folder = "Viola",
            lanOnly = true,
            state = "waiting",
            reason = "lan",
            current = "Şarkı 3.flac",
            lastError = "uri",
            items = mutableListOf(
                TransferItem("0000000000000001", "content://a/1", "1.mp3", size = 3 * MB, sent = 3 * MB, state = TransferItemState.DONE),
                TransferItem("0000000000000002", "content://a/2", "2.mp3", size = 4 * MB, sent = 4 * MB, state = TransferItemState.SKIPPED),
                TransferItem("0000000000000003", "content://a/3", "Şarkı 3.flac", size = 5 * MB, sent = 2 * MB, state = TransferItemState.PENDING),
                TransferItem("0000000000000004", "content://a/4", "4.mp3", size = 2 * MB, sent = 0L, state = TransferItemState.FAILED, error = "uri")
            )
        )
        val st = batch.snapshot()
        assertEquals("waiting", st.state)
        assertEquals("lan", st.reason)
        assertEquals(4, st.total)
        assertEquals(2, st.done) // DONE + SKIPPED
        assertEquals(1, st.skipped)
        assertEquals(1, st.failed)
        assertEquals(14 * MB, st.bytesTotal)
        assertEquals(9 * MB, st.bytesSent) // 3 + 4 + 2 (failed excluded)
        assertEquals("Şarkı 3.flac", st.current)
        assertEquals("uri", st.lastError)
    }

    @Test fun batchPersistenceSurvivesRestartWithSpecialCharactersAndPrunesOldFinished() {
        val dir = Files.createTempDirectory("phoneix-batch-test").toFile()
        try {
            val file = File(dir, "bridge_batches.json")
            val store1 = BatchStore(file, keepFinishedMs = 60_000L)

            val active = TransferBatch(
                batchId = "a1b2c3d4e5f60001",
                app = "viola",
                folder = "Viola",
                lanOnly = true,
                state = "waiting",
                reason = "lan",
                current = "Güneş \"Live\" \\ 1.flac",
                lastError = "uri",
                createdAt = 1_000L,
                updatedAt = 2_000L,
                items = mutableListOf(
                    TransferItem("0000000000000001", "content://media/external/audio/media/42", "Güneş \"Live\" \\ 1.flac", 8 * MB, 3 * MB, TransferItemState.PENDING, ""),
                    TransferItem("0000000000000002", "content://media/external/audio/media/43", "Kayıp.mp3", 1 * MB, 0L, TransferItemState.FAILED, "uri")
                )
            )
            val oldDone = TransferBatch(
                batchId = "old0000000000001",
                app = "viola",
                folder = "Viola",
                lanOnly = true,
                state = "done",
                createdAt = 1_000L,
                updatedAt = 1_000L,
                items = mutableListOf(TransferItem("0000000000000009", "content://media/9", "old.mp3", 100L, 100L, TransferItemState.DONE))
            )

            // Save at t = 100_000: oldDone is expired (> 60s), active MUST remain even though updatedAt = 2_000
            store1.save(listOf(active, oldDone), now = 100_000L)

            // Simulate process restart with a brand new BatchStore
            val store2 = BatchStore(file, keepFinishedMs = 60_000L)
            val reloaded = store2.load()
            assertEquals(1, reloaded.size)
            val b = reloaded[0]
            assertEquals("a1b2c3d4e5f60001", b.batchId)
            assertEquals("viola", b.app)
            assertEquals("Viola", b.folder)
            assertTrue(b.lanOnly)
            assertEquals("waiting", b.state)
            assertEquals("lan", b.reason)
            assertEquals("Güneş \"Live\" \\ 1.flac", b.current)
            assertEquals("uri", b.lastError)
            assertEquals(2, b.items.size)
            assertEquals("content://media/external/audio/media/42", b.items[0].uri)
            assertEquals(3 * MB, b.items[0].sent)
            assertEquals(TransferItemState.PENDING, b.items[0].state)
            assertEquals(TransferItemState.FAILED, b.items[1].state)
            assertEquals("uri", b.items[1].error)
            assertFalse(oldDone.isActive)
        } finally {
            dir.deleteRecursively()
        }
    }
}
