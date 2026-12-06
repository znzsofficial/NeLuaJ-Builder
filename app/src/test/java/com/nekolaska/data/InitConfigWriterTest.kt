package com.nekolaska.data

import com.nekolaska.ktx.io.InitConfigBusyException
import com.nekolaska.ktx.io.InitConfigLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InitConfigWriterTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun updatesManagedFieldsAndPreservesProjectCode() {
        val original = """
            -- project metadata
            app_name = "Old" -- keep this note
            package_name = "com.example.old"
            custom_setting = make_custom_value()
            user_permission = {
              "INTERNET",
            }
        """.trimIndent() + "\n"
        val config = config().copy(appName = "New \"Name\"")
        val edited = read(original).edit(config)
        val updated = edited.source

        assertTrue(updated.contains("-- project metadata"))
        assertTrue(updated.contains("-- keep this note"))
        assertTrue(updated.contains("custom_setting = make_custom_value()"))
        assertEquals(1, Regex("(?m)^app_name\\s*=").findAll(updated).count())
        assertFalse(updated.contains("com.example.old"))

        assertEquals(config.copy(userPermission = listOf("CAMERA")), edited.values)
    }

    @Test
    fun updatesReturnedTableAndAppendsMissingFieldsInsideIt() {
        val original = """
            return {
              app_name = "Old",
              custom_setting = 7,
            }
        """.trimIndent() + "\n"

        val edited = read(original).edit(config())
        val updated = edited.source

        assertTrue(updated.startsWith("return {"))
        assertTrue(updated.contains("custom_setting = 7"))
        assertFalse(Regex("(?m)^package_name\\s*=").containsMatchIn(updated))
        assertEquals("New", edited.values.appName)
        assertEquals("com.example.newapp", edited.values.packageName)
        assertEquals(listOf("CAMERA"), edited.values.userPermission)
    }

    @Test
    fun appendsToInlineReturnedTableWithoutTrailingComma() {
        val edited = read("return { app_name = \"Old\" }").edit(config())

        assertTrue(edited.source.startsWith("return { app_name = \"New\","))
        assertEquals("com.example.newapp", edited.values.packageName)
        assertEquals(listOf("CAMERA"), edited.values.userPermission)
    }

    @Test
    fun appendsAfterComputedCustomReturnedField() {
        val original = "return { custom = make_value(1, 2) }"

        val edited = read(original).edit(config())

        assertTrue(edited.source.contains("custom = make_value(1, 2)"))
        assertEquals("New", edited.values.appName)
    }

    @Test
    fun updatesValueWhoseTableStartsOnTheNextLine() {
        val original = """
            app_name = "Old"
            package_name = "com.example.old"
            user_permission =
            {
              "INTERNET", -- keep this note
            }
        """.trimIndent() + "\n"

        val document = read(original)
        val edited = document.edit(document.values.copy(userPermission = listOf("CAMERA")))

        assertEquals(original.replace("INTERNET", "CAMERA"), edited.source)
        assertEquals(listOf("CAMERA"), edited.values.userPermission)
    }

    @Test
    fun rejectsInvalidEditsAsInputErrors() {
        val document = read("package_name = 'com.example.app'\nver_code = 1\n")

        val error = assertThrows(InitConfigException::class.java) {
            document.edit(document.values.copy(versionCode = 0))
        }

        assertEquals("ver_code", error.issue.key)
        assertEquals(0, error.issue.line)
        assertEquals(0, error.issue.column)
    }

    @Test
    fun preservesAssignmentsInsideFunctionBodies() {
        val original = """
            app_name = "Old"
            function configure()
              app_name = "function-local-lookalike"
            end
            package_name = "com.example.old"
        """.trimIndent() + "\n"

        val document = read(original)
        val edited = document.edit(document.values.copy(appName = "New"))

        assertEquals(original.replace("\"Old\"", "\"New\""), edited.source)
        assertEquals("New", edited.values.appName)
        assertEquals("com.example.old", edited.values.packageName)
    }

    @Test
    fun synchronizesNeLuaJLegacyThemeAndPreservesPlatformTheme() {
        val pkg = "package_name = 'com.example.app'\n"
        val legacy = read(pkg + "theme = 'Theme_NeLuaJ_Old'\nNeLuaJ_Theme = 'Theme_NeLuaJ_Other'\n")
        val platform = read(pkg + "theme = 'Theme_Material'\n")
        val theme = "Theme_NeLuaJ_Compat"

        val updatedLegacy = legacy.edit(legacy.values.copy(theme = theme))
        val updatedPlatform = platform.edit(platform.values.copy(theme = theme))

        assertEquals("Theme_NeLuaJ_Other", legacy.values.theme)
        assertEquals(pkg + "theme = '$theme'\nNeLuaJ_Theme = '$theme'\n", updatedLegacy.source)
        assertEquals("Theme_Material", platform.values.theme)
        assertEquals(platform.source + "NeLuaJ_Theme = \"$theme\"\n", updatedPlatform.source)
        assertEquals(theme, updatedPlatform.values.theme)
    }

    @Test
    fun returnsTheSameDocumentForANoOpAndOnlyEditsTheActiveAssignment() {
        val source = """
            return {
              version_name = 'inactive alias',
              ver_name = 'inactive duplicate',
              ver_name = '1.0', -- version note
              package_name = 'com.example.app',
              user_permission = {'android.permission.INTERNET'},
            }
        """.trimIndent()
        val document = read(source)

        val samePermissions = document.values.copy(userPermission = listOf("android.permission.INTERNET", "INTERNET"))
        assertSame(document, document.edit(samePermissions))
        assertEquals("1.0", document.values.versionName)

        val edited = document.edit(document.values.copy(versionName = "2.0"))
        assertEquals(source.replace("'1.0'", "'2.0'"), edited.source)
        assertEquals("2.0", edited.values.versionName)
        assertSame(edited, edited.edit(edited.values))
    }

    @Test
    fun savesOnlyChangedFieldsWithoutReformattingAnUnchangedPermissionSelection() {
        val source = "\uFEFF-- Preserve the source form\r\n" +
            "app_name = ' Padded name '\r\npackage_name = 'com.example.app'\r\n" +
            "version_name = [[ padded version ]]\r\ndebugmode = false\r\n" +
            "user_permission = { 'com.vendor.permission.CUSTOM', 'FUTURE_PERMISSION', 'android.permission.INTERNET' }\r\n"
        val file = temp.newFile("init.lua").apply { writeText(source) }
        val editor = InitConfigFile.open(file)
        val permissions = editor.draft.userPermission
        assertEquals(listOf("com.vendor.permission.CUSTOM", "FUTURE_PERMISSION", "INTERNET"), permissions)
        val available = listOf(PermissionItem("CAMERA", "", false), PermissionItem("INTERNET", "", true))
        editor.draft = editor.draft.copy(userPermission = mergePermissionSelection(permissions, available))
        assertFalse(editor.isDirty)

        editor.draft = editor.draft.copy(debuggable = true)
        editor.save()
        assertEquals(source.replace("debugmode = false", "debugmode = true"), file.readText())
        assertFalse(editor.isDirty)

        available[0].checked = true
        available[1].checked = false
        editor.draft = editor.draft.copy(
            userPermission = mergePermissionSelection(editor.draft.userPermission, available)
        )
        editor.save()
        assertEquals(
            listOf("com.vendor.permission.CUSTOM", "FUTURE_PERMISSION", "CAMERA"),
            InitConfigFile.open(file).draft.userPermission
        )
        assertTrue(file.readText().contains("version_name = [[ padded version ]]"))
    }

    @Test
    fun rejectsExternalCommentEditsAndKeepsTheDraftUntilReloaded() {
        val source = "-- note A\npackage_name = 'com.example.app'\nver_name = '1.0'\n"
        val file = temp.newFile("init.lua").apply { writeText(source) }
        val editor = InitConfigFile.open(file)
        editor.draft = editor.draft.copy(versionName = "2.0")

        val modified = source.replace("note A", "note B")
        file.writeText(modified)
        assertThrows(StaleInitConfigException::class.java) { editor.requireUnchanged() }
        val conflict = assertThrows(StaleInitConfigException::class.java) { editor.save() }
        assertTrue(conflict.message.orEmpty().contains("Reload"))
        assertEquals(modified, file.readText())
        assertEquals("2.0", editor.draft.versionName)
        assertTrue(editor.isDirty)

        val reloaded = InitConfigFile.open(file)
        assertEquals("1.0", reloaded.draft.versionName)
        reloaded.draft = reloaded.draft.copy(versionName = "2.0")
        reloaded.save()
        reloaded.requireUnchanged()
        assertTrue(file.readText().startsWith("-- note B\n"))
        assertEquals("2.0", InitConfigFile.open(file).draft.versionName)
    }

    @Test fun concurrentInitPublicationKeepsTheDraftForRetry() {
        val file = temp.newFile("init.lua")
        val before = "package_name = 'com.example.init'\nversion_name = '1.0'\n"
        file.writeText(before)
        val editor = InitConfigFile.open(file)
        editor.draft = editor.draft.copy(versionName = "2.0")

        InitConfigLock.withLock(file.toPath()) {
            assertThrows(InitConfigBusyException::class.java) { editor.save() }
            assertEquals(before, file.readText())
            assertTrue(editor.isDirty)
        }
        editor.save()
        assertEquals(before.replace("1.0", "2.0"), file.readText())
        assertFalse(editor.isDirty)
    }

    private fun config() = ProjectInitValues(
        appName = "New",
        packageName = "com.example.newapp",
        versionName = "2.0",
        versionCode = 2,
        debuggable = false,
        targetSDK = 35,
        minSDK = 26,
        theme = "Theme_NeLuaJ_Compat",
        userPermission = listOf("CAMERA", "CAMERA")
    )

    private fun read(source: String) = InitConfigContract.read(source, "Demo")
}
