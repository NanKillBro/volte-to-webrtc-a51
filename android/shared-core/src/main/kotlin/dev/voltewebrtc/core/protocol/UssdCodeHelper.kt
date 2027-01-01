package dev.voltewebrtc.core.protocol

/**
 * Classifies dialer input strings to distinguish carrier USSD/MMI codes (e.g. *101#, *100*PIN#, *#21#)
 * from normal voice calls and CLIR-prefixed phone numbers (e.g. *31#0901234567, #31#0901234567).
 */
object UssdCodeHelper {
    private val USSD_REGEX = Regex("^[#*][0-9#*]+#$")

    fun isUssdCode(raw: String): Boolean {
        val s = raw.trim()
        return s.length >= 3 && USSD_REGEX.matches(s) && s.any { it.isDigit() }
    }
}
