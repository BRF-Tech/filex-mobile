package sh.brf.filex

import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkTest {
    private fun isLocal(address: String) = LocalNetwork.isPrivate(InetAddress.getByName(address))

    @Test
    fun theRangesOfALocalNetwork() {
        for (address in listOf("10.0.2.2", "172.16.0.1", "172.31.255.254", "192.168.1.10", "169.254.3.4", "100.64.0.1", "100.127.255.254", "fe80::1", "fd12:3456::1", "fc00::1")) {
            assertTrue(address, isLocal(address))
        }
    }

    @Test
    fun theInternetAndThisPhoneAreNotAsked() {
        for (address in listOf("203.0.113.7", "8.8.8.8", "172.32.0.1", "172.15.0.1", "192.169.0.1", "100.63.0.1", "100.128.0.1", "2001:db8::1", "127.0.0.1", "::1", "0.0.0.0")) {
            assertFalse(address, isLocal(address))
        }
    }
}
