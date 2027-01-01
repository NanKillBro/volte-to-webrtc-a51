package dev.voltewebrtc.client.sms

import dev.voltewebrtc.client.data.LocalContactResolver
import dev.voltewebrtc.client.data.SmsStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SmsHelpersTest {
    @Test
    fun `extracts English and Vietnamese OTP verification codes`() {
        assertEquals("482910", OtpExtractor.extract("Mã xác thực OTP của bạn là 482910. Không chia sẻ!"))
        assertEquals("739201", OtpExtractor.extract("Your Google verification code is 739201"))
        assertEquals("1234", OtpExtractor.extract("Vietcombank: Ma xac nhan giao dich: 1234 (hieu luc 2 phut)"))
        assertNull(OtpExtractor.extract("Tai khoan +100,000 VND luc 14:30"))
        assertNull(OtpExtractor.extract("Hello, call me back at 0901234567"))
    }

    @Test
    fun `normalizes Vietnamese phone numbers and preserves alphanumeric sender IDs`() {
        assertEquals("0901234567", SmsStore.normalizeThreadKey("+84 901 234 567"))
        assertEquals("0901234567", SmsStore.normalizeThreadKey("84901234567"))
        assertEquals("0901234567", SmsStore.normalizeThreadKey("0901-234-567"))
        assertEquals("vietcombank", SmsStore.normalizeThreadKey("Vietcombank"))
        assertEquals("900", SmsStore.normalizeThreadKey("900"))
    }

    @Test
    fun `folds Vietnamese diacritics for local contact search`() {
        assertEquals("nguyen van dat", LocalContactResolver.foldDiacritics("Nguyễn Văn Đạt"))
        assertEquals("tran thi hoa", LocalContactResolver.foldDiacritics("Trần Thị Hoa"))
    }
}
