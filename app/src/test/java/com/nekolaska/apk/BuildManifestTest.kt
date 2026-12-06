package com.nekolaska.apk

import com.nekolaska.data.BuildOptions
import com.nekolaska.data.ProjectInitValues
import com.reandroid.apk.AndroidFrameworks
import com.reandroid.apk.xmlencoder.XMLEncodeSource
import com.reandroid.app.AndroidManifest
import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.arsc.value.ValueType
import com.reandroid.xml.source.XMLFileParserSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BuildManifestTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun rejectsADecodedManifestFromADifferentBaseBeforeEditing() {
        val file = manifestFile("""<manifest package="org.example.other"><application /></manifest>""")
        val original = file.readText()
        val error = assertThrows(IOException::class.java) {
            patchBuildManifest(file, preflight()) { _, _ -> error("Resources must not be edited") }
        }
        assertTrue(error.message.orEmpty().contains("Decoded manifest package differs"))
        assertEquals(original, file.readText())
    }

    @Test
    fun removesOnlyTheSelectedSelfClosingServiceAndKeepsOriginalComponentNames() {
        val file = manifestFile(
            """
            <manifest xmlns:a="$ANDROID" xmlns:extra="urn:extra" package="com.androlua">
                <instrumentation a:name="Runner" a:targetPackage="com.androlua" />
                <application a:name=".LuaApplication" a:backupAgent="Backup" a:zygotePreloadName=".Preload"
                    a:label="@com.androlua:string/title" a:icon="@com.androlua:drawable/icon"
                    a:roundIcon="@*com.androlua:mipmap/round">
                    <service a:name="com.androlua.LuaService" />
                    <service a:name="com.nekolaska.ai.AgentKeepAliveService" />
                    <service a:name=".LuaSandboxService" />
                    <service a:name="com.androlua.LuaNotificationListenerService">
                        <intent-filter><action a:name="com.androlua.Notification" /></intent-filter>
                    </service>
                    <service a:name="com.androlua.LuaServiceExtra" />
                    <extra:service a:name="com.androlua.LuaService" />
                    <activity a:name="Main" a:parentActivityName=".Parent" a:label="@string/screen_title" />
                    <activity-alias a:name=".Alias" a:targetActivity="Main" />
                    <processes><process a:name=".WorkerApp" a:process=":worker" /></processes>
                    <meta-data a:name="com.androlua.keep.this" a:value="com.androlua.value" />
                </application>
            </manifest>
            """
        )
        val expected = patchBuildManifest(file, preflight()) { icon, roundIcon ->
            assertEquals(
                listOf("@com.androlua:drawable/icon", "@*com.androlua:mipmap/round"),
                listOf(icon, roundIcon)
            )
        }
        val root = readBuildXml(file).documentElement
        val app = root.descendants("application").single()
        val services = listOf(
            "com.nekolaska.ai.AgentKeepAliveService", "com.androlua.LuaSandboxService",
            "com.androlua.LuaNotificationListenerService", "com.androlua.LuaServiceExtra"
        )
        assertEquals(services, app.descendants("service").map { it.android("name") })
        assertEquals(services.toSet(), expected.services)
        assertEquals("com.androlua.LuaService", app.descendants("extra:service").single().android("name"))
        assertEquals("com.androlua.Notification", app.descendants("action").single().android("name"))
        assertEquals("com.androlua.LuaApplication", app.android("name"))
        assertEquals("com.androlua.Backup", app.android("backupAgent"))
        assertEquals("com.androlua.Preload", app.android("zygotePreloadName"))
        assertEquals("Demo & Friends", app.android("label"))
        assertEquals("@drawable/icon", app.android("icon"))
        assertEquals("@mipmap/round", app.android("roundIcon"))
        val activity = app.descendants("activity").single()
        val alias = app.descendants("activity-alias").single()
        assertEquals("com.androlua.Main", activity.android("name"))
        assertEquals("com.androlua.Parent", activity.android("parentActivityName"))
        assertEquals("@string/screen_title", activity.android("label"))
        assertEquals("com.androlua.Alias", alias.android("name"))
        assertEquals("com.androlua.Main", alias.android("targetActivity"))
        val process = app.descendants("process").single()
        assertEquals("com.androlua.WorkerApp", process.android("name"))
        assertEquals(":worker", process.android("process"))
        assertEquals("com.androlua.keep.this", app.descendants("meta-data").single().android("name"))
        val instrumentation = root.descendants("instrumentation").single()
        assertEquals("com.androlua.Runner", instrumentation.android("name"))
        assertEquals("com.androlua", instrumentation.android("targetPackage"))
    }

    @Test
    fun replacesPlatformRequestsAndRemapsOnlyProviderAndOwnedPermissionFields() {
        val file = manifestFile(
            """
            <manifest xmlns:a="$ANDROID" package="com.androlua" a:versionCodeMajor="7">
                <permission-group a:name="com.androlua.permission.GROUP" />
                <permission a:name="com.androlua.permission.READ" a:permissionGroup="com.androlua.permission.GROUP"
                    a:protectionLevel="signature" />
                <uses-permission
                    a:maxSdkVersion="30"
                    a:name="android.permission.ACCESS_NETWORK_STATE" />
                <uses-permission-sdk-23 a:name="android.permission.CAMERA" />
                <uses-permission-sdk-m a:name="android.permission.INTERNET" />
                <uses-permission-sdk-23 a:name="com.androlua.permission.READ" a:maxSdkVersion="30" />
                <uses-permission a:name="com.androlua.external.PERMISSION" />
                <uses-permission a:name="com.vendor.permission.CUSTOM" />
                <queries><provider a:authorities="com.androlua.fileprovider;startup.com.androlua" /></queries>
                <application a:debuggable="true" a:permission="com.androlua.permission.READ"
                    a:icon="@android:drawable/ic_dialog_alert" a:roundIcon="@com.androlua.other:mipmap/round">
                    <provider a:name=".FileProvider" a:readPermission="com.androlua.permission.READ"
                        a:authorities="com.androlua.fileprovider; com.androlua;;startup.com.androlua; startup.com.androlua.androidx ;com.androluaother;startup.com.androluaother;org.vendor.com.androlua;org.vendor.startup.com.androlua;">
                        <path-permission a:path="/secret" a:writePermission="com.androlua.permission.READ" />
                    </provider>
                    <activity a:name=".Main" a:label="Screen title" />
                </application>
            </manifest>
            """
        )
        val requested = listOf(
            "INTERNET", "android.permission.INTERNET", "com.vendor.permission.CUSTOM",
            "org.example.project.permission.READ", "org.example.permission.EXTRA", "org.example.permission.EXTRA"
        )
        patchBuildManifest(file, preflight(permissions = requested)) { _, _ -> }
        val root = readBuildXml(file).documentElement
        assertEquals("org.example.project", root.getAttribute("package"))
        assertEquals("42", root.android("versionCode"))
        assertEquals("2026-release", root.android("versionName"))
        assertFalse(root.hasAttributeNS(ANDROID, "versionCodeMajor"))
        val sdk = root.descendants("uses-sdk").single()
        assertEquals("21", sdk.android("minSdkVersion"))
        assertEquals("34", sdk.android("targetSdkVersion"))
        val app = root.descendants("application").single()
        assertEquals("false", app.android("debuggable"))
        assertEquals("Demo & Friends", app.android("label"))
        assertEquals("@android:drawable/ic_dialog_alert", app.android("icon"))
        assertEquals("@com.androlua.other:mipmap/round", app.android("roundIcon"))
        assertEquals("Screen title", app.descendants("activity").single().android("label"))

        val permission = root.descendants("permission").single()
        val ownedPermission = "org.example.project.permission.READ"
        assertEquals(ownedPermission, permission.android("name"))
        assertEquals("signature", permission.android("protectionLevel"))
        val group = root.descendants("permission-group").single().android("name")
        assertEquals("org.example.project.permission.GROUP", group)
        assertEquals(group, permission.android("permissionGroup"))
        assertEquals(
            listOf(
                "android.permission.INTERNET", "com.androlua.external.PERMISSION",
                "com.vendor.permission.CUSTOM", "org.example.permission.EXTRA"
            ).sorted(),
            root.descendants("uses-permission").map { it.android("name") }.sorted()
        )
        assertTrue(root.descendants("uses-permission-sdk-m").isEmpty())
        val sdkPermission = root.descendants("uses-permission-sdk-23").single()
        assertEquals(ownedPermission, sdkPermission.android("name"))
        assertEquals("30", sdkPermission.android("maxSdkVersion"))
        assertEquals(ownedPermission, app.android("permission"))
        val provider = app.descendants("provider").single()
        assertEquals(ownedPermission, provider.android("readPermission"))
        assertEquals(ownedPermission, provider.descendants("path-permission").single().android("writePermission"))
        assertEquals(
            "org.example.project.fileprovider; org.example.project;;startup.org.example.project; " +
                "startup.org.example.project.androidx ;com.androluaother;startup.com.androluaother;" +
                "org.vendor.com.androlua;org.vendor.startup.com.androlua;",
            provider.android("authorities")
        )
        val query = root.descendants("queries").single().descendants("provider").single()
        assertEquals("com.androlua.fileprovider;startup.com.androlua", query.android("authorities"))
    }

    @Test
    fun relabelsLauncherActivityAndAliasWithoutChangingSharedScreenLabels() {
        val file = manifestFile(
            """
            <manifest xmlns:a="$ANDROID" package="com.androlua">
                <application a:label="@*com.androlua:string/screen_title">
                    <activity a:name=".Main" a:label="@com.androlua:string/screen_title">
                        <intent-filter><action a:name="android.intent.action.MAIN" /></intent-filter>
                        <intent-filter>
                            <action a:name="android.intent.action.VIEW" />
                            <category a:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                    <activity a:name=".Welcome" a:label="OpenLuaX+">
                        <intent-filter>
                            <action a:name="android.intent.action.MAIN" />
                            <category a:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                    <activity a:name=".Inherited">
                        <intent-filter>
                            <action a:name="android.intent.action.MAIN" />
                            <category a:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                    <activity-alias a:name=".Tv" a:targetActivity=".Main" a:label="@string/screen_title">
                        <intent-filter>
                            <action a:name="android.intent.action.MAIN" />
                            <category a:name="android.intent.category.LEANBACK_LAUNCHER" />
                        </intent-filter>
                    </activity-alias>
                    <service a:name=".Worker" a:label="OpenLuaX+" />
                </application>
            </manifest>
            """
        )
        val appName = "@Demo & Friends"
        val expected = patchBuildManifest(file, preflight(appName = appName)) { _, _ -> }
        val app = readBuildXml(file).documentElement.descendants("application").single()
        val activities = app.descendants("activity").associateBy { it.android("name") }
        assertEquals("\\$appName", app.android("label"))
        assertEquals(app.android("label"), activities.getValue("com.androlua.Welcome").android("label"))
        assertEquals(app.android("label"), app.descendants("activity-alias").single().android("label"))
        assertEquals("@string/screen_title", activities.getValue("com.androlua.Main").android("label"))
        assertFalse(activities.getValue("com.androlua.Inherited").hasAttributeNS(ANDROID, "label"))
        assertEquals("OpenLuaX+", app.descendants("service").single().android("label"))
        verifyBuiltManifest(encodeManifest(file, mapOf("screen_title" to "Settings")), expected)
    }

    @Test
    fun usesLiteralLabelsWithoutChangingAStringSharedByLayouts() {
        val file = manifestFile(
            """
            <manifest xmlns:a="$ANDROID" package="com.androlua">
                <application a:label="@com.androlua:string/app_title">
                    <activity a:name=".Welcome" a:label="@string/welcome_title">
                        <intent-filter>
                            <action a:name="android.intent.action.MAIN" />
                            <category a:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                    <activity a:name=".Settings" a:label="Settings screen" />
                    <activity-alias a:name=".Home" a:targetActivity=".Settings">
                        <intent-filter>
                            <action a:name="android.intent.action.MAIN" />
                            <category a:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity-alias>
                    <activity-alias a:name=".Tv" a:targetActivity=".Settings" a:label="@string/welcome_title">
                        <intent-filter>
                            <action a:name="android.intent.action.MAIN" />
                            <category a:name="android.intent.category.LEANBACK_LAUNCHER" />
                        </intent-filter>
                    </activity-alias>
                </application>
            </manifest>
            """
        )
        val packageDir = temp.newFolder("resources", "package_1")
        packageDir.resolve("package.json").writeText("""{"package_name":"com.androlua"}""")
        val resourceFiles = mapOf(
            "res/layout/main.xml" to """<TextView xmlns:android="$ANDROID" android:text="@string/app_title"/>""",
            "res/values/strings.xml" to """<resources><string name="app_title">Base application</string></resources>""",
            "res/values-zh/strings.xml" to """<resources><string name="app_title">底包应用</string></resources>"""
        )
        for ((path, text) in resourceFiles) {
            val resourceFile = packageDir.resolve(path)
            checkNotNull(resourceFile.parentFile).mkdirs()
            resourceFile.writeText(text)
        }
        val resources = DecodedApkResources.open(checkNotNull(file.parentFile), "com.androlua")
        val appName = "Demo & Friends"
        val expected = patchBuildManifest(file, preflight(appName = appName), resources) { _, _ -> }
        for ((path, text) in resourceFiles) assertEquals(text, packageDir.resolve(path).readText())
        val document = readBuildXml(file)
        val app = document.documentElement.descendants("application").single()
        val activities = app.descendants("activity").associateBy { it.android("name") }
        val activity = activities.getValue("com.androlua.Welcome")
        assertEquals(appName, app.android("label"))
        assertEquals(appName, activity.android("label"))
        assertEquals("Settings screen", activities.getValue("com.androlua.Settings").android("label"))
        val aliases = app.descendants("activity-alias").associateBy { it.android("name") }
        assertEquals(listOf(appName, appName), aliases.values.map { it.android("label") })
        val strings = mapOf("app_title" to "Base application", "welcome_title" to "Base welcome", "project_title" to appName)
        val apk = encodeManifest(file, strings)
        verifyBuiltManifest(apk, expected)
        val binaryAliases = readBuildManifest(apk).applicationElement.elements.asSequence()
            .filter { it.name == "activity-alias" }.toList()
        assertEquals(2, binaryAliases.size)
        for (alias in binaryAliases) {
            val label = checkNotNull(alias.searchAttributeByResourceId(AndroidManifest.ID_label))
            assertEquals(ValueType.STRING, label.valueType)
            assertEquals(appName, label.valueAsString)
        }

        val explicitAlias = aliases.getValue("com.androlua.Tv")
        explicitAlias.setAttributeNS(ANDROID, "android:label", "@string/project_title")
        writeBuildXml(document, file)
        val aliasError = assertThrows(IOException::class.java) { verifyBuiltManifest(encodeManifest(file, strings), expected) }
        assertTrue(aliasError.message.orEmpty().contains("launcher com.androlua.Tv label differs"))
        explicitAlias.setAttributeNS(ANDROID, "android:label", appName)

        activity.setAttributeNS(ANDROID, "android:label", "@string/project_title")
        writeBuildXml(document, file)
        val error = assertThrows(IOException::class.java) { verifyBuiltManifest(encodeManifest(file, strings), expected) }
        assertTrue(error.message.orEmpty().contains("launcher com.androlua.Welcome label differs"))
    }

    @Test
    fun resolvesFixedAuthorityReferencesWithoutChangingTheirSharedStrings() {
        val file = manifestFile(
            """
            <manifest xmlns:a="$ANDROID" package="com.androlua">
                <application>
                    <provider a:name=".Startup" a:authorities="@*com.androlua:string/startup_authority" />
                    <provider a:name=".Vendor" a:authorities="@com.androlua:string/vendor_authority" />
                </application>
            </manifest>
            """
        )
        val strings = mapOf(
            "startup_authority" to "startup.com.androlua.androidx; org.vendor.com.androlua;",
            "vendor_authority" to "org.vendor.com.androlua"
        )
        val packageDir = temp.newFolder("resources", "package_1")
        packageDir.resolve("package.json").writeText("""{"package_name":"com.androlua"}""")
        val values = packageDir.resolve("res/values/authorities.xml")
        checkNotNull(values.parentFile).mkdirs()
        val valuesXml = strings.entries.joinToString("", "<resources>", "</resources>") { (key, value) ->
            """<item type="string" name="$key">$value</item>"""
        }
        values.writeText(valuesXml)
        val resources = DecodedApkResources.open(checkNotNull(file.parentFile), "com.androlua")
        val expected = patchBuildManifest(file, preflight(), resources) { _, _ -> }
        val providers = readBuildXml(file).documentElement.descendants("provider").associateBy { it.android("name") }
        assertEquals(
            "startup.org.example.project.androidx; org.vendor.com.androlua;",
            providers.getValue("com.androlua.Startup").android("authorities")
        )
        assertEquals("@string/vendor_authority", providers.getValue("com.androlua.Vendor").android("authorities"))
        assertEquals(valuesXml, values.readText())
        verifyBuiltManifest(encodeManifest(file, strings), expected)

        val wrongStrings = strings + ("vendor_authority" to "com.androlua.collides")
        val error = assertThrows(IOException::class.java) { verifyBuiltManifest(encodeManifest(file, wrongStrings), expected) }
        assertTrue(error.message.orEmpty().contains("com.androlua.Vendor"))
    }

    @Test
    fun rejectsUnresolvedAuthorityReferencesBeforeApplyingResources() {
        val file = manifestFile(
            """
            <manifest xmlns:a="$ANDROID" package="com.androlua">
                <application><provider a:name=".Provider" a:authorities="@string/unknown" /></application>
            </manifest>
            """
        )
        val original = file.readText()
        val error = assertThrows(IOException::class.java) {
            patchBuildManifest(file, preflight()) { _, _ -> error("Resources must not be edited") }
        }
        assertTrue(error.message.orEmpty().contains("com.androlua.Provider authorities @string/unknown"))
        assertEquals(original, file.readText())
    }

    @Test
    fun verifiesTheRebuiltBinaryManifestAndRejectsLostServicesAndInheritedPermissions() {
        val file = manifestFile(
            """
            <manifest xmlns:a="$ANDROID" package="com.androlua"
                a:versionCode="10" a:versionName="base" a:versionCodeMajor="5">
                <uses-sdk a:minSdkVersion="23" a:targetSdkVersion="28" />
                <uses-permission-sdk-23 a:name="com.vendor.permission.RETAIN" />
                <application a:debuggable="true">
                    <service a:name=".LuaService" />
                    <service a:name="com.nekolaska.ai.AgentKeepAliveService" />
                    <service a:name="com.androlua.LuaNotificationListenerService" />
                    <provider a:name=".Provider" a:authorities="com.androlua.files;org.other.files" />
                    <provider a:name=".StartupProvider" a:authorities="startup.com.androlua.androidx;org.vendor.startup.com.androlua" />
                </application>
            </manifest>
            """
        )
        val custom = "org.example.permission.EXTRA"
        val prepared = preflight(versionName = "2.0", appName = "@Demo", permissions = listOf("android.permission.INTERNET", custom))
        val expected = patchBuildManifest(file, prepared) { _, _ -> }
        val document = readBuildXml(file)
        val root = document.documentElement
        val app = root.descendants("application").single()
        // Authority order and explicit false are semantically irrelevant in binary verification.
        val providers = app.descendants("provider").associateBy { it.android("name") }
        providers.getValue("com.androlua.Provider")
            .setAttributeNS(ANDROID, "android:authorities", "org.other.files;org.example.project.files")
        val startup = providers.getValue("com.androlua.StartupProvider")
        val startupAuthorities = "startup.org.example.project.androidx;org.vendor.startup.com.androlua"
        assertEquals(startupAuthorities, startup.android("authorities"))
        app.removeAttributeNS(ANDROID, "debuggable")
        writeBuildXml(document, file)
        val apk = encodeManifest(file)
        verifyBuiltManifest(apk, expected)
        assertEquals("@Demo", readBuildManifest(apk).applicationLabelString)

        startup.setAttributeNS(ANDROID, "android:authorities", "startup.com.androlua.androidx;org.vendor.startup.com.androlua")
        writeBuildXml(document, file)
        val authorityError = assertThrows(IOException::class.java) { verifyBuiltManifest(encodeManifest(file), expected) }
        assertTrue(authorityError.message.orEmpty().contains("startup.org.example.project.androidx"))
        startup.setAttributeNS(ANDROID, "android:authorities", startupAuthorities)

        val survivor = app.descendants("service").first()
        app.removeChild(survivor)
        writeBuildXml(document, file)
        val serviceError = assertThrows(IOException::class.java) { verifyBuiltManifest(encodeManifest(file), expected) }
        assertTrue(serviceError.message.orEmpty().contains("com.nekolaska.ai.AgentKeepAliveService"))

        app.appendChild(survivor)
        val inherited = document.createElement("uses-permission-sdk-m")
        inherited.setAttributeNS(ANDROID, "android:name", "android.permission.ACCESS_NETWORK_STATE")
        root.insertBefore(inherited, app)
        writeBuildXml(document, file)
        val permissionError = assertThrows(IOException::class.java) { verifyBuiltManifest(encodeManifest(file), expected) }
        assertTrue(permissionError.message.orEmpty().contains("android.permission.ACCESS_NETWORK_STATE"))

        root.removeChild(inherited)
        val selected = root.descendants("uses-permission").single { it.android("name") == "android.permission.INTERNET" }
        root.removeChild(selected)
        writeBuildXml(document, file)
        val missingError = assertThrows(IOException::class.java) { verifyBuiltManifest(encodeManifest(file), expected) }
        assertTrue(missingError.message.orEmpty().contains("Missing: [android.permission.INTERNET]"))

        root.insertBefore(selected, app)
        root.removeChild(root.descendants("uses-permission").single { it.android("name") == custom })
        writeBuildXml(document, file)
        val missingCustomError = assertThrows(IOException::class.java) { verifyBuiltManifest(encodeManifest(file), expected) }
        assertTrue(missingCustomError.message.orEmpty().contains(custom))

        val customInherited = root.descendants("uses-permission-sdk-23").single()
        customInherited.setAttributeNS(ANDROID, "android:name", "com.vendor.permission.UNRELATED")
        writeBuildXml(document, file)
        val inheritedError = assertThrows(IOException::class.java) { verifyBuiltManifest(encodeManifest(file), expected) }
        assertTrue(inheritedError.message.orEmpty().contains("com.vendor.permission.RETAIN"))
        assertTrue(inheritedError.message.orEmpty().contains("com.vendor.permission.UNRELATED"))
    }

    private fun manifestFile(xml: String) = temp.newFile("AndroidManifest.xml").apply { writeText(xml.trimIndent()) }

    private fun preflight(
        versionName: String = "2026-release",
        appName: String = "Demo & Friends",
        permissions: List<String> = listOf("INTERNET", "INTERNET")
    ): BuildPreflight {
        val base = temp.newFile("base.apk")
        return BuildPreflight(
            FrozenBaseApk(base, ApkIdentity("com.androlua", "base", 10), base.path, 0, "", 0),
            FrozenProject(temp.newFolder("project"), keepIcon = true, compiledLua = null),
            ProjectInitValues(appName, "org.example.project", versionName, 42, false, 34, 21, "", permissions),
            BuildOptions(
                compileLua = false, deDex = false, skipSmaliComment = false, skipDexDebug = false,
                keepIcon = true, keepOpt = true, keepAService = false, keepWService = true,
                keepLuaService = false, keepNotificationService = true, v1 = true, v2 = true, v3 = true, v4 = false
            ),
            certificateSha256 = "",
            apkName = "project.apk"
        )
    }

    private fun encodeManifest(file: File, strings: Map<String, String> = emptyMap()): File {
        val table = TableBlock().apply { addFramework(AndroidFrameworks.getLatest().tableBlock) }
        val pkg = table.newPackage(0x7f, "org.example.project")
        for ((name, value) in strings) pkg.getOrCreate("", "string", name).setValueAsString(value)
        if (strings.isNotEmpty()) table.refreshFull()
        val encoded = XMLEncodeSource(pkg, XMLFileParserSource(file.name, file)).bytes
        return temp.newFile().apply {
            ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(file.name))
                zip.write(encoded)
                zip.closeEntry()
                if (strings.isNotEmpty()) {
                    zip.putNextEntry(ZipEntry(TableBlock.FILE_NAME))
                    zip.write(table.bytes)
                    zip.closeEntry()
                }
            }
        }
    }

    private fun Element.android(name: String) = getAttributeNS(ANDROID, name)

    private fun Element.descendants(tag: String): List<Element> {
        val elements = getElementsByTagName(tag)
        return List(elements.length) { elements.item(it) as Element }
    }

    private companion object {
        const val ANDROID = "http://schemas.android.com/apk/res/android"
    }
}
