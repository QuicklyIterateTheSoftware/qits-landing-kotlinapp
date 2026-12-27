package eu.wohlben.qits.landing.enroll

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConnectLinkTest {
    private val token = Fixtures.TOKEN

    private fun parse(input: String) = ConnectLink.parse(input, "wohlben.eu")

    private fun link(input: String) = assertInstanceOf(LinkInput.Link::class.java, parse(input))

    @Test
    fun `the public link says where to join, with which token and key`() {
        val link = link("  https://qits.public.wohlben.eu:8443/connect/?k=${Fixtures.KEY}#t=$token\n")

        assertEquals("https://qits.public.wohlben.eu:8443/connect/redeem", link.redeem.toString())
        assertEquals(token, link.token)
        assertEquals(Fixtures.KEY, link.downloadKey)
    }

    @Test
    fun `the link of the private network joins at the idp itself`() {
        assertEquals("https://idp.qits.wohlben.eu/idp/join/redeem", link("https://idp.qits.wohlben.eu/idp/join/#t=$token").redeem.toString())
        assertEquals("https://idp.qits.wohlben.eu/idp/join/redeem", link("https://idp.qits.wohlben.eu/idp/join#x=1&t=$token").redeem.toString())
    }

    @Test
    fun `a link to another platform is named and never used`() {
        for (host in listOf("wohlben.eu.evil.example", "evilwohlben.eu", "qits.public.example.org")) {
            assertEquals(LinkInput.OtherPlatform(host), parse("https://$host/connect/#t=$token"))
        }
        assertEquals(LinkInput.OtherPlatform("evil.example"), parse("https://qits.public.wohlben.eu@evil.example/connect/#t=$token"))
        // Below the domain too, only the platform's own two hosts connect devices.
        for (host in listOf("wohlben.eu", "ws-7.anything.wohlben.eu", "nodes.public.wohlben.eu", "public.qits.wohlben.eu", "qits.public.wohlben.eu.")) {
            assertEquals(LinkInput.OtherPlatform(host), parse("https://$host/connect/#t=$token"))
        }
        // A name before the host goes nowhere either.
        assertEquals("https://idp.qits.wohlben.eu/idp/join/redeem", link("https://a:b@idp.qits.wohlben.eu/idp/join/#t=$token").redeem.toString())
    }

    @Test
    fun `anything else is no link`() {
        val old = "qits_onb_d_${token.removePrefix("qits_idp_")}"
        for (input in listOf(
            "hello",
            token,
            old,
            "https://qits.public.wohlben.eu/onboarding/?k=${Fixtures.KEY}#t=$old",
            "http://qits.public.wohlben.eu/connect/#t=$token",
            "ftp://qits.public.wohlben.eu/connect/#t=$token",
            "https://qits.public.wohlben.eu/connect/",
            "https://qits.public.wohlben.eu/another/path#t=$token",
            "https://qits.public.wohlben.eu/idp/join/#t=$token",
            "https://idp.qits.wohlben.eu/connect/#t=$token",
            "https://qits.public.wohlben.eu/connect/?t=$token",
            "https://qits.public.wohlben.eu/connect/#t=nonsense",
            "https://qits.public.wohlben.eu/connect/#t=${token.replace("qk1.", "qk2.")}",
            "https://qits.public.wohlben.eu/connect/#t=${token.substringBefore('~')}~",
        )) {
            assertEquals(LinkInput.Invalid, parse(input), input)
        }
        assertEquals(LinkInput.Empty, parse("   "))
    }

    @Test
    fun `a parsed link never prints its token`() {
        val printed = link("https://qits.public.wohlben.eu/connect/?k=${Fixtures.KEY}#t=$token").toString()

        assertFalse(printed.contains(Fixtures.KEY))
        assertFalse(printed.contains(token.substringAfter('~')))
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
