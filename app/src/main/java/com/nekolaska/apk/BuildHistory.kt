package com.nekolaska.apk

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.PriorityQueue
import java.util.Properties

private const val MAX_RECORD_BYTES = 8 * 1024 * 1024 // Lua text can expand to escapes in a Properties record.
internal const val HISTORY_LIMIT = 200
private const val MAX_HISTORY_FIELD_LENGTH = 4096
private const val HANDOFF_CACHE_BYTES = 1024L * 1024 * 1024
private const val HANDOFF_TTL_MILLIS = 24L * 60 * 60 * 1000
private val sha256Hex = Regex("[a-fA-F0-9]{64}")
private val signingSchemes = setOf("V1", "V2", "V3", "V4")
private val handoffCacheLock = Any()

internal data class ApkHandoffTarget(
    val apkName: String,
    val apkSize: Long,
    val app: ApkIdentity,
    val certificateSha256: String,
    val apkSha256: String
)

internal data class BuildHistoryEntry(
    val target: ApkHandoffTarget,
    val modifiedAt: Long,
    val base: ApkIdentity,
    val schemes: List<String>
)

internal class ApkHandoffCacheFull : IOException("The verified APK cache is full")

/** `project` is the canonical folder returned by resolveSelectedProject. */
internal fun historyProjectPath(project: File, storage: File): String =
    project.relativeTo(storage.canonicalFile.resolve("LuaJ/Projects")).invariantSeparatorsPath

internal fun readBuildHistory(
    storage: File,
    projectPath: String,
    savedPackage: String?,
    checkActive: () -> Unit
): List<BuildHistoryEntry> {
    val root = historyRoot(storage)
    if (Files.notExists(root, NOFOLLOW_LINKS)) return emptyList()
    return Files.newDirectoryStream(root, "*.apk$BUILD_RECORD_SUFFIX").use { receipts ->
        val order = compareBy<BuildHistoryEntry> { it.modifiedAt }.thenBy { it.target.apkName }
        val entries = PriorityQueue(HISTORY_LIMIT, order)
        for (receipt in receipts) {
            checkActive()
            val entry = try {
                readHistoryEntry(receipt, projectPath, savedPackage, checkActive)
            } catch (_: IOException) {
                null // Another app can remove exports while the list is being read.
            } catch (_: IllegalArgumentException) {
                null // Ignore malformed public receipts, including broken Properties escapes.
            }
            if (entry != null) {
                entries.add(entry)
                if (entries.size > HISTORY_LIMIT) entries.poll()
            }
        }
        entries.sortedWith(order.reversed())
    }
}

private fun readHistoryEntry(
    path: Path,
    projectPath: String,
    savedPackage: String?,
    checkActive: () -> Unit
): BuildHistoryEntry? {
    val apkName = path.fileName.toString().removeSuffix(BUILD_RECORD_SUFFIX)
    if ('\\' in apkName || apkName.any(Char::isISOControl) || !Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
    val apk = path.resolveSibling(apkName)
    val attrs = Files.readAttributes(apk, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    if (!attrs.isRegularFile || attrs.size() == 0L) return null

    val record = readRecord(path, checkActive)
    if (record.getProperty("output.apk") != apkName) return null
    val app = record.identity("app") ?: return null
    val owner = record.getProperty("project.path")
    // Old exports predate project ownership. Match only their saved application package.
    if (owner?.let { it != projectPath } ?: (app.packageName != savedPackage)) return null
    val base = record.identity("base") ?: return null
    if (record.getProperty("output.apk.bytes")?.let { it.toLongOrNull() != attrs.size() } == true) return null

    val fingerprint = record.digest("signing.certificate.sha256") ?: return null
    val hash = record.digest("output.apk.sha256") ?: return null
    val schemes = record.getProperty("signing.schemes").orEmpty().split(',', limit = signingSchemes.size + 1)
    if (schemes.any { it !in signingSchemes } || schemes.size != schemes.distinct().size || schemes == listOf("V4")) {
        return null
    }
    val target = ApkHandoffTarget(apkName, attrs.size(), app, fingerprint, hash)
    return BuildHistoryEntry(target, attrs.lastModifiedTime().toMillis(), base, schemes)
}

private fun readRecord(path: Path, checkActive: () -> Unit): Properties {
    if (Files.size(path) > MAX_RECORD_BYTES) throw IOException("Build record is too large")
    val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count < 0) break
            if (output.size() + count > MAX_RECORD_BYTES) throw IOException("Build record is too large")
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    }
    return Properties().apply { bytes.inputStream().use(::load) }
}

private fun Properties.identity(prefix: String): ApkIdentity? {
    val packageName = getProperty("$prefix.packageName")?.takeIf(String::isNotBlank) ?: return null
    val versionCode = getProperty("$prefix.versionCode")?.toLongOrNull() ?: return null
    val versionName = getProperty("$prefix.versionName").orEmpty()
    if (packageName.length > MAX_HISTORY_FIELD_LENGTH || versionName.length > MAX_HISTORY_FIELD_LENGTH) return null
    return ApkIdentity(packageName, versionName.takeIf(String::isNotEmpty), versionCode)
}

private fun Properties.digest(key: String): String? = getProperty(key)?.takeIf(sha256Hex::matches)

private fun historyRoot(storage: File): Path {
    val root = storage.toPath().toRealPath().resolve("LuaJ/Builds")
    if (!Files.notExists(root, NOFOLLOW_LINKS) && (root.toRealPath() != root || !Files.isDirectory(root, NOFOLLOW_LINKS))) {
        throw IOException("The Builder output folder is unavailable")
    }
    return root
}

/** Verify a private copy, so a later edit to shared storage cannot change the install/share target. */
internal fun stageVerifiedApk(
    storage: File,
    cacheDir: File,
    entry: ApkHandoffTarget,
    maxCacheBytes: Long = HANDOFF_CACHE_BYTES,
    checkActive: () -> Unit
): File = synchronized(handoffCacheLock) {
    checkActive()
    val root = historyRoot(storage)
    val source = root.resolve(entry.apkName)
    if (source.parent != root || source.fileName.toString() != entry.apkName ||
        !Files.isRegularFile(source, NOFOLLOW_LINKS) || Files.size(source) != entry.apkSize
    ) {
        throw IOException("The exported APK was moved or changed")
    }

    val handoffs = cacheDir.resolve("history-apks").apply { Files.createDirectories(toPath()) }
    val cutoff = System.currentTimeMillis() - HANDOFF_TTL_MILLIS
    var usedBytes = 0L
    for (folder in handoffs.listFiles().orEmpty()) {
        checkActive()
        if (!folder.name.startsWith("apk-")) continue
        if (folder.lastModified() in 1 until cutoff) folder.deleteRecursively()
        usedBytes += folder.listFiles().orEmpty().sumOf(File::length)
    }
    if (entry.apkSize > maxCacheBytes - usedBytes) throw ApkHandoffCacheFull()
    val staging = Files.createTempDirectory(handoffs.toPath(), "apk-").toFile()
    val staged = staging.resolve(entry.apkName)
    try {
        val digest = hashFile(source, staged.toPath(), checkActive, expectedSize = entry.apkSize)
        if (historyRoot(storage) != root || !digest.equals(entry.apkSha256, ignoreCase = true)) {
            throw IOException("The APK digest differs from its record or the output folder changed")
        }
        checkActive()
        verifyHandoffApk(staged, entry.app, entry.certificateSha256)
        checkActive()
        staged
    } catch (error: Exception) {
        staging.deleteRecursively()
        throw error
    }
}
