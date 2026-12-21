package app.phoneix

import app.phoneix.DataPolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

class DataPolicyTest {
    private val MB = 1024L * 1024
    private fun d(mode: Int = DataPolicy.SMART, cap: Int = 300, used: Long = 0, size: Long, metered: Boolean = true, roaming: Boolean = false, approved: Boolean = false) =
        DataPolicy.decide(mode, cap, used, size, metered, roaming, approved).verdict

    @Test fun freeLinksAreNeverRestricted() {
        // local network and hotspot (metered=false): anything goes, even in the strictest mode
        assertEquals(Verdict.ALLOW, d(mode = DataPolicy.WIFI_ONLY, size = 900 * MB, metered = false))
        assertEquals(Verdict.ALLOW, d(size = 900 * MB, metered = false, roaming = true))
    }

    @Test fun smartModeAllowsSmallAsksForBigAndForTheCap() {
        assertEquals(Verdict.ALLOW, d(size = 1 * MB))
        assertEquals(Verdict.ALLOW, d(size = 5 * MB))
        assertEquals(Verdict.ASK, d(size = 5 * MB + 1))
        assertEquals(Verdict.ALLOW, d(used = 290 * MB, size = 4 * MB)) // 294 MB, under the cap
        assertEquals(Verdict.ASK, d(used = 298 * MB, size = 4 * MB))   // would pass 300 MB
        assertEquals(Verdict.ASK, d(cap = 100, used = 99 * MB, size = 2 * MB))
    }

    @Test fun approvalLetsTheTransferThrough() {
        assertEquals(Verdict.ALLOW, d(size = 80 * MB, approved = true))
        assertEquals(Verdict.ALLOW, d(used = 299 * MB, size = 4 * MB, approved = true))
    }

    @Test fun unlimitedAndWifiOnly() {
        assertEquals(Verdict.ALLOW, d(mode = DataPolicy.UNLIMITED, size = 900 * MB, roaming = true))
        assertEquals(Verdict.DENY, d(mode = DataPolicy.WIFI_ONLY, size = 1 * MB))
        assertEquals(Verdict.DENY, d(mode = DataPolicy.WIFI_ONLY, size = 1 * MB, approved = true))
    }

    @Test fun roamingBlocksBigTransfersInSmartMode() {
        assertEquals(Verdict.DENY, d(size = 1 * MB, roaming = true))
        assertEquals(Verdict.DENY, d(size = 20 * MB, roaming = true, approved = true))
    }

    @Test fun statsAndThumbsAreLighterOnMeteredLinks() {
        assertEquals(1000L, DataPolicy.statsIntervalMs(DataPolicy.SMART, metered = false, roaming = false))
        assertEquals(3000L, DataPolicy.statsIntervalMs(DataPolicy.SMART, metered = true, roaming = false))
        assertEquals(1000L, DataPolicy.statsIntervalMs(DataPolicy.UNLIMITED, metered = true, roaming = true))
        assertEquals(10_000L, DataPolicy.statsIntervalMs(DataPolicy.SMART, metered = true, roaming = true))
        assertEquals(10_000L, DataPolicy.statsIntervalMs(DataPolicy.WIFI_ONLY, metered = true, roaming = false))
        assertEquals(240 to 70, DataPolicy.thumb(DataPolicy.SMART, metered = false))
        assertEquals(160 to 55, DataPolicy.thumb(DataPolicy.SMART, metered = true))
        assertEquals(240 to 70, DataPolicy.thumb(DataPolicy.UNLIMITED, metered = true))
    }

    @Test fun dailyCounterResetsWhenTheDayChanges() {
        val day = DataPolicy.dayKey(1_800_000_000_000L, 3 * 3600_000L)
        assertEquals(day to 150L, DataPolicy.addBytes(day, 100L, day, 50L))
        assertEquals(day + 1 to 7L, DataPolicy.addBytes(day, 100L, day + 1, 7L))
        // local midnight (UTC+3): 20:59 UTC and 21:01 UTC fall on different days
        val before = DataPolicy.dayKey(1_800_000_000_000L - 1_800_000_000_000L % 86_400_000L + 20 * 3600_000L + 59 * 60_000L, 3 * 3600_000L)
        val after = DataPolicy.dayKey(1_800_000_000_000L - 1_800_000_000_000L % 86_400_000L + 21 * 3600_000L + 1 * 60_000L, 3 * 3600_000L)
        assertEquals(before + 1, after)
    }
}
