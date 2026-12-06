package com.nekolaska.apk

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
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class BuildExportTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val apkName = "App_v1_com.example.app_1.apk"

    @Test
    fun preservesExistingApkOrSidecarAndRecordsOutputHash() {
        val builds = temp.newFolder("builds")
        val apk = temp.newFile("signed.apk").apply { writeText("apk bytes") }
        val original = builds.resolve(apkName).apply { writeText("old apk") }
        val straySidecar = builds.resolve("${apkName.removeSuffix(".apk")}-2.apk.idsig").apply { writeText("old sidecar") }
        val file = exportBuild(builds, apkName, apk, null, Properties().apply {
            setProperty("base.packageName", "com.example.base")
        }) {}.file

        assertEquals("old apk", original.readText())
        assertEquals("old sidecar", straySidecar.readText())
        assertEquals("${apkName.removeSuffix(".apk")}-3.apk", file.name)
        assertEquals("apk bytes", file.readText())
        val record = Properties().apply {
            builds.resolve("${file.name}.build.properties").inputStream().use { load(it) }
        }
        assertEquals(file.name, record.getProperty("output.apk"))
        assertEquals(sha256(file) {}, record.getProperty("output.apk.sha256"))
        assertEquals("com.example.base", record.getProperty("base.packageName"))
        assertFalse(record.containsKey("output.idsig"))
    }

    @Test
    fun simultaneousExportsUseDistinctNamesAndMatchingArtifacts() {
        val builds = temp.newFolder("builds")
        val executor = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        try {
            val exports = (1..2).map { number ->
                val source = temp.newFile("signed-$number.apk").apply { writeText("apk $number") }
                val sidecar = temp.newFile("signed-$number.apk.idsig").apply { writeText("idsig $number") }
                executor.submit<File> {
                    ready.countDown()
                    check(ready.await(5, TimeUnit.SECONDS))
                    exportBuild(builds, apkName, source, sidecar, Properties()) {}.file
                }
            }.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(2, exports.map { it.name }.toSet().size)
            for ((i, apk) in exports.withIndex()) {
                assertEquals("apk ${i + 1}", apk.readText())
                assertEquals("idsig ${i + 1}", builds.resolve("${apk.name}.idsig").readText())
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun cancellationWhileWritingApkCompensatesForAllNewFiles() {
        val builds = temp.newFolder("builds")
        val source = temp.newFile("signed.apk").apply { writeBytes(ByteArray(128 * 1024)) }
        val idsig = temp.newFile("signed.apk.idsig").apply { writeText("idsig bytes") }
        val previous = builds.resolve("previous.apk").apply { writeText("previous apk") }
        assertThrows(CancellationException::class.java) {
            exportBuild(builds, apkName, source, idsig, Properties()) {
                if (builds.resolve(apkName).length() > 0) throw CancellationException("Cancel export")
            }
        }
        assertEquals(setOf(previous.name), builds.list().orEmpty().toSet())
        assertEquals("previous apk", previous.readText())
    }

    @Test
    fun cancellationAtTheCommitCheckRollsBackTheCompletedWrites() {
        val builds = temp.newFolder("builds")
        val source = temp.newFile("signed.apk").apply { writeText("apk bytes") }
        val idsig = temp.newFile("signed.apk.idsig").apply { writeText("idsig bytes") }
        val previous = builds.resolve("previous.apk").apply { writeText("previous apk") }
        val apk = builds.resolve(apkName)
        var completeFileChecks = 0

        assertThrows(CancellationException::class.java) {
            exportBuild(builds, apkName, source, idsig, Properties()) {
                // The EOF check sees all bytes once. The next check must run after close.
                if (apk.length() == source.length() && ++completeFileChecks == 2) {
                    throw CancellationException("Cancel before commit")
                }
            }
        }
        assertEquals(setOf(previous.name), builds.list().orEmpty().toSet())
        assertEquals("previous apk", previous.readText())
    }

    @Test
    fun failedSidecarWriteRemovesOnlyNewFiles() {
        val builds = temp.newFolder("builds")
        val source = temp.newFile("signed.apk").apply { writeText("apk bytes") }
        val previous = builds.resolve("previous.apk").apply { writeText("previous apk") }
        val missingSidecar = File(temp.root, "missing.idsig")

        assertThrows(IOException::class.java) {
            exportBuild(builds, apkName, source, missingSidecar, Properties()) {}
        }
        assertTrue(previous.isFile)
        assertEquals(setOf(previous.name), builds.list().orEmpty().toSet())
    }

    @Test
    fun changedPublicSidecarPreventsPublishingHistory() {
        val builds = temp.newFolder("builds")
        val apk = temp.newFile("signed.apk").apply { writeText("apk bytes") }
        val idsig = temp.newFile("signed.apk.idsig").apply { writeText("idsig bytes") }
        val exportedSig = builds.resolve("$apkName.idsig")
        val record = builds.resolve(apkName + BUILD_RECORD_SUFFIX)
        var changed = false

        assertThrows(IOException::class.java) {
            exportBuild(builds, apkName, apk, idsig, Properties()) {
                if (!changed && exportedSig.length() == idsig.length()) {
                    assertFalse(record.exists())
                    exportedSig.writeText("other bytes")
                    changed = true
                }
            }
        }
        assertTrue(changed)
        assertFalse(record.exists())
    }
}
