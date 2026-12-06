package com.nekolaska.apk

import com.nekolaska.data.BuildOptions
import com.nekolaska.data.InitConfigContract
import com.nekolaska.data.ProjectInitValues
import com.reandroid.app.AndroidManifest
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import com.reandroid.arsc.chunk.xml.ResXmlElement
import com.reandroid.arsc.value.ValueType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

class BuildPipelineTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun rebuildsRealBaseWithOnlyLuaServiceRemoved() {
        val path = setting(BASE_APK_SETTING)
        assumeTrue("Set $BASE_APK_SETTING to run the real NeLuaJ+ base APK regression", path != null)
        val source = File(checkNotNull(path)).canonicalFile
        assertTrue("Base APK is missing: $source", source.isFile)

        val workspace = temp.newFolder("workspace")
        val frozenBase = source.copyTo(workspace.resolve("base.apk"))
        val baseManifest = readBuildManifest(frozenBase)
        val basePackage = checkNotNull(baseManifest.packageName)
        val baseServices = baseManifest.componentValues("service", AndroidManifest.ID_name)
        val luaService = "com.androlua.LuaService"
        val requiredBaseServices = listOf(
            luaService,
            "com.androlua.LuaNotificationListenerService",
            "com.androlua.LuaSandboxService",
            "com.nekolaska.ai.AgentKeepAliveService"
        )
        assertTrue(
            "Fixture is missing services: ${requiredBaseServices - baseServices.toSet()}",
            baseServices.containsAll(requiredBaseServices)
        )
        val baseAuthorities = baseManifest.providerAuthorities()
        assertTrue("Fixture is missing the base file provider authority", "$basePackage.fileprovider" in baseAuthorities)

        val defaultConfig = ProjectInitValues(
            appName = "@Assembly & fixture",
            packageName = "com.example.assemblyfixture",
            versionName = "2.5-fixture",
            versionCode = 205,
            debuggable = false,
            targetSDK = 34,
            minSDK = 28,
            theme = "Theme_NeLuaJ_Compat",
            userPermission = listOf("INTERNET", "com.example.permission.CUSTOM")
        )
        val sourceProject = temp.newFolder("Assembly fixture project").canonicalFile
        val initLua = sourceProject.resolve("init.lua")
        val appEdited = setting(INIT_LUA_SETTING)?.let(::File)
        val expectedConfig = if (appEdited == null) {
            initLua.writeText(InitConfigContract.read("", sourceProject.name).edit(defaultConfig).source)
            defaultConfig
        } else {
            assertTrue("App-edited init.lua is missing: $appEdited", appEdited.isFile)
            appEdited.copyTo(initLua)
            ProjectInitValues(
                appName = "Config Round Trip",
                packageName = "dev.neluaj.config",
                versionName = "2.0-beta",
                versionCode = 7,
                debuggable = false,
                targetSDK = 29,
                minSDK = 21,
                theme = "Theme_NeLuaJ_Material3",
                userPermission = listOf("INTERNET", "CAMERA")
            )
        }
        val script = "return 'real-base assembly fixture'\n"
        sourceProject.resolve("main.lua").writeText(script)

        val options = BuildOptions(
            compileLua = false, deDex = false, skipSmaliComment = false, skipDexDebug = false,
            keepIcon = true, keepOpt = true, keepAService = true, keepWService = true,
            keepLuaService = false, keepNotificationService = true, v1 = true, v2 = true, v3 = false, v4 = false
        )
        val baseIdentity = ApkIdentity(basePackage, baseManifest.versionName, checkNotNull(baseManifest.versionCode).toLong())
        val projectRoot = workspace.resolve("project")
        snapshotProject(sourceProject, projectRoot)
        val project = FrozenProject(projectRoot, keepIcon = options.keepIcon, compiledLua = null)
        val luaAbi = baseManifest.intMetadata("com.nekolaska.luajpp.try_loop_transfer")
        val supportsInitTable = baseManifest.intMetadata("com.nekolaska.luajpp.init_return_table") == 1
        if (appEdited != null) assertTrue("The paired base must support the returned init.lua table", supportsInitTable)
        assertTrue(project.hasLaunchScript)
        val config = project.prepareInitConfig(sourceProject.name, luaAbi, requireInitAssignments = !supportsInitTable)
        assertEquals(expectedConfig, config)
        project.prepareLua(luaAbi) {}
        val preflight = BuildPreflight(
            base = FrozenBaseApk(
                frozenBase, baseIdentity, source.path, source.lastModified(), sha256(frozenBase) {}, luaAbi, supportsInitTable
            ),
            project = project,
            config = config,
            options = options,
            certificateSha256 = "",
            apkName = createApkName(config.appName, config.versionName, config.packageName, config.versionCode)
        )
        val cacheRoot = temp.newFolder("cache")
        val logs = mutableListOf<String>()
        fun rebuild(inWorkspace: File): File {
            logs.clear()
            return runBlocking {
                assembleUnsignedApk(
                    cacheRoot = cacheRoot, workspace = inWorkspace, preflight = preflight,
                    log = { logs.add(it) }, selectSmali = { error("Smali selection was requested with deDex disabled") }
                )
            }
        }

