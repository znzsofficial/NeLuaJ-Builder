package com.nekolaska.apk

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

internal enum class BuildStage {
    DECODE,
    REBUILD,
    SIGN_AND_VERIFY,
    EXPORT
}

internal class PreparedBaseChangedException : IOException(
    "The prepared base APK changed. Review fresh inputs before building."
)

/** The caller owns the workspace. Stage and Smali callbacks run in the caller's context. */
internal suspend fun assembleUnsignedApk(
    cacheRoot: File,
    workspace: File,
    preflight: BuildPreflight,
    log: LogCallback = LogCallback {},
    onStage: suspend (BuildStage) -> Unit = {},
    selectSmali: suspend (File) -> List<File> = { emptyList() }
): File {
    currentCoroutineContext().ensureActive()
    onStage(BuildStage.DECODE)
    val (editor, expectedManifest) = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        BuildWorkspace.mutex.withLock {
            if (sha256(preflight.base.file) { job.ensureActive() } != preflight.base.sha256) {
                throw PreparedBaseChangedException()
            }
            job.ensureActive()
            val editor = Editor(cacheRoot, workspace, log)
            editor to editor.decode(preflight) { job.ensureActive() }
        }
    }

    val smaliDir = editor.cacheDir.resolve("smali")
    val selectedClasses = if (preflight.options.deDex && withContext(Dispatchers.IO) { smaliDir.isDirectory }) {
        currentCoroutineContext().ensureActive()
        selectSmali(smaliDir)
    } else {
        emptyList()
    }

    currentCoroutineContext().ensureActive()
    onStage(BuildStage.REBUILD)
    val unsignedApk = workspace.resolve("unsigned.apk")
    withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        val smaliRoot = smaliDir.canonicalFile.toPath()
        var smaliChanged = false
        for (file in selectedClasses) {
            job.ensureActive()
            val path = file.canonicalFile.toPath()
            if (!path.startsWith(smaliRoot)) throw IOException("Class selection is outside the decoded Smali directory")
            if (file.isDirectory || !file.exists()) continue // The tree also returns checked parent folders.
            if (!file.delete()) throw IOException("Cannot remove selected class: ${smaliRoot.relativize(path)}")
            smaliChanged = true
        }
        val expectedDex = if (preflight.options.deDex) null else readDexEntries(preflight.base.file)
        BuildWorkspace.mutex.withLock {
            job.ensureActive()
            // APKEditor's timestamp check can miss deletions, so reassemble after removing classes.
            editor.build(unsignedApk.absolutePath, skipSmaliCache = smaliChanged)
            job.ensureActive()
            verifyBuiltManifest(unsignedApk, expectedManifest)
        }
        expectedDex?.let { verifyPreservedDex(unsignedApk, it) }
        job.ensureActive()
    }
    return unsignedApk
}

private val dexEntryName = Regex("""classes[^/]*\.dex""")

private data class DexEntry(val crc: Long, val bytes: Long)

private fun readDexEntries(apk: File): Map<String, DexEntry> = ZipFile(apk).use { zip ->
    val entries = mutableMapOf<String, DexEntry>()
    for (entry in zip.entries().asSequence()) {
        if (!dexEntryName.matches(entry.name)) continue
        if (entries.put(entry.name, DexEntry(entry.crc, entry.size)) != null) {
            throw IOException("APK contains duplicate DEX entry: ${entry.name}")
        }
    }
    entries
}

private fun verifyPreservedDex(apk: File, expected: Map<String, DexEntry>) {
    val actual = readDexEntries(apk)
    if (actual != expected) {
        val missing = expected.keys - actual.keys
        val unexpected = actual.keys - expected.keys
        val changed = (expected.keys intersect actual.keys).filter { expected[it] != actual[it] }
        throw IOException("Rebuilt APK DEX entries differ. Missing: $missing; unexpected: $unexpected; changed: $changed.")
    }
}

internal suspend fun buildConfirmedApk(
    context: Context,
    workspace: File,
    buildsDir: File,
    preflight: BuildPreflight,
    log: LogCallback,
    onStage: suspend (BuildStage) -> Unit,
    selectSmali: suspend (File) -> List<File>,
    onExportCommitted: (ExportedApk) -> Unit
) {
    val unsignedApk = assembleUnsignedApk(context.cacheDir, workspace, preflight, log, onStage, selectSmali)
    val options = preflight.options
    val signedApk = workspace.resolve("signed.apk")
    val sidecar = workspace.resolve("signed.apk.idsig").takeIf { options.v4 }

    currentCoroutineContext().ensureActive()
    onStage(BuildStage.SIGN_AND_VERIFY)
    log("Signing APK with ${options.signingSchemes.joinToString()}")
    val verifiedSigningSchemes = withContext(Dispatchers.IO) {
        MySigner(context).start(
            unsignedApk.absolutePath, signedApk.absolutePath,
            v1 = options.v1, v2 = options.v2, v3 = options.v3, v4 = options.v4,
            expectedCertificateSha256 = preflight.certificateSha256
        )
        val job = currentCoroutineContext()
        job.ensureActive()
        verifyBuild(signedApk, sidecar, preflight.appIdentity, preflight.certificateSha256, options) {
            job.ensureActive()
        }
    }

    currentCoroutineContext().ensureActive()
    onStage(BuildStage.EXPORT)
    withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        val artifact = exportBuild(
            buildsDir, preflight.apkName, signedApk, sidecar, preflight.buildRecord(verifiedSigningSchemes)
        ) { job.ensureActive() }
        // Notify the caller before cancellation can discard the result on the return to its dispatcher.
        onExportCommitted(artifact)
    }
}
