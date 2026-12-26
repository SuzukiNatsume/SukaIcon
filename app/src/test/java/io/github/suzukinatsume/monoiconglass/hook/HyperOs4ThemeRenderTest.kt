package io.github.suzukinatsume.monoiconglass.hook

import io.github.suzukinatsume.monoiconglass.theme.archive.RootShellAppIcons
import io.github.suzukinatsume.monoiconglass.theme.render.GlassMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Base64

class HyperOs4ThemeRenderTest {
    @get:Rule val temp = TemporaryFolder()
    private val black = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGNgAAAAAgABSK+kcQAAAABJRU5ErkJggg==")
    private val white = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGP4DwABAQEAsTj2FAAAAABJRU5ErkJggg==")

    @Test fun packageCacheChangesWithGlassAndBaseOrSplitUpdates() {
        fun stamp(environment: String = "light", version: Long = 1L,
                  updated: Long = 100L, base: String = "/base.apk", splits: Array<String>? = null) =
            HyperOs4ThemeRenderer.apkStamp(environment, version, updated, base, splits)
        val initial = stamp()
        assertEquals(initial, stamp(splits = emptyArray()))
        assertNotEquals(initial, stamp("dark"))
        assertNotEquals(initial, stamp(updated = 101L))
        assertNotEquals(initial, stamp(version = 2L))
        assertNotEquals(initial, stamp(base = "/reinstalled/base.apk"))
        assertNotEquals(initial, stamp(splits = arrayOf("/feature.apk")))
    }

    @Test fun packageArtworkKeepsTheIndependentLauncherActivityEntries() {
        val pkg = "com.example"
        val packageIcon = File("package")
        val main = File("main")
        val alternate = File("alternate")
        val entries = ThemeIconEntries.entries(pkg, ".Main",
            linkedMapOf(".Main" to main, ".Alternate" to alternate), packageIcon)
        val prefix = "res/drawable-xxhdpi/$pkg"
        assertEquals(mapOf("$prefix.png" to packageIcon, "$prefix.Main.png" to main,
            "$prefix.Alternate.png" to alternate), entries)
    }

    @Test fun shellAppTargetClassEmitsBothPackageAndActivityEntries() {
        val image = File("shell")
        assertEquals(
            mapOf(
                "res/drawable-xxhdpi/com.miui.passwords.png" to image,
                "res/drawable-xxhdpi/com.miui.passwords.PasswordMainActivity.png" to image,
            ),
            ThemeIconEntries.entries(
                "com.miui.passwords",
                "com.miui.passwords.PasswordMainActivity",
                mapOf("com.miui.passwords.PasswordMainActivity" to image),
                image,
            ),
        )
        assertEquals(
            mapOf(
                "res/drawable-xxhdpi/com.xiaomi.finddevice.png" to image,
                "res/drawable-xxhdpi/com.xiaomi.finddevice.ui.FindMainActivity.png" to image,
            ),
            ThemeIconEntries.entries(
                "com.xiaomi.finddevice",
                "com.xiaomi.finddevice.ui.FindMainActivity",
                mapOf("com.xiaomi.finddevice.ui.FindMainActivity" to image),
                image,
            ),
        )
    }

    @Test fun launcherShortcutIntentParsingAndZipCandidatesCoverAllItemType1Shortcuts() {
        assertEquals(
            "com.xiaomi.finddevice.ui.FindMainActivity",
            RootShellAppIcons.parseComponentClass(
                "#Intent;action=android.intent.action.MAIN;category=android.intent.category.DEFAULT;component=com.xiaomi.finddevice/.ui.FindMainActivity;end",
            ),
        )
        assertEquals(
            "com.miui.gamebooster.ui.MainActivity",
            RootShellAppIcons.parseComponentClass(
                "#Intent;action=android.intent.action.MAIN;component=com.miui.securitycenter/com.miui.gamebooster.ui.MainActivity;end",
            ),
        )
        assertNull(RootShellAppIcons.parseComponentClass("#Intent;action=android.intent.action.VIEW;end"))
        assertEquals(
            listOf(
                "res/drawable-xxhdpi/com.miui.securitycenter#com.miui.gamebooster.ui.MainActivity.png",
                "res/drawable-xxhdpi/com.miui.securitycenter.png",
            ),
            RootShellAppIcons.iconEntryCandidates("com.miui.securitycenter", "com.miui.gamebooster.ui.MainActivity"),
        )
        assertEquals(
            listOf(
                "res/drawable-xxhdpi/com.miui.passwords.PasswordMainActivity.png",
                "res/drawable-xxhdpi/com.miui.passwords.png",
            ),
            RootShellAppIcons.iconEntryCandidates("com.miui.passwords", ".PasswordMainActivity"),
        )
    }

    @Test fun activityEntriesPreserveCaseAndThePrimaryLaunchAlias() {
        val pkg = "com.MobileTicket"
        val main = File("main")
        val other = File("second")
        val foreign = File("foreign")
        val icons = ThemeIconEntries.entries(pkg, ".Main", linkedMapOf(
            ".Secondary" to other, ".Main" to main, "com.MobileTicketing.External" to foreign))
        val prefix = "res/drawable-xxhdpi/$pkg"
        assertEquals(mapOf("$prefix.png" to main, "$prefix.Main.png" to main,
            "$prefix.Secondary.png" to other, "$prefix#com.MobileTicketing.External.png" to foreign), icons)
        assertTrue(ThemeIconEntries.entries(pkg, ".Removed", emptyMap()).isEmpty())
        assertEquals(other, ThemeIconEntries.entries(pkg, ".Removed", mapOf(".Secondary" to other))["$prefix.png"])
    }