        val baseDex = dexEntries(frozenBase)
        assertTrue("Fixture must contain classes2.dex", baseDex.any { it.name == "classes2.dex" })
        assertEquals(baseDex, dexEntries(rebuild(workspace)))
        assertEquals(baseDex, dexEntries(rebuild(temp.newFolder("warm-workspace"))))
        assertTrue("Complete cache was not restored", "Restored from decompile cache." in logs)

        // Simulate Android evicting one cache file while leaving the marker and manifest in place.
        val decodedCache = BuildWorkspace.decompileCache(cacheRoot)
        val cachedDex = decodedCache.resolve("dex/classes2.dex")
        val removedDex = Files.move(cachedDex.toPath(), temp.root.resolve("evicted-classes2.dex").toPath()).toFile()
        assertTrue(BuildWorkspace.decompileCacheMarker(cacheRoot).isFile)
        assertTrue(decodedCache.resolve("AndroidManifest.xml").isFile)

        val apk = rebuild(temp.newFolder("recovery-workspace"))
        assertEquals("Incomplete cache must trigger one cold decode", 1, logs.count { it == "Decompiling base APK..." })
        assertTrue("Cold decode did not replenish $cachedDex", cachedDex.isFile)
        assertEquals(removedDex.length(), cachedDex.length())
        assertEquals(baseDex, dexEntries(apk))

        val actual = readBuildManifest(apk)
        assertEquals(config.packageName, actual.packageName)
        assertEquals(config.versionName, actual.versionName)
        assertEquals(config.versionCode, actual.versionCode)
        assertEquals(config.minSDK, actual.minSdkVersion)
        assertEquals(config.targetSDK, actual.targetSdkVersion)
        val actualPermissions = actual.permissionNames()
        val expectedPermissions = expectedConfig.userPermission.map { name ->
            if ('.' in name) name else "android.permission.$name"
        }
        assertEquals(
            expectedPermissions.filter { it.startsWith("android.permission.") }.sorted(),
            actualPermissions.filter { it.startsWith("android.permission.") }.sorted()
        )
        assertTrue(actualPermissions.containsAll(expectedPermissions))
        val actualServices = actual.componentValues("service", AndroidManifest.ID_name)
        assertEquals((baseServices - luaService).sorted(), actualServices.sorted())
        assertEquals(
            baseAuthorities.map { it.replace("$basePackage.", "${config.packageName}.") }.sorted(),
            actual.providerAuthorities().sorted()
        )
        val application = checkNotNull(actual.applicationElement)
        val label = checkNotNull(application.searchAttributeByResourceId(AndroidManifest.ID_label))
        assertEquals(ValueType.STRING, label.valueType)
        assertEquals(expectedConfig.appName, label.valueAsString)

        ZipFile(apk).use { builtZip ->
            val main = checkNotNull(builtZip.getEntry("assets/main.lua"))
            assertEquals(script, builtZip.getInputStream(main).bufferedReader().use { it.readText() })
            val init = checkNotNull(builtZip.getEntry("assets/init.lua"))
            val fixture = appEdited ?: initLua
            assertArrayEquals(fixture.readBytes(), builtZip.getInputStream(init).use { it.readBytes() })
        }
    }

    private data class DexEntry(val name: String, val crc: Long, val size: Long)

    private fun dexEntries(apk: File): List<DexEntry> = ZipFile(apk).use { zip ->
        zip.entries().asSequence()
            .filter { it.name.startsWith("classes") && it.name.endsWith(".dex") && '/' !in it.name }
            .map { DexEntry(it.name, it.crc, it.size) }
            .sortedBy { it.name }
            .toList()
    }

    private fun AndroidManifestBlock.componentValues(tag: String, attributeId: Int): List<String> =
        checkNotNull(applicationElement).getElements(tag).asSequence()
            .filterIsInstance<ResXmlElement>()
            .map { checkNotNull(it.searchAttributeByResourceId(attributeId)?.valueAsString) }
            .toList()

    private fun AndroidManifestBlock.providerAuthorities(): List<String> =
        componentValues("provider", AndroidManifest.ID_authorities).flatMap { it.split(';') }

    private fun AndroidManifestBlock.intMetadata(name: String): Int =
        checkNotNull(applicationElement).getElements("meta-data").asSequence()
            .filterIsInstance<ResXmlElement>()
            .firstOrNull { it.searchAttributeByResourceId(AndroidManifest.ID_name)?.valueAsString == name }
            ?.searchAttributeByResourceId(AndroidManifest.ID_value)?.data ?: 0

    private fun AndroidManifestBlock.permissionNames(): List<String> =
        checkNotNull(documentElement).elements.asSequence()
            .filter { it.uri.isNullOrEmpty() && it.name in PERMISSION_TAGS }
            .mapNotNull { it.searchAttributeByResourceId(AndroidManifest.ID_name)?.valueAsString }
            .toList()

    private fun setting(name: String): String? = System.getProperty(name)?.takeIf(String::isNotBlank)
        ?: System.getenv(name)?.takeIf(String::isNotBlank)

    private companion object {
        const val BASE_APK_SETTING = "NELUAJ_BUILDER_TEST_BASE_APK"
        const val INIT_LUA_SETTING = "NELUAJ_BUILDER_TEST_INIT_LUA"
        val PERMISSION_TAGS = setOf("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m")
    }
}
