package com.nekolaska.apk

import com.reandroid.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DecodedApkResourcesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun patchesOnlyTheBasePackageAndUsesItsQualifiedResourceSlots() {
        val decoded = temp.newFolder("decoded")
        val unrelated = decoded.packageDirectory(1, "com.example.library")
        val base = decoded.packageDirectory(7, "com.example.runtime")
        val defaultName = base.writeFixture("res/values/strings.xml", """<resources><string name="brand">old</string></resources>""")
        val chineseName = base.writeFixture("res/values-zh/strings.xml", """<resources><item type="string" name="brand">旧名称</item></resources>""")
        val unrelatedName = unrelated.writeFixture("res/values/strings.xml", """<resources><string name="brand">library</string></resources>""")
        val normalIcon = base.writeFixture("res/mipmap-mdpi/launcher.png", "default bitmap")
        val largeIcon = base.writeFixture("res/mipmap-xxhdpi/launcher.png", "large bitmap")
        val splashIcon = base.writeFixture("res/drawable/icon.png", "splash bitmap")
        val libraryIcon = unrelated.writeFixture("res/mipmap-mdpi/launcher.png", "library bitmap")
        val customIcon = temp.newFile("icon.png").apply { writeText("project bitmap") }

        val resources = DecodedApkResources.open(decoded, "com.example.runtime")
        val label = "新名称 & <测试>"
        assertTrue(resources.replaceLabel("@com.example.runtime:string/brand", label))
        resources.replaceIcon(customIcon, "@mipmap/launcher", "@com.example.runtime:mipmap/launcher")
        resources.renamePackage("com.example.project")

        val metadata = JSONObject(base.resolve("package.json"))
        assertEquals("com.example.project", metadata.getString("package_name"))
        assertEquals("com.example.runtime", metadata.getJSONObject("details").getString("package_name"))
        assertEquals("com.example.library", JSONObject(unrelated.resolve("package.json")).getString("package_name"))
        assertEquals(label, readBuildXml(defaultName).documentElement.textContent)
        assertEquals(label, readBuildXml(chineseName).documentElement.textContent)
        assertEquals("library", readBuildXml(unrelatedName).documentElement.textContent)
        for (file in listOf(normalIcon, largeIcon, splashIcon)) assertEquals("project bitmap", file.readText())
        assertEquals("library bitmap", libraryIcon.readText())
    }

    @Test
    fun leavesQualifiedLabelsAloneWhenThereIsNoDefaultLabelResource() {
        val decoded = temp.newFolder("decoded")
        val base = decoded.packageDirectory(7, "com.example.runtime")
        val resource = """<resources><string name="brand">旧名称</string></resources>"""
        val localized = base.writeFixture("res/values-zh/strings.xml", resource)
        val resources = DecodedApkResources.open(decoded, "com.example.runtime")

        assertFalse(resources.replaceLabel("@string/brand", "Project name"))
        assertEquals(resource, localized.readText())
    }

    @Test
    fun doesNotReplaceLabelsUsedByAliasesInQualifiedValues() {
        val decoded = temp.newFolder("decoded")
        val base = decoded.packageDirectory(7, "com.example.runtime")
        val defaultXml = """<resources><string name="brand">Base label</string></resources>"""
        val aliasXml = """<resources><item name="screen_title" type="string">@*com.example.runtime:string/brand</item></resources>"""
        val label = base.writeFixture("res/values/strings.xml", defaultXml)
        val alias = base.writeFixture("res/values-night/aliases.xml", aliasXml)
        val resources = DecodedApkResources.open(decoded, "com.example.runtime")

        assertFalse(resources.replaceLabel("@string/brand", "Project name"))
        assertEquals(defaultXml, label.readText())
        assertEquals(aliasXml, alias.readText())
    }

    @Test
    fun rejectsAuthorityReferencesWithQualifiedVariantsOrIndirectValues() {
        val decoded = temp.newFolder("decoded")
        val base = decoded.packageDirectory(7, "com.example.runtime")
        base.writeFixture("res/values/strings.xml", """
            <resources>
                <string name="authorities">startup.com.example.runtime</string>
                <string name="indirect">@string/authorities</string>
            </resources>
        """.trimIndent())
        base.writeFixture("res/values-land/aliases.xml", """
            <resources><item type="string" name="authorities">org.vendor.provider</item></resources>
        """.trimIndent())
        val resources = DecodedApkResources.open(decoded, "com.example.runtime")

        assertThrows(IOException::class.java) { resources.fixedString("@string/authorities") }
        assertThrows(IOException::class.java) { resources.fixedString("@string/indirect") }
        assertThrows(IOException::class.java) { resources.fixedString("@android:string/ok") }
    }

    @Test
    fun rejectsAnUnrecognizedIconAndXmlDeclarationsBeforeApplyingEdits() {
        val decoded = temp.newFolder("decoded")
        val base = decoded.packageDirectory(3, "com.example.runtime")
        val icon = base.writeFixture("res/drawable/icon.png", "base icon")
        base.writeFixture("res/values/strings.xml", """<!DOCTYPE resources><resources><string name="brand">old</string></resources>""")
        val custom = temp.newFile("icon.png").apply { writeText("project icon") }
        val resources = DecodedApkResources.open(decoded, "com.example.runtime")

        assertThrows(IOException::class.java) { resources.replaceIcon(custom, "@drawable/icon", "@mipmap/missing") }
        assertEquals("base icon", icon.readText())
        assertThrows(IOException::class.java) { resources.replaceLabel("@string/brand", "replacement") }
    }

    private fun File.packageDirectory(index: Int, name: String): File = resolve("resources/package_$index").apply {
        mkdirs()
        resolve("package.json").writeText("""{"package_name":"$name","details":{"package_name":"$name"}}""")
    }

    private fun File.writeFixture(relative: String, contents: String): File = resolve(relative).apply {
        parentFile!!.mkdirs()
        writeText(contents)
    }
}
