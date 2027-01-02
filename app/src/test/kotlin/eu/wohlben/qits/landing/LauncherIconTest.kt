package eu.wohlben.qits.landing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards the unified QITS goblin adaptive launcher icon (qits-6228).
 */
class LauncherIconTest {
    private fun parseXml(path: String): Document {
        val file = File(path)
        assertTrue(file.isFile, "Expected XML file at $path")
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
    }

    @Test
    fun `manifest uses mipmap adaptive launcher icons and legacy drawable placeholder is removed`() {
        val manifest = parseXml("src/main/AndroidManifest.xml")
        val application = manifest.getElementsByTagName("application").item(0) as Element

        assertEquals("@mipmap/ic_launcher", application.getAttribute("android:icon"))
        assertEquals("@mipmap/ic_launcher_round", application.getAttribute("android:roundIcon"))
        assertFalse(
            File("src/main/res/drawable/ic_launcher.xml").exists(),
            "Legacy placeholder res/drawable/ic_launcher.xml must be removed",
        )
    }

    @Test
    fun `adaptive icon mipmaps wire background, foreground, and monochrome layers`() {
        for (name in listOf("ic_launcher.xml", "ic_launcher_round.xml")) {
            val doc = parseXml("src/main/res/mipmap-anydpi/$name")
            val root = doc.documentElement
            assertEquals("adaptive-icon", root.tagName, name)

            fun layerDrawable(tag: String): String {
                val nodes = root.getElementsByTagName(tag)
                assertEquals(1, nodes.length, "$name must declare one <$tag>")
                return (nodes.item(0) as Element).getAttribute("android:drawable")
            }

            assertEquals("@drawable/ic_launcher_background", layerDrawable("background"), name)
            assertEquals("@drawable/ic_launcher_foreground", layerDrawable("foreground"), name)
            assertEquals("@drawable/ic_launcher_monochrome", layerDrawable("monochrome"), name)
        }
    }

    @Test
    fun `all adaptive icon layer vectors declare 108dp viewports and required goblin structure`() {
        val layers = listOf(
            "src/main/res/drawable/ic_launcher_background.xml",
            "src/main/res/drawable/ic_launcher_foreground.xml",
            "src/main/res/drawable/ic_launcher_monochrome.xml",
        )

        for (path in layers) {
            val root = parseXml(path).documentElement
            assertEquals("vector", root.tagName, path)
            assertEquals("108dp", root.getAttribute("android:width"), path)
            assertEquals("108dp", root.getAttribute("android:height"), path)
            assertEquals("108", root.getAttribute("android:viewportWidth"), path)
            assertEquals("108", root.getAttribute("android:viewportHeight"), path)
        }

        val background = parseXml("src/main/res/drawable/ic_launcher_background.xml")
        val bgPath = background.getElementsByTagName("path").item(0) as Element
        assertEquals("#FFF5F6F4", bgPath.getAttribute("android:fillColor"))

        val foreground = parseXml("src/main/res/drawable/ic_launcher_foreground.xml")
        val fgRootGroup = foreground.getElementsByTagName("group").item(0) as Element
        assertEquals("23.33", fgRootGroup.getAttribute("android:translateX"))
        assertEquals("25.35", fgRootGroup.getAttribute("android:translateY"))
        assertEquals("0.9184", fgRootGroup.getAttribute("android:scaleX"))
        assertEquals("0.9184", fgRootGroup.getAttribute("android:scaleY"))
        assertTrue(foreground.getElementsByTagName("gradient").length >= 7, "Expected radial gradients for skin, eyes, and eye glows")
        assertEquals(1, foreground.getElementsByTagName("clip-path").length, "Expected mouth clip-path for teeth")

        val monochrome = parseXml("src/main/res/drawable/ic_launcher_monochrome.xml")
        val monoRootGroup = monochrome.getElementsByTagName("group").item(0) as Element
        assertEquals("23.33", monoRootGroup.getAttribute("android:translateX"))
        assertEquals("25.35", monoRootGroup.getAttribute("android:translateY"))
        assertEquals("0.9184", monoRootGroup.getAttribute("android:scaleX"))
        assertEquals("0.9184", monoRootGroup.getAttribute("android:scaleY"))
        val monoPaths = monochrome.getElementsByTagName("path")
        assertTrue(monoPaths.length > 0)
        val fillTypes = (0 until monoPaths.length).map { (monoPaths.item(it) as Element).getAttribute("android:fillType") }
        assertTrue("evenOdd" in fillTypes, "Expected evenOdd negative-space cutouts in monochrome vector")
        for (i in 0 until monoPaths.length) {
            val fillColor = (monoPaths.item(i) as Element).getAttribute("android:fillColor")
            assertEquals("#FF000000", fillColor, "Monochrome paths must use single-colour #FF000000 fill")
        }
    }
}
