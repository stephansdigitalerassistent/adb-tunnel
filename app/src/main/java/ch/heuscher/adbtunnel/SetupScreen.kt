package ch.heuscher.adbtunnel

import java.util.Locale

/**
 * What [SetupService] looks for on Android's settings screens, apart from Android so it can be unit
 * tested. Settings entries carry no stable ids, so they are matched by their visible title in
 * German, English, French and Italian, including the wording of Samsung and Xiaomi where it
 * differs from AOSP. A title that is not known here leaves the step to the person: the service
 * then shows what to tap instead.
 */
internal object SetupScreen {
    /** The entry tapped 7 times to switch the developer options on. */
    fun isBuildNumber(title: String): Boolean = norm(title) in BUILD_NUMBER

    /** Samsung hides the build number one page deeper, under this entry of "About phone". */
    fun isSoftwareInfo(title: String): Boolean = norm(title) in SOFTWARE_INFO

    /** The Wireless debugging entry in the developer options. */
    fun isWirelessDebugging(title: String): Boolean = norm(title) in WIRELESS_DEBUGGING

    /** The entry on the Wireless debugging page that opens the dialog with a six-digit code. */
    fun isPairWithCode(title: String): Boolean {
        val t = norm(title)
        return PAIR_WITH_CODE.any { words -> words.all { it in t } }
    }

    /** The main switch's label on the Wireless debugging page (AOSP; Samsung shows only On/Off). */
    fun isUseWirelessDebugging(title: String): Boolean = norm(title) in USE_WIRELESS_DEBUGGING

    /** An entry only the developer options list has, so a page showing it is not the Wireless debugging page. */
    fun isUsbDebugging(title: String): Boolean = norm(title) in USB_DEBUGGING

    data class PairingDialog(val code: String, val port: Int)

    /**
     * Android's "Pair with device" dialog: a six-digit code and "IP address & Port" as
     * `192.168.1.23:37115` (or `[fe80::1]:37115`). Null while either is missing.
     */
    fun pairingDialog(texts: List<String>): PairingDialog? {
        val code = texts.map(String::trim).firstOrNull { CODE.matches(it) } ?: return null
        val port = texts.firstNotNullOfOrNull(::addressPort) ?: return null
        return PairingDialog(code, port)
    }

    /** The port of an `address:port` text such as the Wireless debugging page shows. */
    fun addressPort(text: String): Int? {
        val match = ADDRESS.matchEntire(text.trim()) ?: return null
        return match.groupValues[1].toIntOrNull()?.takeIf { it in 1..65535 }
    }

    private fun norm(text: String): String =
        text.trim().lowercase(Locale.ROOT).replace('’', '\'').replace(Regex("\\s+"), " ")

    private val CODE = Regex("^\\d{6}$")
    private val ADDRESS = Regex("^(?:\\d{1,3}(?:\\.\\d{1,3}){3}|\\[[0-9a-fA-F:.%a-zA-Z]+\\]):(\\d{1,5})$")

    private val BUILD_NUMBER = setOf(
        "build number", "build-nummer", "buildnummer", "build nummer",
        "numéro de build", "numéro de version", "numero build", "numero di build", "numero della build",
        // Xiaomi: the MIUI or HyperOS version entry plays the role of the build number.
        "miui version", "miui-version", "version de miui", "versione miui",
        "os version", "hyperos version", "hyperos-version", "version de hyperos", "versione hyperos",
    )

    private val SOFTWARE_INFO = setOf(
        "software information", "softwareinformationen", "software-informationen",
        "informations sur le logiciel", "informazioni software", "informazioni sul software",
    )

    private val WIRELESS_DEBUGGING = setOf(
        "wireless debugging", "wireless-debugging",
        "debugging über wlan", "kabelloses debugging", "wlan-debugging", "drahtloses debugging",
        "débogage sans fil", "débogage via wi-fi", "débogage wi-fi",
        "debug wireless", "debug wireless (wi-fi)", "debug tramite wi-fi",
    )

    private val USE_WIRELESS_DEBUGGING = setOf(
        "use wireless debugging", "wireless debugging verwenden", "kabelloses debugging verwenden",
        "debugging über wlan verwenden", "utiliser le débogage sans fil", "usa debug wireless",
        "utilizza debug wireless",
    )

    private val USB_DEBUGGING = setOf("usb debugging", "usb-debugging", "débogage usb", "debug usb")

    /** Each entry: words that must all be in the title. */
    private val PAIR_WITH_CODE = listOf(
        listOf("pair", "pairing code"),
        listOf("koppeln", "kopplungscode"),
        listOf("associer", "code d'association"),
        listOf("associer", "code d'appairage"),
        listOf("accoppia", "codice di accoppiamento"),
    )
}
