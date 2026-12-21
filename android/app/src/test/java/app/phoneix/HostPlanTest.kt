package app.phoneix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostPlanTest {
    private val lan = listOf("192.168.1.20", "10.5.50.177")
    private val ts = listOf("100.77.13.66")
    private val raw = lan + ts
    private val dns = "pc.example.ts.net"

    private fun snap(wifi: Boolean = false, hotspot: Boolean = false, mobile: Boolean = false, vpn: Boolean = false, metered: Boolean = false) =
        HostPlan.Snap(wifi, hotspot, mobile, vpn, metered)

    @Test fun tailscaleRange() {
        assertTrue(HostPlan.isTailscaleIp("100.64.0.1"))
        assertTrue(HostPlan.isTailscaleIp("100.127.255.254"))
        assertFalse(HostPlan.isTailscaleIp("100.63.255.255"))
        assertFalse(HostPlan.isTailscaleIp("100.128.0.1"))
        assertFalse(HostPlan.isTailscaleIp("192.168.1.1"))
        assertFalse(HostPlan.isTailscaleIp("pc.example.ts.net"))
        assertTrue(HostPlan.isRemote("pc.example.ts.net"))
        assertEquals("tailscale", HostPlan.via("100.77.13.66"))
        assertEquals("tailscale", HostPlan.via("pc.example.ts.net"))
        assertEquals("lan", HostPlan.via("172.28.214.117"))
    }

    @Test fun onWifiLocalFirstThenTailscale() {
        assertEquals(lan + ts + dns, HostPlan.order(raw, dns, snap(wifi = true)))
    }

    @Test fun hotspotCountsAsLocalEvenOnMobileData() {
        // the phone shares its mobile data and the PC sits on its hotspot: the PC is reachable locally
        assertEquals(lan + ts + dns, HostPlan.order(raw, dns, snap(mobile = true, hotspot = true, metered = true)))
    }

    @Test fun mobileDataGoesStraightToTailscale() {
        assertEquals(ts + dns + lan, HostPlan.order(raw, dns, snap(mobile = true, vpn = true, metered = true)))
    }

    @Test fun withoutMagicDnsOnlyIps() {
        assertEquals(ts + lan, HostPlan.order(raw, "", snap(mobile = true)))
        assertEquals(lan + ts, HostPlan.order(raw, "", snap(wifi = true)))
    }

    @Test fun routePreference() {
        assertEquals(lan, HostPlan.order(raw, dns, snap(mobile = true), HostPlan.LAN_ONLY))
        assertEquals(ts + dns, HostPlan.order(raw, dns, snap(wifi = true), HostPlan.REMOTE_ONLY))
        // nothing of the chosen kind known: fall back to what exists instead of an empty list
        assertEquals(ts + dns, HostPlan.order(ts, dns, snap(wifi = true), HostPlan.LAN_ONLY))
        assertEquals(lan, HostPlan.order(lan, "", snap(mobile = true), HostPlan.REMOTE_ONLY))
    }

    @Test fun duplicatesAndEmpty() {
        assertEquals(lan + ts, HostPlan.order(lan + ts + lan + ts, "", snap(wifi = true)))
        assertEquals(emptyList<String>(), HostPlan.order(emptyList(), "", snap(wifi = true)))
    }

    @Test fun onlyTailscaleOnMobileDataCountsAgainstTheQuota() {
        val mobile = snap(mobile = true, metered = true)
        assertTrue(HostPlan.linkMetered("tailscale", mobile))
        assertFalse(HostPlan.linkMetered("lan", mobile)) // hotspot / LAN traffic is not mobile data
        assertFalse(HostPlan.linkMetered("tailscale", snap(wifi = true, metered = false)))
    }
}
