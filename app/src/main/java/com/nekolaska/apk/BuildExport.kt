package com.nekolaska.apk

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Properties

private val invalidApkNameChars = Regex("""[\\/:*?"<>|\u0000-\u001f\u007f]""")
private const val MAX_APK_BASENAME_BYTES = 222 // Leaves room for a collision suffix and .apk.build.properties.
internal const val BUILD_RECORD_SUFFIX = ".build.properties"

internal data class ExportedApk(val file: File, val bytes: Long, val sha256: String)
private data class CreatedExport(val file: File, val key: Any?)

internal fun createApkName(appName: String, versionName: String, packageName: String, versionCode: Int): String {
    val version = "_$versionCode"
    val fullIdentity = "$packageName$version"
    val identity = if (fullIdentity.toByteArray(Charsets.UTF_8).size <= MAX_APK_BASENAME_BYTES) {
        fullIdentity
    } else {
        // Keep the version code intact. The receipt always stores the complete package name.
        val packageHash = MessageDigest.getInstance("SHA-256").digest(packageName.toByteArray()).hexString().take(12)
        val packagePrefix = packageName.takeUtf8(MAX_APK_BASENAME_BYTES - packageHash.length - version.length - 1)
        "${packagePrefix.trimEnd('.')}-${packageHash}$version"
    }
    val identityBytes = identity.toByteArray(Charsets.UTF_8).size
    val label = "${appName}_$versionName"
        .replace(invalidApkNameChars, "_")
        .trim { it.isWhitespace() || it == '.' }
        .takeUtf8(MAX_APK_BASENAME_BYTES - identityBytes - 1)
        .trimEnd { it.isWhitespace() || it == '.' }
    val prefix = if (label.isNotEmpty()) "${label}_" else ""
    return "$prefix$identity.apk"
}

private fun String.takeUtf8(maxBytes: Int): String = buildString {
    var sourceIndex = 0
    var byteCount = 0
    while (sourceIndex < this@takeUtf8.length) {
        val codePoint = this@takeUtf8.codePointAt(sourceIndex)
        val text = String(Character.toChars(codePoint))
        val size = text.toByteArray(Charsets.UTF_8).size
        if (byteCount + size > maxBytes) break
        append(text)
        byteCount += size
        sourceIndex += Character.charCount(codePoint)
    }
}

internal fun exportBuild(
    buildsDir: File,
    apkName: String,
    apk: File,
    idsig: File?,
    record: Properties,
    checkActive: () -> Unit
): ExportedApk {
    Files.createDirectories(buildsDir.toPath())
    val apkDigest = sha256(apk, checkActive)
    val apkSize = apk.length()
    val idsigDigest = idsig?.let { sha256(it, checkActive) }
    val basename = apkName.removeSuffix(".apk")
    var sequence = 1
    while (true) {
        checkActive()
        val suffix = if (sequence == 1) "" else "-$sequence"
        val target = buildsDir.resolve("$basename$suffix.apk")
        val signatureTarget = buildsDir.resolve("${target.name}.idsig")
        val recordTarget = buildsDir.resolve(target.name + BUILD_RECORD_SUFFIX)
        if (listOf(target, signatureTarget, recordTarget).none { Files.exists(it.toPath(), NOFOLLOW_LINKS) }) {
            val created = mutableListOf<CreatedExport>()
            try {
                // Reserve the final name without a replacing rename on emulated storage.
                writeNew(target, created) { output -> apk.copyTo(output, checkActive) }
                if (idsig != null) {
                    writeNew(signatureTarget, created) { output -> idsig.copyTo(output, checkActive) }
                    checkCopied(signatureTarget, checkNotNull(idsigDigest), checkActive)
                } else if (Files.exists(signatureTarget.toPath(), NOFOLLOW_LINKS)) {
                    throw FileAlreadyExistsException(signatureTarget.absolutePath)
                }
                checkCopied(target, apkDigest, checkActive)

                // The history entry is visible only after both finished files matched the verified inputs.
                writeNew(recordTarget, created) { output ->
                    Properties().apply {
                        putAll(record)
                        setProperty("output.apk", target.name)
                        setProperty("output.apk.bytes", apkSize.toString())
                        setProperty("output.apk.sha256", apkDigest)
                        if (idsig != null) setProperty("output.idsig", signatureTarget.name)
                    }.store(output, "NeLuaJ+ Builder")
                }
                checkActive()
                return ExportedApk(target, apkSize, apkDigest)
            } catch (error: Throwable) {
                val cleaned = rollbackExport(created, error)
                if (error !is FileAlreadyExistsException || !cleaned) throw error
            }
        }
        if (sequence == Int.MAX_VALUE) throw IOException("Cannot allocate an unused APK filename")
        sequence++
    }
}

private fun exportAttributes(file: File) =
    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)

private fun checkCopied(file: File, digest: String, checkActive: () -> Unit) {
    val before = exportAttributes(file)
    if (!before.isRegularFile || sha256(file, checkActive) != digest) {
        throw IOException("Exported file changed during copying: ${file.name}")
    }
    val after = exportAttributes(file)
    if (!after.isRegularFile || before.fileKey() != after.fileKey() || before.size() != after.size() ||
        before.lastModifiedTime() != after.lastModifiedTime()) {
        throw IOException("Exported file changed during verification: ${file.name}")
    }
}

private fun writeNew(target: File, created: MutableList<CreatedExport>, write: (OutputStream) -> Unit) {
    Files.newOutputStream(target.toPath(), CREATE_NEW).use { output ->
        created.add(CreatedExport(target, exportAttributes(target).fileKey()))
        write(output)
    }
}

private fun File.copyTo(output: OutputStream, checkActive: () -> Unit) {
    inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            checkActive()
            val length = input.read(buffer)
            if (length < 0) break
            output.write(buffer, 0, length)
        }
    }
}

private fun rollbackExport(created: List<CreatedExport>, error: Throwable): Boolean {
    var cleaned = true
    for ((file, key) in created.asReversed()) {
        try {
            if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) continue
            val attrs = exportAttributes(file)
            if (!attrs.isRegularFile || (key != null && attrs.fileKey() != key)) continue
            Files.deleteIfExists(file.toPath())
        } catch (cleanupError: Exception) {
            error.addSuppressed(cleanupError)
            cleaned = false
        }
    }
    return cleaned
}
