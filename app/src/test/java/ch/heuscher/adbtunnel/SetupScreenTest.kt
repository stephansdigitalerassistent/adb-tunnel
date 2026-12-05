package ch.heuscher.adbtunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupScreenTest {
    @Test
    fun buildNumberInEveryLanguageAndVendorWording() {
        for (title in listOf("Build number", "Build-Nummer", "Buildnummer", "Numéro de build", "Numero build", "MIUI version", "OS version")) {
            assertTrue(title, SetupScreen.isBuildNumber(title))
        }
        assertTrue(SetupScreen.isBuildNumber("  build   NUMBER "))
        assertFalse(SetupScreen.isBuildNumber("Android version"))
        assertFalse(SetupScreen.isBuildNumber("Baseband version"))
        assertFalse(SetupScreen.isBuildNumber("TQ3A.230901.001"))
    }

    @Test
    fun samsungSoftwareInformation() {
        assertTrue(SetupScreen.isSoftwareInfo("Software information"))
        assertTrue(SetupScreen.isSoftwareInfo("Softwareinformationen"))
        assertFalse(SetupScreen.isSoftwareInfo("Software update"))
    }

    @Test
    fun wirelessDebuggingEntryButNotItsSwitchOrUsbDebugging() {
        assertTrue(SetupScreen.isWirelessDebugging("Wireless debugging"))
        assertTrue(SetupScreen.isWirelessDebugging("Kabelloses Debugging"))
        assertTrue(SetupScreen.isWirelessDebugging("Débogage sans fil"))
        assertTrue(SetupScreen.isWirelessDebugging("Debug wireless"))
        assertFalse(SetupScreen.isWirelessDebugging("USB debugging"))
        assertFalse(SetupScreen.isWirelessDebugging("Use wireless debugging"))
        assertTrue(SetupScreen.isUseWirelessDebugging("Use wireless debugging"))
        assertTrue(SetupScreen.isUseWirelessDebugging("Kabelloses Debugging verwenden"))
        assertTrue(SetupScreen.isUsbDebugging("USB-Debugging"))
        assertFalse(SetupScreen.isUsbDebugging("Wireless debugging"))
    }

    @Test
    fun pairWithCodeButNotWithQrCode() {
        assertTrue(SetupScreen.isPairWithCode("Pair device with pairing code"))
        assertTrue(SetupScreen.isPairWithCode("Gerät mit Kopplungscode koppeln"))
        assertTrue(SetupScreen.isPairWithCode("Associer l’appareil avec un code d’association"))
        assertTrue(SetupScreen.isPairWithCode("Accoppia dispositivo con codice di accoppiamento"))
        assertFalse(SetupScreen.isPairWithCode("Pair device with QR code"))
        assertFalse(SetupScreen.isPairWithCode("Gerät mit QR-Code koppeln"))
    }

    @Test
    fun readsTheCodeAndPortOfThePairingDialog() {
        val dialog = listOf(
            "Pair with device", "Wi-Fi pairing code", "482913", "IP address & Port", "192.168.1.23:37115", "Cancel",
        )
        assertEquals(SetupScreen.PairingDialog("482913", 37115), SetupScreen.pairingDialog(dialog))
        assertEquals(SetupScreen.PairingDialog("000123", 40001), SetupScreen.pairingDialog(listOf(" 000123 ", "[fe80::1%wlan0]:40001")))
    }

    @Test
    fun noDialogWithoutBothCodeAndPort() {
        // The Wireless debugging page behind the dialog: an address, but no code.
        assertNull(SetupScreen.pairingDialog(listOf("Wireless debugging", "IP address & Port", "192.168.1.23:41235")))
        assertNull(SetupScreen.pairingDialog(listOf("482913")))
        assertNull(SetupScreen.pairingDialog(listOf("4829134", "192.168.1.23:37115")))
        assertNull(SetupScreen.pairingDialog(listOf("482913", "192.168.1.23:99999")))
    }

    @Test
    fun addressPortOnlyForAWholeAddress() {
        assertEquals(41235, SetupScreen.addressPort("192.168.1.23:41235"))
        assertEquals(5555, SetupScreen.addressPort("[fe80::a1b2]:5555"))
        assertNull(SetupScreen.addressPort("Version 12:30"))
        assertNull(SetupScreen.addressPort("192.168.1.23"))
        assertNull(SetupScreen.addressPort("192.168.1.23:0"))
    }
}
