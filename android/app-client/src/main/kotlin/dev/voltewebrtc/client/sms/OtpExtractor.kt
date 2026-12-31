package dev.voltewebrtc.client.sms

/**
 * Strictly local OTP/verification code extractor for 1-tap Copy actions in SMS notifications & threads.
 */
object OtpExtractor {
    private val contextHint = Regex(
        pattern = """(?iu)\b(otp|code|passcode|pin|2fa|verify|verification|security|login|m[aã]|x[aá]c\s*th[uự]c|x[aá]c\s*nh[aậ]n|truy\s*c[aậ]p)\b""",
    )
    private val explicitLabeled = Regex(
        pattern = """(?iu)(?:otp|code|passcode|pin|m[aã](?:\s+x[aá]c\s+(?:th[uự]c|nh[aậ]n))?)\s*(?:l[aà]|is|:|=|-|#)?\s*([0-9]{4,8})(?![0-9]|[.,][0-9])""",
    )
    private val standaloneDigits = Regex("""(?<![0-9]|[0-9][.,])([0-9]{4,8})(?![0-9]|[.,][0-9])""")

    fun extract(body: String): String? {
        if (body.isBlank()) return null
        if (!contextHint.containsMatchIn(body)) return null

        explicitLabeled.find(body)?.groupValues?.getOrNull(1)?.let { return it }
        return standaloneDigits.find(body)?.groupValues?.getOrNull(1)
    }
}
