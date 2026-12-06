package com.nekolaska.apk

import com.nekolaska.data.InitConfigContract
import com.nekolaska.ktx.io.InitConfigLock
import com.nekolaska.utils.CompileUtil
import com.reandroid.app.AndroidManifest
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.luaj.LuaError
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BuildInputsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun freezesMetadataAssetsAndLuaWithoutTouchingTheOriginal() {
        val project = temp.newFolder("Original project").canonicalFile
        val initSource = "package_name = 'com.example.app'\ncustom_setting = must_not_run()\n"
        val init = project.resolve("init.lua").apply { writeText(initSource) }
        val welcome = project.resolve("welcome.lua").apply { writeText("return { background = '#ffffff' }") }
        val icon = project.resolve("icon.png").apply { writeText("project icon") }
        val nested = project.resolve("nested").apply { mkdir() }
        nested.resolve("icon.png").writeText("nested icon")
        nested.resolve("main.LUA").writeText("return 5")
        nested.resolve("main.LUA.tmp").writeText("this is an asset, not a compiler scratch file")
        nested.resolve("empty").mkdir()
        val frozen = File(temp.root, "frozen")
        snapshotProject(project, frozen)
        val compiled = File(temp.root, "compiled")
        val prepared = FrozenProject(frozen, keepIcon = false, compiledLua = compiled)
        val config = prepared.prepareInitConfig(project.name, baseTryLoopTransferAbi = 0)
        prepared.prepareLua(baseTryLoopTransferAbi = 0) {}

        init.writeText("package_name = 'com.example.changed'")
        welcome.delete()
        icon.writeText("different icon")
        nested.resolve("main.LUA").writeText("new version")

        val assets = File(temp.root, "assets")
        prepared.copyAssets(assets) {}
        assertEquals("Original project", config.appName)
        assertEquals("com.example.app", config.packageName)
        assertEquals("1.0", config.versionName)
        assertEquals(100, config.versionCode)
        assertEquals(21, config.minSDK)
        assertEquals(29, config.targetSDK)
        assertEquals(initSource, frozen.resolve("init.lua").readText())
        assertEquals("return { background = '#ffffff' }", prepared.welcome!!.readText())
        assertEquals("project icon", prepared.icon!!.readText())
        assertFalse(assets.resolve("icon.png").exists())
        assertEquals("nested icon", assets.resolve("nested/icon.png").readText())
        assertEquals("this is an asset, not a compiler scratch file", assets.resolve("nested/main.LUA.tmp").readText())
        assertTrue(assets.resolve("nested/empty").isDirectory)
        for (lua in listOf("init.lua", "welcome.lua", "nested/main.LUA")) {
            assertEquals(0x1b, assets.resolve(lua).inputStream().use { it.read() })
            assertTrue(compiled.resolve(lua).readBytes().contentEquals(assets.resolve(lua).readBytes()))
        }
    }

    @Test
    fun reportsTheFieldAndLineForInvalidInitMetadata() {
        val project = temp.newFolder("frozen")
        project.resolve("init.lua").writeText("-- package setup\npackage_name = 'not a package'\n")
        val prepared = FrozenProject(project, keepIcon = true, compiledLua = null)

        val error = assertThrows(IOException::class.java) { prepared.prepareInitConfig("Demo", 0) }
        assertTrue(error.message, error.message.orEmpty().contains("init.lua:2:"))
        assertTrue(error.message, error.message.orEmpty().contains("package_name"))
    }

    @Test
    fun reportsLuaSyntaxErrorsEvenWhenKeepingSourceAssets() {
        val project = temp.newFolder("frozen")
        val source = "package_name = 'com.example.app'\ncustom_setting = must_not_run(1 + * 2)\n"
        project.resolve("init.lua").writeText(source)
        assertTrue(InitConfigContract.read(source, "Demo").validationErrors().isEmpty())
        val prepared = FrozenProject(project, keepIcon = true, compiledLua = null)

        val error = assertThrows(IOException::class.java) { prepared.prepareInitConfig("Demo", 0) }
        assertTrue(error.message, error.message.orEmpty().contains("init.lua:2:"))
        assertTrue(error.cause is LuaError)
    }

    @Test
    fun precompilesBomPrefixedInitLikePlainUtf8WithoutChangingTheSource() {
        val project = temp.newFolder("frozen")
        val source = "package_name = 'com.example.app'\r\n"
        val init = project.resolve("init.lua").apply { writeText("\uFEFF$source") }
        val compiled = File(temp.root, "compiled")
        val prepared = FrozenProject(project, keepIcon = true, compiledLua = compiled)

        val asIs = FrozenProject(project, keepIcon = true, compiledLua = null)
        val unsupported = assertThrows(IOException::class.java) {
            asIs.prepareInitConfig("Demo", 0, requireInitAssignments = true)
        }
        assertTrue(unsupported.message.orEmpty().contains("BOM"))
        assertEquals("com.example.app", asIs.prepareInitConfig("Demo", 0).packageName)
        prepared.prepareInitConfig("Demo", 0, requireInitAssignments = true)
        val bytecode = compiled.resolve("init.lua").readBytes()
        assertEquals("\uFEFF$source", init.readText())
        init.writeText(source)
        prepared.prepareInitConfig("Demo", 0)
        assertArrayEquals(bytecode, compiled.resolve("init.lua").readBytes())

        val nested = project.resolve("nested.lua").apply { writeText("\uFEFF$source") }
        val withNested = FrozenProject(project, keepIcon = true, compiledLua = compiled)
        withNested.prepareLua(0) {}
        val nestedBytecode = compiled.resolve(nested.name).readBytes()
        assertEquals("\uFEFF$source", nested.readText())
        nested.writeText(source)
        withNested.prepareLua(0) {}
        assertArrayEquals(nestedBytecode, compiled.resolve(nested.name).readBytes())
    }

    @Test
    fun returnedInitTableRequiresItsOwnCapabilityInBothModes() {
        val project = temp.newFolder("frozen")
        val source = "\uFEFF-- project config\nlocal value = 1\nreturn { package_name = 'com.example.app' }\n"
        project.resolve("init.lua").writeText(source)
        val compiled = File(temp.root, "compiled")
        for (output in listOf(null, compiled)) {
            val prepared = FrozenProject(project, keepIcon = true, compiledLua = output)
            val error = assertThrows(IOException::class.java) {
                prepared.prepareInitConfig("Demo", 1, requireInitAssignments = true)
            }
            assertTrue(error.message.orEmpty().contains("Returned tables"))
            val config = prepared.prepareInitConfig("Demo", 0, requireInitAssignments = false)
            assertEquals("com.example.app", config.packageName)
        }
        assertEquals(source, project.resolve("init.lua").readText())
    }

    @Test
    fun checksRootMainLuaAsAnEntryAndPreservesScriptBytesOnLegacyBase() {
        val project = temp.newFolder("frozen")
        val configSource = "-- return { }\r\npackage_name = 'com.example.app'\r\n"
        project.resolve("init.lua").writeText(configSource)
        val nested = project.resolve("nested").apply { mkdir() }
        val module = nested.resolve("main.lua").apply { writeText("return must_not_run()\r\n") }
        val binary = project.resolve("main.luac").apply {
            writeText("return must_not_run()")
            CompileUtil.dump(this)
        }
        val preparedWithoutEntry = FrozenProject(project, keepIcon = true, compiledLua = null)
        assertFalse(preparedWithoutEntry.hasLaunchScript)
        val entry = binary.copyTo(project.resolve("main.lua"))

        val prepared = FrozenProject(project, keepIcon = true, compiledLua = null)
        assertTrue(prepared.hasLaunchScript)
        prepared.prepareInitConfig("Demo", 0, requireInitAssignments = true)
        prepared.prepareLua(0) {}
        val assets = File(temp.root, "assets")
        prepared.copyAssets(assets) {}
        for (file in listOf(entry, binary, module, project.resolve("init.lua"))) {
            assertArrayEquals(file.readBytes(), assets.resolve(file.relativeTo(project)).readBytes())
        }
    }

    @Test
    fun detectsChangesWhileCopyingEvenWhenFileSizeStaysTheSame() {
        val project = temp.newFolder("live").canonicalFile
        val input = project.resolve("main.lua").apply { writeText("return 1") }
        val target = File(temp.root, "frozen")
        var changed = false
        val error = assertThrows(IOException::class.java) {
            snapshotProject(project, target) {
                if (!changed && target.resolve("main.lua").length() > 0) {
                    changed = true
                    input.writeText("return 2")
                }
            }
        }
        assertTrue(changed)
        assertTrue(error.message.orEmpty().contains("Project files changed"))
    }

    @Test
    fun snapshotSkipsInitLockFilesAtEveryDepthButKeepsOtherHiddenAssets() {
        val project = temp.newFolder("live").canonicalFile
        val nested = project.resolve("nested").apply { mkdir() }
        val rootLock = project.resolve(InitConfigLock.FILE_NAME).apply { writeText("root lock") }
        val nestedLock = nested.resolve(InitConfigLock.FILE_NAME).apply { writeText("nested lock") }
        val hiddenAsset = nested.resolve("${InitConfigLock.FILE_NAME}.txt").apply { writeText("real asset") }
        val directory = nested.resolve("assets/${InitConfigLock.FILE_NAME}").apply { mkdirs() }
        val directoryAsset = directory.resolve("content.txt").apply { writeText("real directory") }
        val target = File(temp.root, "frozen")

        snapshotProject(project, target)

        assertFalse(target.resolve(rootLock.relativeTo(project)).exists())
        assertFalse(target.resolve(nestedLock.relativeTo(project)).exists())
        assertEquals("root lock", rootLock.readText())
        assertEquals("nested lock", nestedLock.readText())
        assertEquals("real asset", target.resolve(hiddenAsset.relativeTo(project)).readText())
        assertEquals("real directory", target.resolve(directoryAsset.relativeTo(project)).readText())
    }

    @Test
    fun rejectsProjectOutsideBoundary() {
        val storage = temp.newFolder("storage").canonicalFile
        val projects = storage.resolve("LuaJ/Projects").apply { mkdirs() }
        val selected = projects.resolve("demo").apply { mkdir() }
        val sibling = storage.resolve("LuaJ/ProjectsOther/demo").apply { mkdirs() }
        assertEquals(selected, resolveSelectedProject(selected, storage))
        assertThrows(IOException::class.java) { resolveSelectedProject(projects, storage) }
        assertThrows(IOException::class.java) { resolveSelectedProject(sibling, storage) }
    }

    @Test
    fun rejectsUnsupportedAbiInPreparedAssetsBeforeDecode() {
        val project = temp.newFolder("frozen")
        val source = "while true do try break finally local done = true end end\n"
        val script = project.resolve("main.lua").apply { writeText(source) }
        project.resolve("init.lua").writeText("package_name = 'com.example.app'\nhook = make_hook(function() $source end)\n")
        val compiled = File(temp.root, "compiled")
        for (output in listOf(null, compiled)) {
            val prepared = FrozenProject(project, keepIcon = true, compiledLua = output)
            val initError = assertThrows(IOException::class.java) { prepared.prepareInitConfig("Demo", 0) }
            assertTrue(initError.message.orEmpty().contains("init.lua: break or continue"))
            assertFalse(compiled.resolve("init.lua").exists())
            prepared.prepareInitConfig("Demo", 1)
            val error = assertThrows(IOException::class.java) { prepared.prepareLua(0) {} }
            assertTrue(error.message.orEmpty().contains("main.lua: break or continue"))
            assertTrue(error.message.orEmpty().contains("try-loop transfer ABI 1"))
            assertFalse(compiled.resolve("main.lua").exists())
            prepared.prepareLua(1) {}
        }
        assertEquals(source, script.readText())
        assertEquals(0x1b, compiled.resolve("main.lua").inputStream().use { it.read() })
    }

    @Test
    fun checksExistingLuacForAbiAndPreservesItInBothModes() {
        val project = temp.newFolder("frozen")
        val nested = project.resolve("nested").apply { mkdir() }
        val script = nested.resolve("module.LUAC").apply {
            writeText("while true do try continue finally local done = true end end")
            CompileUtil.dump(this, baseTryLoopTransferAbi = 1)
        }
        val expected = script.readBytes()
        val compiled = File(temp.root, "compiled")
        for (output in listOf(null, compiled)) {
            val prepared = FrozenProject(project, keepIcon = true, compiledLua = output)
            val incompatible = assertThrows(IOException::class.java) { prepared.prepareLua(0) {} }
            assertTrue(incompatible.message.orEmpty().contains("nested/module.LUAC: break or continue"))
            prepared.prepareLua(1) {}
            val assets = temp.newFolder()
            prepared.copyAssets(assets) {}
            assertArrayEquals(expected, assets.resolve("nested/module.LUAC").readBytes())
            assertFalse(compiled.resolve("nested/module.LUAC").exists())
        }
    }

    @Test
    fun detectsSplitRequirementsInFrozenManifest() {
        val manifest = AndroidManifestBlock().apply { setPackageName("com.example.base") }
        val application = manifest.getOrCreateApplicationElement()
        val root = checkNotNull(manifest.documentElement)
        val compiled = temp.newFile("AndroidManifest.xml")
        val apk = temp.newFile("base.apk")
        fun frozenRequiresSplits(): Boolean {
            manifest.refreshFull()
            manifest.writeBytes(compiled)
            ZipOutputStream(apk.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(compiled.name))
                compiled.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            return manifestRequiresSplits(readBuildManifest(apk))
        }

        val flag = root.getOrCreateAndroidAttribute("isSplitRequired", AndroidManifest.ID_isSplitRequired)
        flag.setValueAsBoolean(false)
        assertFalse(frozenRequiresSplits())
        flag.setValueAsBoolean(true)
        assertTrue(frozenRequiresSplits())
        flag.setValueAsBoolean(false)
        val appFlag = application.getOrCreateAndroidAttribute("isSplitRequired", AndroidManifest.ID_isSplitRequired)
        appFlag.setValueAsBoolean(true)
        assertTrue(frozenRequiresSplits())
        appFlag.setValueAsBoolean(false)
        root.newElement("uses-split").getOrCreateAndroidAttribute("name", AndroidManifest.ID_name).setValueAsString("feature")
        assertTrue(frozenRequiresSplits())
    }
}
