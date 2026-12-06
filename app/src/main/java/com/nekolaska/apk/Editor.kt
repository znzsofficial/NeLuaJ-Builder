package com.nekolaska.apk

import android.content.Context
import com.nekolaska.data.BuildOptions
import com.nekolaska.ktx.io.mkdirsIfNotExists
import com.reandroid.apkeditor.compile.Builder
import com.reandroid.apkeditor.decompile.Decompiler2
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.util.Properties

fun interface LogCallback {
    operator fun invoke(msg: String)
}

class Editor(cacheRoot: File, workspace: File, val logCallback: LogCallback) {
    constructor(context: Context, workspace: File, logCallback: LogCallback) :
        this(context.cacheDir, workspace, logCallback)

    val cacheDir = workspace.resolve("decoded").mkdirsIfNotExists()

    /** 反编译缓存目录，用于跳过重复反编译 */
    private val decompileCache = BuildWorkspace.decompileCache(cacheRoot)
    private val decompileCacheMarker = BuildWorkspace.decompileCacheMarker(cacheRoot)

    internal fun decode(preflight: BuildPreflight, checkActive: () -> Unit): ManifestExpectation {
        val (base, project, config, options) = preflight
        project.checkFiles(checkActive)
        val apkFile = base.file
        if (!apkFile.isFile) {
            throw IOException("Base APK does not exist: ${apkFile.absolutePath}")
        }
        val cacheKey = decompileCacheKey(base, options)
        if (restoreDecompileCache(cacheKey, checkActive)) {
            logCallback("Restored from decompile cache.")
        } else {
            clearDecodedDirectory(cacheDir)
            logCallback("Decompiling base APK...")
            val args = mutableListOf("-i", apkFile.absolutePath, "-o", cacheDir.absolutePath, "-f")
            if (!options.deDex) args.add("-dex")
            else {
                if (options.skipSmaliComment) {
                    args.add("-comment-level")
                    args.add("off")
                }
                if (options.skipDexDebug) args.add("-no-dex-debug")
            }
            // load-dex 0 强制逐个解码 dex，避免 SmaliDecompiler 一次性加载全部 dex 导致 OOM
            args.add("-load-dex")
            args.add("0")
            Decompiler2.execute(logCallback, *args.toTypedArray())

            checkActive()
            clearAssets(cacheDir, keepDexOpt = true)
            logCallback("Caching decompiled result...")
            saveDecompileCache(cacheKey, checkActive)
        }

        checkActive()
        logCallback("Applying project manifest and resources...")
        val resources = DecodedApkResources.open(cacheDir, base.identity.packageName)
        val manifest = patchBuildManifest(
            cacheDir.resolve("AndroidManifest.xml"), preflight, resources
        ) { icon, roundIcon ->
            project.icon?.let { resources.replaceIcon(it, icon, roundIcon) }
        }
        resources.renamePackage(config.packageName)

        logCallback("Clearing assets...")
        clearAssets(cacheDir, keepDexOpt = options.keepOpt)

        logCallback("Copying project assets...")
        project.copyAssets(cacheDir.resolve("root/assets"), checkActive)

        if (project.welcome != null) {
            logCallback("Generating welcome screen...")
            WelcomeXml.apply(project.root, resources.directory)
        }
        return manifest
    }

    fun build(apkOutputPath: String, skipSmaliCache: Boolean = false) {
        logCallback("Building APK...")
        val args = mutableListOf("-i", cacheDir.absolutePath, "-o", apkOutputPath, "-f")
        if (skipSmaliCache) args.add("-no-cache")
        Builder.execute(logCallback, *args.toTypedArray())
    }

    private fun clearAssets(decodedRoot: File, keepDexOpt: Boolean) {
        val folder = decodedRoot.resolve("root/assets")
        if (!folder.exists()) return
        val assets = folder.listFiles() ?: throw IOException("Cannot read decoded assets: ${folder.absolutePath}")
        for (file in assets) {
            if (keepDexOpt && file.name == "dexopt") continue
            if (!file.deleteRecursively()) throw IOException("Cannot remove decoded asset: ${file.absolutePath}")
        }
    }