    @Test fun keepsPackageFallbackWhenActivityCannotBeStoredInOneZipEntry() {
        val pkg = "com.example"
        val main = File("main")
        val alternate = File("alternate")
        val mainAlias = "$pkg.Bad/Name"
        val rendered = linkedMapOf(
            mainAlias to main,
            "$pkg.Bad\\Name" to alternate,
            "$pkg.Bad\tName" to alternate,
            "$pkg.Bad\nName" to alternate,
            "$pkg.\uD800" to alternate,
            "$pkg." + "a".repeat(1024) to alternate,
            "$pkg.Main" to alternate,
        )
        val prefix = "res/drawable-xxhdpi/$pkg"
        assertEquals(mapOf("$prefix.png" to main, "$prefix.Main.png" to alternate),
            ThemeIconEntries.entries(pkg, mainAlias, rendered))
    }

    @Test fun sharesCachedRendersAcrossBatchesAndReplacesOnlyTheRequestedPackage() {
        val cacheDirectory = temp.newFolder()
        val first = ThemePngCache(cacheDirectory, temp.newFolder())
        val previous = first.png("com.example", "component", false) { it.writeBytes(black); true }!!
        first.png("com.example.extra", "other", false) { it.writeBytes(black); true }
        val next = ThemePngCache(cacheDirectory, temp.newFolder())
        val hit = next.png("com.example", "component", false) { error("cache hit rendered again") }
        assertArrayEquals(black, hit!!.readBytes())
        val forced = ThemePngCache(cacheDirectory, temp.newFolder()).png("com.example", "component", true) {
            it.writeBytes(white)
            true
        }
        assertArrayEquals(white, forced!!.readBytes())
        assertArrayEquals(black, previous.readBytes())
        first.retain("com.example", emptySet())
        assertFalse(File(cacheDirectory, "com.example").exists())
        assertTrue(File(cacheDirectory, "com.example.extra/other.png").isFile)
        assertArrayEquals(white, forced.readBytes())
    }

    @Test fun failedReplacementLeavesThePreviousCompletePng() {
        val root = temp.newFolder()
        val first = ThemePngCache(root, temp.newFolder())
        first.png("com.example", "component", false) { it.writeBytes(black); true }
        val next = ThemePngCache(root, temp.newFolder())
        try {
            next.png("com.example", "component", true) {
                it.writeText("partial")
                throw IOException("render interrupted")
            }
            error("expected render failure")
        } catch (_: IOException) {}
        val result = next.png("com.example", "component", false) { error("previous cache lost") }
        assertArrayEquals(black, result!!.readBytes())
    }

    @Test fun truncatedCachedImageIsRenderedAgain() {
        val root = temp.newFolder()
        val cache = ThemePngCache(root, temp.newFolder())
        val dir = File(root, "com.example")
        assertTrue(dir.mkdir())
        File(dir, "component.png").writeBytes(black.copyOf(black.size - 4))
        val image = cache.png("com.example", "component", false) { it.writeBytes(white); true }
        assertArrayEquals(white, image!!.readBytes())
    }

    @Test fun defaultThemeIconLookupPrioritizesActivityNameAndLayeredSelection() {
        val root = temp.newFolder("miui_mod_icons")
        val dyn = File(root, "dynamic/com.android.settings").apply { mkdirs() }
        File(root, "com.android.settings.png").writeBytes(black)
        File(dyn, "0.png").writeBytes(black)
        File(dyn, "1.png").writeBytes(white)
        File(root, "com.android.contacts.png").writeBytes(black)
        File(root, "com.android.contacts.activities.TwelveKeyDialer.png").writeBytes(white)

        val settings = HyperOs4DefaultThemeIcons.locate(
            "com.android.settings", ".MainSettings", allowPackageFallback = true, roots = listOf(root),
        )!!
        assertEquals(File(root, "com.android.settings.png"), settings.flat)
        assertEquals(File(dyn, "0.png"), settings.layerBg)
        assertEquals(File(dyn, "1.png"), settings.layerFg)

        val dialer = HyperOs4DefaultThemeIcons.locate(
            "com.android.contacts", "com.android.contacts.activities.TwelveKeyDialer",
            allowPackageFallback = false, roots = listOf(root),
        )!!
        assertEquals(File(root, "com.android.contacts.activities.TwelveKeyDialer.png"), dialer.flat)

        // Neutral background prefers layered; saturated background with heavy soft drop-shadow prefers flat.
        val sz = 36
        val neutralBg = IntArray(sz * sz) { 0xffd8dce0.toInt() }
        val greenBg = IntArray(sz * sz) { 0xff10c840.toInt() }
        val softShadowFg = IntArray(sz * sz) { i -> if ((i % sz) < sz / 2) 0x80ffffff.toInt() else -1 }
        val crispFg = IntArray(sz * sz) { i -> if ((i % sz) < sz / 2) 0 else -1 }
        assertTrue(HyperOs4DefaultThemeIcons.preferLayered(neutralBg, softShadowFg, sz, sz))
        assertTrue(HyperOs4DefaultThemeIcons.preferLayered(greenBg, crispFg, sz, sz))
        assertFalse(HyperOs4DefaultThemeIcons.preferLayered(greenBg, softShadowFg, sz, sz))
    }

    @Test fun dynamicLayerPreservesTransparentPixelsAndLuminanceDetail() {
        val pixels = intArrayOf(0x00ffffff, 0x80282a2e.toInt(), 0xfff8f8f8.toInt())
        for (mode in listOf(GlassMode.LIGHT, GlassMode.DARK)) {
            val output = HyperOs4DynamicIcons.styleLayer(pixels, mode)
            assertEquals(0, output[0])
            assertTrue((output[1] ushr 24) in 1..70)
            assertTrue((output[2] ushr 24) > 200)
        }
    }
}
