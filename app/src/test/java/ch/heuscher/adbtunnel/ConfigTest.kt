package ch.heuscher.adbtunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigTest {

    @Test
    fun remotePortZeroAndEveryTcpPortAreValid() {
        assertTrue(Config.isValidRemotePort(Config.DYNAMIC_REMOTE_PORT))
        assertTrue(Config.isValidRemotePort(0))
        assertTrue(Config.isValidRemotePort(1))
        assertTrue(Config.isValidRemotePort(Config.DEFAULT_REMOTE_PORT))
        assertTrue(Config.isValidRemotePort(5555))
        assertTrue(Config.isValidRemotePort(65535))
    }

    @Test
    fun remotePortOutsideTheTcpRangeIsInvalid() {
        assertFalse(Config.isValidRemotePort(-1))
        assertFalse(Config.isValidRemotePort(65536))
        assertFalse(Config.isValidRemotePort(Int.MIN_VALUE))
        assertFalse(Config.isValidRemotePort(Int.MAX_VALUE))
    }

    @Test
    fun theServersPortLineIsParsed() {
        assertEquals(41283, Config.parseAssignedPort("PORT=41283"))
        assertEquals(41283, Config.parseAssignedPort("PORT=41283\r\n"))
        assertEquals(41283, Config.parseAssignedPort("  PORT=41283\n"))
        assertEquals(1, Config.parseAssignedPort("PORT=1"))
        assertEquals(65535, Config.parseAssignedPort("PORT=65535"))
    }

    @Test
    fun anythingElseIsNoPort() {
        assertNull(Config.parseAssignedPort(null))
        assertNull(Config.parseAssignedPort(""))
        assertNull(Config.parseAssignedPort("PORT="))
        assertNull(Config.parseAssignedPort("PORT=0"))
        assertNull(Config.parseAssignedPort("PORT=-1"))
        assertNull(Config.parseAssignedPort("PORT=65536"))
        assertNull(Config.parseAssignedPort("PORT=99999999999"))
        assertNull(Config.parseAssignedPort("PORT=41283x"))
        assertNull(Config.parseAssignedPort("PORT=4 1283"))
        assertNull(Config.parseAssignedPort("port=41283"))
        assertNull(Config.parseAssignedPort("41283"))
        assertNull(Config.parseAssignedPort("This account is currently not available."))
    }
}
