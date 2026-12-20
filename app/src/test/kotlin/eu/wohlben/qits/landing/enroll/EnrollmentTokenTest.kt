package eu.wohlben.qits.landing.enroll

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EnrollmentTokenTest {
    private val secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val device = "qits_onb_d_$secret"

    @Test
    fun `a bare device token is accepted`() {
        assertEquals(54, device.length)
        assertEquals(TokenInput.Device(device), EnrollmentToken.parse(device))
        assertEquals(TokenInput.Device(device), EnrollmentToken.parse("  $device\n"))
    }

    @Test
    fun `the redeem page's link gives its token from the fragment`() {
        assertEquals(TokenInput.Device(device), EnrollmentToken.parse("https://public.qits.wohlben.eu/onboarding/#t=$device"))
        assertEquals(TokenInput.Device(device), EnrollmentToken.parse("https://public.qits.wohlben.eu/onboarding/#x=1&t=$device"))
    }

    @Test
    fun `a token of another kind is refused with its kind`() {
        assertEquals(TokenInput.WrongKind(TokenKind.PERSON), EnrollmentToken.parse("qits_onb_p_$secret"))
        assertEquals(TokenInput.WrongKind(TokenKind.WORKSTATION), EnrollmentToken.parse("qits_onb_w_$secret"))
        assertEquals(
            TokenInput.WrongKind(TokenKind.TARGET),
            EnrollmentToken.parse("https://public.qits.wohlben.eu/onboarding/#t=qits_onb_t_$secret"),
        )
    }

    @Test
    fun `garbage is no token`() {
        for (input in listOf(
            "hello",
            "qits_onb_d_short",
            "qits_onb_x_$secret",
            "${device}A",
            "qits_onb_d_${secret.dropLast(1)}!",
            "https://public.qits.wohlben.eu/onboarding/",
            "https://public.qits.wohlben.eu/onboarding/#t=nonsense",
            "ftp://x/#t=$device",
        )) {
            assertEquals(TokenInput.Invalid, EnrollmentToken.parse(input), input)
        }
        assertEquals(TokenInput.Empty, EnrollmentToken.parse("   "))
    }

    @Test
    fun `a parsed token never prints itself`() {
        assertFalse(TokenInput.Device(device).toString().contains(secret))
    }

    @Test
    fun `the default name is the model as a DNS label`() {
        assertEquals("pixel-8-pro", DeviceName.defaultFor("Pixel 8 Pro"))
        assertEquals("sm-s918b", DeviceName.defaultFor("SM-S918B"))
        assertEquals("android", DeviceName.defaultFor("  ***  "))
        assertEquals("android", DeviceName.defaultFor(null))
        val long = DeviceName.defaultFor("x".repeat(62) + " y")
        assertEquals(62, long.length)
        assertTrue(DeviceName.isValid(long))
        assertTrue(DeviceName.isValid(DeviceName.defaultFor("a".repeat(100))))
    }

    @Test
    fun `the name rule is network-access's DNS label`() {
        assertTrue(DeviceName.isValid("pixel-8"))
        assertTrue(DeviceName.isValid("a"))
        assertTrue(DeviceName.isValid("a".repeat(63)))
        assertFalse(DeviceName.isValid("a".repeat(64)))
        assertFalse(DeviceName.isValid(""))
        assertFalse(DeviceName.isValid("-pixel"))
        assertFalse(DeviceName.isValid("pixel-"))
        assertFalse(DeviceName.isValid("Pixel"))
        assertFalse(DeviceName.isValid("pixel_8"))
    }
}
