package com.nekolaska.apk

import com.android.apksig.ApkVerifier
import com.nekolaska.data.BuildOptions
import com.nekolaska.data.ProjectInitValues
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BuildVerificationTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val app = ApkIdentity("com.example.app", "2.0", 25)
    private val allSchemes = BuildOptions(
        compileLua = false, deDex = false, skipSmaliComment = false, skipDexDebug = false,
        keepIcon = true, keepOpt = true, keepAService = false, keepWService = false,
        keepLuaService = true, keepNotificationService = false, v1 = true, v2 = true, v3 = true, v4 = true
    )

    @Test
    fun signsAndExportsTwiceWithTheConfirmedIdentity() {
        // The default pass skips both lower schemes for this manifest.
        val unsigned = unsignedApk(minSdk = 28)
        val keyDirectory = temp.newFolder("keys")
        val prefs = MySignerTest.MemoryPreferences().prefs
        val fingerprint = MySigner(keyDirectory, prefs).certificateSha256()
        val storage = temp.newFolder("storage")
        val builds = storage.resolve("LuaJ/Builds")
        val apkName = createApkName("App", app.versionName.orEmpty(), app.packageName, app.versionCode.toInt())
        val preflight = BuildPreflight(
            FrozenBaseApk(unsigned, ApkIdentity("com.example.base", "1.0", 1), unsigned.path, 0, sha256(unsigned) {}, 0),
            FrozenProject(temp.newFolder("project"), keepIcon = true, compiledLua = null),
            ProjectInitValues(
                "App", app.packageName, app.versionName.orEmpty(), app.versionCode.toInt(), false, 29, 28, "", emptyList()
            ),
            allSchemes, fingerprint, apkName, projectPath = "Demo"
        )

        fun attempt(number: Int): File {
            val signer = MySigner(keyDirectory, prefs)
            val signed = File(temp.root, "signed-$number.apk")
            val idsig = File(temp.root, "${signed.name}.idsig")
            assertEquals(fingerprint, signer.certificateSha256())
            signer.start(unsigned.path, signed.path, v4 = true, expectedCertificateSha256 = fingerprint)
            val verified = verifyBuild(signed, idsig, app, fingerprint, allSchemes)
            return exportBuild(builds, apkName, signed, idsig, preflight.buildRecord(verified)) {}.file
        }

        val first = attempt(1)
        val firstApk = first.readBytes()
        val firstIdsig = first.resolveSibling("${first.name}.idsig").readBytes()
        val second = attempt(2)
        assertEquals(apkName, first.name)
        assertEquals("${apkName.removeSuffix(".apk")}-2.apk", second.name)
        assertArrayEquals(firstApk, first.readBytes())
        assertArrayEquals(firstIdsig, first.resolveSibling("${first.name}.idsig").readBytes())
        val defaultResult = ApkVerifier.Builder(first).build().verify()
        assertTrue(defaultResult.isVerified)
        assertFalse(defaultResult.isVerifiedUsingV1Scheme)
        assertFalse(defaultResult.isVerifiedUsingV2Scheme)
        for (apk in listOf(first, second)) {
            val idsig = apk.resolveSibling("${apk.name}.idsig")
            assertEquals(allSchemes.signingSchemes, verifyBuild(apk, idsig, app, fingerprint, allSchemes))
            val receipt = Properties().apply {
                apk.resolveSibling("${apk.name}.build.properties").inputStream().use { load(it) }
            }
            assertEquals(fingerprint, receipt.getProperty("signing.certificate.sha256"))
            assertEquals("V1,V2,V3,V4", receipt.getProperty("signing.schemes"))
            assertEquals(apk.name, receipt.getProperty("output.apk"))
            assertEquals(idsig.name, receipt.getProperty("output.idsig"))
            assertEquals(sha256(apk) {}, receipt.getProperty("output.apk.sha256"))
            assertEquals(apk.length().toString(), receipt.getProperty("output.apk.bytes"))
        }

        val entries = readBuildHistory(storage, "Demo", "com.example.renamed") {}
        assertEquals(setOf(first.name, second.name), entries.map { it.target.apkName }.toSet())
        assertTrue(readBuildHistory(storage, "Other", app.packageName) {}.isEmpty())
        val target = entries.single { it.target.apkName == first.name }.target
        val cache = temp.newFolder("cache")
        val staged = stageVerifiedApk(storage, cache, target) {}
        assertTrue(staged.toPath().startsWith(cache.resolve("history-apks").toPath()))
        assertArrayEquals(firstApk, staged.readBytes())
        assertThrows(ApkHandoffCacheFull::class.java) {
            stageVerifiedApk(storage, cache, target, maxCacheBytes = target.apkSize) {}
        }
        assertThrows(IOException::class.java) {
            stageVerifiedApk(storage, cache, target.copy(certificateSha256 = "00".repeat(32))) {}
        }
        assertThrows(IOException::class.java) {
            stageVerifiedApk(storage, cache, target.copy(app = app.copy(versionCode = 26))) {}
        }
        assertEquals(listOf(staged.parentFile), cache.resolve("history-apks").listFiles()?.toList())

        val idsig = first.resolveSibling("${first.name}.idsig")
        val mismatches = listOf(
            app.copy(packageName = "com.example.other"), app.copy(versionName = "2.1"), app.copy(versionCode = 26)
        )
        for (mismatch in mismatches) {
            val error = assertThrows(IOException::class.java) {
                verifyBuild(first, idsig, mismatch, fingerprint, allSchemes)
            }
            assertTrue(error.message.orEmpty().contains("package or version"))
        }
        val wrongCertificate = assertThrows(IOException::class.java) {
            verifyBuild(first, idsig, app, "00".repeat(32), allSchemes)
        }
        assertTrue(wrongCertificate.message.orEmpty().contains("certificate differs"))

        assertThrows(IOException::class.java) {
            verifyBuild(first, null, app, fingerprint, allSchemes)
        }
        val corrupt = temp.newFile("corrupt.idsig").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        assertThrows(IOException::class.java) {
            verifyBuild(first, corrupt, app, fingerprint, allSchemes)
        }
        first.writeBytes(firstApk.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
        assertThrows(IOException::class.java) { stageVerifiedApk(storage, cache, target) {} }
        assertArrayEquals(firstApk, staged.readBytes())
    }

    @Test
    fun rejectsAnyMissingSelectedSchemeEvenWhenTheApkIsOtherwiseValid() {
        val unsigned = unsignedApk(minSdk = 28)
        val signer = MySigner(temp.newFolder("keys"), MySignerTest.MemoryPreferences().prefs)
        val fingerprint = signer.certificateSha256()
        val requested = allSchemes.copy(v4 = false)
        val incomplete = listOf(
            Triple(requested.copy(v1 = false), "API 23", "no-v1.apk"),
            Triple(requested.copy(v2 = false), "V2 signature", "no-v2.apk"),
            Triple(requested.copy(v3 = false), "V3 signature", "no-v3.apk")
        )
        for ((actual, diagnostic, filename) in incomplete) {
            val signed = temp.root.resolve(filename)
            signer.start(unsigned.path, signed.path, actual.v1, actual.v2, actual.v3, actual.v4, fingerprint)
            assertEquals(actual.signingSchemes, verifyBuild(signed, null, app, fingerprint, actual))
            val error = assertThrows(IOException::class.java) {
                verifyBuild(signed, null, app, fingerprint, requested)
            }
            assertTrue(error.message.orEmpty(), error.message.orEmpty().contains(diagnostic))
        }
    }

    private fun unsignedApk(minSdk: Int): File {
        val manifest = temp.newFile("AndroidManifest.xml")
        AndroidManifestBlock().apply {
            setPackageName(app.packageName)
            setVersionCode(app.versionCode.toInt())
            setVersionName(app.versionName)
            setMinSdkVersion(minSdk)
            setTargetSdkVersion(29)
            getOrCreateApplicationElement()
            refreshFull()
            writeBytes(manifest)
        }
        return temp.newFile("unsigned.apk").apply {
            ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(manifest.name))
                manifest.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }
}
