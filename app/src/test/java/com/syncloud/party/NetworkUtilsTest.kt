package com.syncloud.party

import com.syncloud.party.util.NetworkUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkUtilsTest {

    @Test
    fun blocksCellularAndTunnelInterfaces() {
        assertNull(NetworkUtils.classifyInterface("rmnet_data0", "10.123.45.67"))
        assertNull(NetworkUtils.classifyInterface("v4-rmnet_data1", "10.200.1.2"))
        assertNull(NetworkUtils.classifyInterface("r_rmnet_data0", "172.20.1.2"))
        assertNull(NetworkUtils.classifyInterface("ccmni0", "10.0.0.5"))
        assertNull(NetworkUtils.classifyInterface("clat4", "192.0.0.4"))
        assertNull(NetworkUtils.classifyInterface("tun0", "10.8.0.2"))
        assertNull(NetworkUtils.classifyInterface("epdg0", "10.10.10.2"))
        assertNull(NetworkUtils.classifyInterface("rndis0", "192.168.42.129"))
    }

    @Test
    fun prioritizesHotspotInterfacesOverRegularWifi() {
        val ap = NetworkUtils.classifyInterface("ap0", "192.168.149.1")!!
        val swlan = NetworkUtils.classifyInterface("swlan0", "192.168.88.1")!!
        val hotspotWlan2 = NetworkUtils.classifyInterface("wlan2", "192.168.177.211")!!
        val regularWifi = NetworkUtils.classifyInterface("wlan0", "192.168.1.34")!!
        val legacyHotspot = NetworkUtils.classifyInterface("wlan0", "192.168.43.1")!!

        assertTrue(ap.isHotspotLikely)
        assertTrue(swlan.isHotspotLikely)
        assertTrue(hotspotWlan2.isHotspotLikely)
        assertTrue(legacyHotspot.isHotspotLikely)
        assertTrue(ap.priority > regularWifi.priority)
        assertTrue(swlan.priority > regularWifi.priority)
        assertTrue(hotspotWlan2.priority > regularWifi.priority)
        assertTrue(legacyHotspot.priority > regularWifi.priority)
        assertNotNull(NetworkUtils.normalizeHostInput("http://192.168.43.1:8080/"))
        assertEquals("192.168.43.1" to 8080, NetworkUtils.normalizeHostInput("http://192.168.43.1:8080/"))
    }
}
