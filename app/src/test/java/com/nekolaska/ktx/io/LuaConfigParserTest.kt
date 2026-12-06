package com.nekolaska.ktx.io

import com.nekolaska.data.InitConfigContract
import com.nekolaska.data.InitConfigException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.luaj.lib.jse.JsePlatform
import java.io.IOException

class LuaConfigParserTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun parsesAssignmentsWithoutExecutingCode() {
        val config = read(
            """
            --[[ package_name = "ignored.comment" ]]
            app_name = "Demo\nApp"
            package_name = 'com.example.demo'
            ver_code = "7"
            dangerous = os.execute(
              get_command("never run")
            )
            debug_mode = true
            user_permission = {
              "android.permission.INTERNET",
              "INTERNET",
              'CAMERA',
            }
            """.trimIndent()
        )

        assertEquals("Demo\nApp", config.values.appName)
        assertEquals("com.example.demo", config.values.packageName)
        assertEquals(7, config.values.versionCode)
        assertTrue(config.values.debuggable)
        assertEquals(listOf("INTERNET", "CAMERA"), config.values.userPermission)
    }

    @Test
    fun parsesReturnedTable() {
        val config = read(
            """
            return {
              app_name = "Returned",
              target_sdk = 35,
              user_permission = { "INTERNET" },
            }
            """.trimIndent()
        )

        assertEquals("Returned", config.values.appName)
        assertEquals(35, config.values.targetSDK)
        assertEquals(listOf("INTERNET"), config.values.userPermission)
    }

    @Test
    fun readsLegacyNumbersAndCanonicalizesOnlyStandardShortPermissions() {
        val config = read(
            """
            package_name = 'com.Example9_app'
            version_name = 1.20
            version_code = 2.147483647e9
            min_sdk = 210e-1
            target_sdk = 3.3e1 -- next field starts after this numeral
            user_permission = {
              'internet', 'android.permission.INTERNET', 'access_network_state',
              'com.Vendor.permission.ReadData', 'com.Vendor.permission.readData',
            }
            """.trimIndent()
        )

        assertEquals("1.20", config.values.versionName)
        assertEquals(Int.MAX_VALUE, config.values.versionCode)
        assertEquals(21, config.values.minSDK)
        assertEquals(33, config.values.targetSDK)
        assertEquals(33, read("target_sdk = 0x21").values.targetSDK)
        assertEquals(
            listOf("INTERNET", "ACCESS_NETWORK_STATE", "com.Vendor.permission.ReadData", "com.Vendor.permission.readData"),
            config.values.userPermission
        )
        assertTrue(config.validationErrors().isEmpty())
    }

    @Test
    fun rejectsFractionalAndOutOfRangeIntegerLiterals() {
        val invalid = listOf("33.5", "33.000000000000000001", "1e-9999", "1e9999", "2147483648.0", "0x80000000")
        for (field in listOf("ver_code", "min_sdk", "target_sdk")) {
            for (literal in invalid) {
                val error = assertThrows(InitConfigException::class.java) {
                    read("$field = $literal")
                }
                assertEquals("$field = $literal", field, error.issue.key)
                assertTrue(error.issue.message, error.issue.message.contains("32-bit"))
            }
        }
        assertEquals(Int.MIN_VALUE, read("ver_code = -2.147483648e9").values.versionCode)
    }

    @Test
    fun editsNumericVersionNamesWithoutRemovingCommentsAfterTheSign() {
        val source = "\uFEFFpackage_name = 'com.example.app'\r\n" +
            "version_name = - --[=[ sign note ]=]\r\n  1.20 -- release note\r\n"
        val document = read(source)
        assertEquals("-1.20", document.values.versionName)

        val edited = document.edit(document.values.copy(versionName = "2.0-beta"))
        val expected = source.replace("- --[=[", " --[=[").replace("1.20", "\"2.0-beta\"")
        assertArrayEquals(expected.toByteArray(), edited.source.toByteArray())
        assertEquals("2.0-beta", edited.values.versionName)
    }

    @Test
    fun validatesEachPackageSegmentAgainstAndroidRulesAndJavaKeywords() {
        val invalid = listOf(
            "example", "_com.example", "com._app", "com.1app", "com.é", "com.class", "com.null", "com..app", "com.example."
        )
        for (name in invalid) {
            val errors = read("package_name = '$name'").validationErrors()
            assertEquals(name, listOf("package_name"), errors.map { it.key })
        }
        assertTrue(read("package_name = 'Com.Class'").validationErrors().isEmpty())
    }

    @Test
    fun rejectsReturnedExpression() {
        val error = assertThrows(InitConfigException::class.java) {
            read("return make_config()")
        }
        assertEquals(1, error.issue.line)
        assertEquals(8, error.issue.column)
    }

    @Test
    fun rejectsLocalManagedFieldsAndAlternateEnvironments() {
        val error = assertThrows(InitConfigException::class.java) {
            read("local app_name = \"not-a-global-config\"\n")
        }
        assertEquals("app_name", error.issue.key)
        assertEquals(1, error.issue.line)
        assertEquals(1, error.issue.column)
        assertEquals("_ENV", assertThrows(InitConfigException::class.java) {
            read("local _ENV = nil\npackage_name = 'com.example.demo'")
        }.issue.key)
    }

    @Test
    fun keepsUnrelatedLocalLiteralsAroundReturnedConfig() {
        val source = "local note = 'keep me'\nreturn { package_name = 'com.example.demo', ver_name = '1.0' }"
        val document = read(source)
        val edited = document.edit(document.values.copy(versionName = "2.0"))

        assertEquals("com.example.demo", document.values.packageName)
        assertEquals(source.replace("'1.0'", "'2.0'"), edited.source)
        assertEquals(null to "com.example.demo", InitConfigContract.literalIdentity(source))
    }

    @Test
    fun acceptsSemicolonsButNotCommasBetweenGlobalAssignments() {
        val error = assertThrows(InitConfigException::class.java) {
            read("app_name = 'Demo', package_name = 'com.example.demo', ver_code = 9,")
        }
        assertEquals("app_name", error.issue.key)
        assertEquals(1, error.issue.line)

        val config = read("app_name = 'Demo'; package_name = 'com.example.demo'; ver_code = 9;")
        assertEquals("Demo", config.values.appName)
        assertEquals("com.example.demo", config.values.packageName)
        assertEquals(9, config.values.versionCode)
    }

    @Test
    fun preservesComputedCustomReturnedFields() {
        val source = "return { app_name = 'Demo', custom = make_value(1, nested(2)), target_sdk = 35 }"
        val config = read(source)

        assertEquals("Demo", config.values.appName)
        assertEquals(35, config.values.targetSDK)
        assertEquals(source, config.source)
    }

    @Test
    fun pointsToComputedManagedValuesAndStillFindsLiteralIdentity() {
        val source = """
            app_name = nil
            appname = 'Legacy name'
            ver_name =
              make_version()
            package_name = 'com.example.demo'
        """.trimIndent()
        val error = assertThrows(InitConfigException::class.java) { read(source) }

        assertEquals("ver_name", error.issue.key)
        assertEquals(4, error.issue.line)
        assertEquals(3, error.issue.column)
        assertEquals("Legacy name" to "com.example.demo", InitConfigContract.literalIdentity(source))
    }

    @Test
    fun rejectsMalformedPermissionArraysAtTheOffendingItem() {
        val error = assertThrows(InitConfigException::class.java) {
            read("user_permission = {\n  'INTERNET',\n  false\n}")
        }
        assertEquals("user_permission", error.issue.key)
        assertEquals(3, error.issue.line)
        assertEquals(3, error.issue.column)
    }

    @Test
    fun normalizesLuaLongStringNewlines() {
        val config = read("app_name = [==[\n\rDemo ]=] \\u{65E5}\rName\r\n]==]\nver_name = 1.20")

        assertEquals("Demo ]=] \\u{65E5}\nName\n", config.values.appName)
        assertEquals("1.20", config.values.versionName)
    }

    @Test
    fun aNumericVersionFollowedByConcatenationIsComputed() {
        val error = assertThrows(InitConfigException::class.java) {
            read("ver_name = 1.20 --[=[ note ]=]\n .. [=[-beta]=]")
        }
        assertEquals("ver_name", error.issue.key)
        assertTrue(error.issue.message, error.issue.message.contains("literal"))
    }

    @Test
    fun acceptsFourDigitUnicodeEscapesAndRejectsAmbiguousOrInvalidForms() {
        val escaped = "\\u65E5\\u672C"
        val config = read("app_name = '$escaped'")
        val runtime = JsePlatform.standardGlobals().load("return '$escaped'").call()
        assertEquals("日本", config.values.appName)
        assertEquals(runtime.tojstring(), config.values.appName)

        val invalid = mapOf("\\u{65E5}" to "braces", "\\u65E" to "four", "\\u65E50" to "four", "\\uD800" to "surrogate")
        for ((escape, message) in invalid) {
            val error = assertThrows(InitConfigException::class.java) {
                read("\uFEFF-- note\r\napp_name = '$escape'")
            }
            assertEquals(2, error.issue.line)
            assertEquals(13, error.issue.column)
            assertTrue(error.issue.message, error.issue.message.contains(message))
        }
    }

    @Test
    fun rejectsUnterminatedTables() {
        val error = assertThrows(InitConfigException::class.java) { read("user_permission = { 'INTERNET'") }
        assertEquals("user_permission", error.issue.key)
    }

    @Test
    fun sourceReadPreservesUtf8BomAndCrLf() {
        val expected = "\uFEFFapp_name = 'Démo'\r\npackage_name = 'com.example.demo'\r\n"
        val bytes = expected.toByteArray(Charsets.UTF_8)
        val file = temp.newFile("init.lua").apply { writeBytes(bytes) }
        val document = read(InitConfigContract.readSource(file))

        assertEquals("Démo", document.values.appName)
        assertEquals(expected, document.source)
        assertArrayEquals(bytes, document.source.toByteArray(Charsets.UTF_8))
    }

    @Test
    fun rejectsInvalidUtf8AndSourceLargerThanTheSharedLimit() {
        val file = temp.newFile("init.lua")
        file.writeBytes(byteArrayOf(0xc3.toByte(), 0x28))
        assertThrows(IOException::class.java) { InitConfigContract.readSource(file) }

        val atLimit = "--" + " ".repeat(InitConfigContract.MAX_SOURCE_BYTES - 2)
        file.writeText(atLimit, Charsets.UTF_8)
        assertEquals(atLimit, InitConfigContract.readSource(file))
        file.appendText(" ", Charsets.UTF_8)
        assertThrows(IOException::class.java) { InitConfigContract.readSource(file) }
        assertThrows(InitConfigException::class.java) { read(atLimit + " ") }
    }

    private fun read(source: String) = InitConfigContract.read(source, "Demo")
}
