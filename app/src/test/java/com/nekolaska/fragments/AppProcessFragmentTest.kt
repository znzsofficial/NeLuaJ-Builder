package com.nekolaska.fragments

import com.nekolaska.apk.createApkName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppProcessFragmentTest {
    @Test
    fun createsFilesystemSafeUtf8ApkName() {
        val name = createApkName("应用🙂".repeat(100), "版本", "com.example.app", 42)

        assertTrue(name.endsWith("_com.example.app_42.apk"))
        assertEquals(name, name.toByteArray(Charsets.UTF_8).decodeToString(throwOnInvalidSequence = true))
        assertTrue(name.replace(".apk", "-2147483647.apk.build.properties").toByteArray(Charsets.UTF_8).size <= 255)
    }

    @Test
    fun replacesInvalidFilenameCharacters() {
        assertEquals("My_App_1.0_com.example.app_42.apk", createApkName("My/App", "1.0", "com.example.app", 42))
    }

    @Test
    fun keepsVersionAndDistinguishesExceptionallyLongPackages() {
        val prefix = "com.example.${"app".repeat(80)}"
        val name = createApkName("App", "1.0", "$prefix.first", 42)
        assertTrue(name.startsWith("com.example."))
        assertTrue(name.endsWith("_42.apk"))
        assertTrue(name != createApkName("App", "1.0", "$prefix.second", 42))
    }
}