    private fun decompileCacheKey(base: FrozenBaseApk, options: BuildOptions): Map<String, String> = buildMap {
        put("format", "1")
        put("base.path", base.sourcePath)
        put("base.size", base.file.length().toString())
        put("base.sha256", base.sha256)
        put("deDex", options.deDex.toString())
        if (options.deDex) put("smali", "${options.skipSmaliComment},${options.skipDexDebug}")
    }

    private fun restoreDecompileCache(key: Map<String, String>, checkActive: () -> Unit): Boolean {
        val marker = try {
            Properties().apply { decompileCacheMarker.inputStream().use(::load) }
        } catch (_: IOException) {
            return false
        } catch (_: IllegalArgumentException) {
            return false
        }
        // Markers without an inventory (including the legacy format) cannot prove a complete restore.
        if (key.any { (name, value) -> marker.getProperty(name) != value }) return false
        return try {
            clearDecodedDirectory(cacheDir)
            val entries = readDecodedTree(decompileCache, cacheDir, checkActive)
            marker == cacheMarker(key, entries) && entries == readDecodedTree(cacheDir, null, checkActive)
        } catch (_: IOException) {
            false // Android can remove cache files between reading the marker and copying the tree.
        }
    }

    private fun saveDecompileCache(key: Map<String, String>, checkActive: () -> Unit) {
        Files.deleteIfExists(decompileCacheMarker.toPath())
        clearDecodedDirectory(decompileCache)
        val pendingMarker = cacheDir.resolveSibling(decompileCacheMarker.name)
        try {
            val entries = readDecodedTree(cacheDir, decompileCache, checkActive)
            if (entries != readDecodedTree(decompileCache, null, checkActive)) {
                throw IOException("Decompile cache changed while it was being saved")
            }
            checkActive()
            pendingMarker.outputStream().use { output ->
                cacheMarker(key, entries).store(output, "Decoded APK cache")
            }
            Files.move(pendingMarker.toPath(), decompileCacheMarker.toPath(), ATOMIC_MOVE)
        } catch (error: Exception) {
            pendingMarker.delete()
            decompileCache.deleteRecursively()
            throw error
        }
    }

    private fun cacheMarker(key: Map<String, String>, entries: Map<String, String>) = Properties().apply {
        for ((name, value) in key) setProperty(name, value)
        // A truncated marker must not validate a cache pruned by the same number of entries.
        setProperty("entry.count", entries.size.toString())
        for ((path, info) in entries) setProperty("entry/$path", info)
    }

    private fun readDecodedTree(source: File, copyTo: File?, checkActive: () -> Unit): Map<String, String> {
        val sourcePath = source.toPath()
        val targetPath = copyTo?.toPath()
        val entries = mutableMapOf<String, String>()
        Files.walkFileTree(sourcePath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkActive()
                val relative = sourcePath.relativize(dir)
                targetPath?.let { Files.createDirectory(it.resolve(relative)) }
                entries[relative.toString()] = "directory"
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkActive()
                val relative = sourcePath.relativize(file)
                if (!attrs.isRegularFile) throw IOException("Unsupported decoded entry: $relative")
                targetPath?.let { Files.copy(file, it.resolve(relative), NOFOLLOW_LINKS) }
                entries[relative.toString()] = "file:${attrs.size()}"
                return FileVisitResult.CONTINUE
            }
        })
        if (entries["AndroidManifest.xml"]?.startsWith("file:") != true) {
            throw IOException("Decoded APK has no manifest")
        }
        return entries
    }

    private fun clearDecodedDirectory(directory: File) {
        if (directory.exists() && !directory.deleteRecursively()) {
            throw IOException("Cannot clear decoded directory: ${directory.absolutePath}")
        }
    }
}
