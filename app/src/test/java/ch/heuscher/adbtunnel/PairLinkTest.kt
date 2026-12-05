package ch.heuscher.adbtunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PairLinkTest {
    private val defaults = PairLink.Server(Config.SERVER_HOST, Config.SERVER_PORT, Config.SERVER_USER, Config.SERVER_HOST_KEY)
    private val otherKey = "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBOther+/Key=="

    private fun problem(
        host: String = "tunnel.example.org",
        user: String = "adbtunnel",
        hostKey: String = otherKey,
        port: Int = 22,
        configured: Boolean = false,
        current: PairLink.Server = defaults,
        adbFingerprint: String = "",
        currentAdbFingerprint: String = "",
    ) = PairLink.problem(host, user, hostKey, port, configured, current, adbFingerprint, currentAdbFingerprint)

    @Test
    fun aFreshPhoneTakesAnyWellFormedServer() {
        assertNull(problem())
        assertNull(problem(port = 2222))
    }

    @Test
    fun theDefaultServerNeedsNoHostKeyInTheLink() {
        assertNull(problem(host = Config.SERVER_HOST, hostKey = ""))
        assertEquals(Config.SERVER_HOST_KEY, PairLink.hostKeyFor(Config.SERVER_HOST, "", defaults))
    }

    @Test
    fun anotherServerNeedsItsHostKey() {
        assertNotNull(problem(hostKey = ""))
        assertEquals("", PairLink.hostKeyFor("tunnel.example.org", "", defaults))
    }

    @Test
    fun malformedFieldsAreRefused() {
        assertNotNull(problem(host = ""))
        assertNotNull(problem(host = "evil.example.org,147.224.185.125"))
        assertNotNull(problem(host = "[evil]:22"))
        assertNotNull(problem(host = "a b"))
        assertNotNull(problem(user = "root;id"))
        assertNotNull(problem(hostKey = "ssh-rsa AAAAB3NzaC1yc2E="))
        assertNotNull(problem(hostKey = "$otherKey\nevil.example.org $otherKey"))
    }

    @Test
    fun aPhoneAlreadySetUpCannotBeMovedToAnotherServer() {
        assertNotNull(problem(configured = true))
        assertNotNull(problem(host = Config.SERVER_HOST, hostKey = otherKey, configured = true))
        assertNotNull(problem(host = Config.SERVER_HOST, hostKey = "", port = 2222, configured = true))
        assertNotNull(problem(host = Config.SERVER_HOST, hostKey = "", user = "root", configured = true))
    }

    @Test
    fun aPhoneAlreadySetUpMayOpenALinkForItsOwnServer() {
        assertNull(problem(host = Config.SERVER_HOST, hostKey = "", configured = true))
        assertNull(problem(host = Config.SERVER_HOST, hostKey = Config.SERVER_HOST_KEY, configured = true))
    }

    @Test
    fun aPhoneAlreadySetUpCannotHaveItsPinnedAdbKeyReplaced() {
        val fp1 = "A1:B2:C3:D4:E5:F6:07:18:29:3A:4B:5C:6D:7E:8F:90"
        val fp2 = "11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00"
        assertNull(problem(host = Config.SERVER_HOST, hostKey = "", configured = true, adbFingerprint = fp1, currentAdbFingerprint = ""))
        assertNull(problem(host = Config.SERVER_HOST, hostKey = "", configured = true, adbFingerprint = fp1, currentAdbFingerprint = fp1))
        assertNull(problem(host = Config.SERVER_HOST, hostKey = "", configured = true, adbFingerprint = "", currentAdbFingerprint = fp1))
        assertNotNull(problem(host = Config.SERVER_HOST, hostKey = "", configured = true, adbFingerprint = fp2, currentAdbFingerprint = fp1))
    }
}
