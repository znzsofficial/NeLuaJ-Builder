package com.nekolaska.apk

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.nekolaska.Builder.R
import com.nekolaska.data.BuildOptions
import com.nekolaska.data.InitConfigContract
import com.nekolaska.data.ProjectInitValues
import com.nekolaska.ktx.io.InitConfigLock
import com.nekolaska.ktx.io.LuaConfigParser
import com.nekolaska.ktx.io.isLua
import com.nekolaska.utils.CompileUtil
import com.reandroid.app.AndroidManifest
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import com.reandroid.arsc.value.ValueType
import org.luaj.LuaError
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Properties

internal data class ApkIdentity(val packageName: String, val versionName: String?, val versionCode: Long)

internal data class FrozenBaseApk(
    val file: File,
    val identity: ApkIdentity,
    val sourcePath: String,
    val sourceModified: Long,
    val sha256: String,
    val tryLoopTransferAbi: Int,
    val supportsInitReturnTable: Boolean = false
)

private class UnsupportedInitReturnTableException : IOException("init.lua: Returned tables require a newer base runtime.")
private class UnsupportedInitBomException : IOException("init.lua: Source with a BOM requires a newer base runtime.")

internal class FrozenProject(
    val root: File,
    private val keepIcon: Boolean,
    private val compiledLua: File?
) {
    private val init = root.resolve("init.lua")
    val icon = root.resolve("icon.png").takeIf(File::isFile)
    val welcome = root.resolve("welcome.lua").takeIf(File::isFile)
    private val assets = root.walkTopDown().onFail { _, error -> throw error }.drop(1)
        .filter { keepIcon || it != icon }
        .map { Asset(it, it.relativeTo(root), it.isDirectory) }
        .toList()
    // LuaActivity's launcher opens exactly this path, irrespective of the chunk format.
    val hasLaunchScript = assets.any { !it.isDirectory && it.relative.invariantSeparatorsPath == "main.lua" }

    private data class Asset(val source: File, val relative: File, val isDirectory: Boolean)

    fun prepareInitConfig(
        projectName: String,
        baseTryLoopTransferAbi: Int,
        requireInitAssignments: Boolean = false
    ): ProjectInitValues {
        val document = InitConfigContract.read(InitConfigContract.readSource(init), projectName)
        val errors = document.validationErrors()
        if (errors.isNotEmpty()) throw IOException(errors.joinToString("\n"))

        // Consult the parsed structure, so comments, strings and returns in functions do not affect the gate.
        if (requireInitAssignments && LuaConfigParser.parse(document.source, emptySet()).returnedTable != null) {
            throw UnsupportedInitReturnTableException()
        }
        if (requireInitAssignments && compiledLua == null && document.source.startsWith('\uFEFF')) {
            throw UnsupportedInitBomException()
        }
        val prototype = CompileUtil.loadInit(document.source)
        CompileUtil.checkCompatibility(prototype, init.name, baseTryLoopTransferAbi)
        compiledLua?.let {
            Files.createDirectories(it.toPath())
            CompileUtil.dumpTo(prototype, it.resolve(init.name))
        }
        return document.values
    }

    fun checkFiles(checkActive: () -> Unit) {
        if (icon != null && !icon.isFile) throw IOException("The prepared project icon is missing")
        for (asset in assets) {
            checkActive()
            if (asset.isDirectory && asset.source.isDirectory) continue
            if (!asset.isDirectory && asset.source.isFile && preparedFile(asset).isFile) continue
            throw IOException("Prepared project asset is missing: ${asset.relative.invariantSeparatorsPath}")
        }
    }

    fun prepareLua(baseTryLoopTransferAbi: Int, checkActive: () -> Unit) {
        for (asset in assets) {
            checkActive()
            // The root init.lua was checked with the configuration. Modules and explicitly loaded
            // .luac files can live anywhere in the asset tree, including binary chunks named .lua.
            if (asset.isDirectory || asset.source == init) continue
            if (!asset.source.isLua && !asset.source.name.endsWith(".luac", ignoreCase = true)) continue
            val name = asset.relative.invariantSeparatorsPath
            val output = compiledFile(asset)
            try {
                // When copying as-is, check the same bytes that the ordinary runtime loader sees.
                val prototype = CompileUtil.loadScript(asset.source, name, stripBom = output != null)
                CompileUtil.checkCompatibility(prototype, name, baseTryLoopTransferAbi)
                if (output != null) {
                    Files.createDirectories(checkNotNull(output.parentFile).toPath())
                    CompileUtil.dumpTo(prototype, output)
                }
            } catch (error: LuaError) {
                throw IOException("$name: ${error.message}", error)
            } catch (error: StackOverflowError) {
                throw IOException("$name: Lua chunk is nested too deeply", error)
            }
        }
    }

    fun copyAssets(targetDir: File, checkActive: () -> Unit) {
        Files.createDirectories(targetDir.toPath())
        for (asset in assets) {
            checkActive()
            val target = targetDir.resolve(asset.relative)
            if (asset.isDirectory) {
                Files.createDirectories(target.toPath())
            } else {
                preparedFile(asset).copyTo(target, overwrite = true)
            }
        }
    }

    private fun preparedFile(asset: Asset): File = compiledFile(asset) ?: asset.source

    private fun compiledFile(asset: Asset): File? =
        if (asset.source.isLua) compiledLua?.resolve(asset.relative) else null
}

internal data class BuildPreflight(
    val base: FrozenBaseApk,
    val project: FrozenProject,
    val config: ProjectInitValues,
    val options: BuildOptions,
    val certificateSha256: String,
    val apkName: String,
    val projectPath: String? = null
) {
    val appIdentity = ApkIdentity(config.packageName, config.versionName, config.versionCode.toLong())

    fun buildRecord(verifiedSigningSchemes: List<String>) = Properties().apply {
        projectPath?.let { setProperty("project.path", it) }
        setProperty("base.packageName", base.identity.packageName)
        setProperty("base.versionName", base.identity.versionName.orEmpty())
        setProperty("base.versionCode", base.identity.versionCode.toString())
        setProperty("base.sha256", base.sha256)
        setProperty("app.packageName", appIdentity.packageName)
        setProperty("app.versionName", appIdentity.versionName.orEmpty())
        setProperty("app.versionCode", appIdentity.versionCode.toString())
        setProperty("lua.precompiled", options.compileLua.toString())
        setProperty("signing.schemes", verifiedSigningSchemes.joinToString(","))
        setProperty("signing.certificate.sha256", certificateSha256)
    }
}

internal fun prepareBuild(
    context: Context,
    workspace: File,
    projectDir: File,
    basePackage: String,
    options: BuildOptions,
    checkActive: () -> Unit,
    log: (String) -> Unit
): BuildPreflight {
    val base = freezeBaseApk(context, basePackage, workspace.resolve("base.apk"), checkActive)
    val projectRoot = workspace.resolve("project")
    val storage = Environment.getExternalStorageDirectory()
    val source = resolveSelectedProject(projectDir, storage)
    val projectPath = historyProjectPath(source, storage)
    snapshotProject(source, projectRoot, checkActive)
    val compiled = workspace.resolve("compiled-lua").takeIf { options.compileLua }
    val project = FrozenProject(projectRoot, options.keepIcon, compiled)
    checkActive()
    if (!project.hasLaunchScript) throw IOException(context.getString(R.string.build_error_main_lua_missing))
    val luaCheckMessage = if (options.compileLua) R.string.build_check_lua else R.string.build_check_lua_as_is
    log(context.getString(luaCheckMessage))
    val config = try {
        project.prepareInitConfig(
            source.name, base.tryLoopTransferAbi, requireInitAssignments = !base.supportsInitReturnTable
        )
    } catch (error: Exception) {
        val message = when (error) {
            is UnsupportedInitReturnTableException -> context.getString(R.string.build_error_init_return_table)
            is UnsupportedInitBomException -> context.getString(R.string.build_error_init_bom)
            else -> error.message ?: error.toString()
        }
        val location = context.getString(R.string.config_open_in_ide, source.resolve("init.lua").absolutePath)
        throw IOException("$message\n\n$location", error)
    }
    signingSchemeProblem(context, options, config.minSDK, config.targetSDK)?.let { throw IOException(it) }
    val apkName = createApkName(config.appName, config.versionName, config.packageName, config.versionCode)
    project.prepareLua(base.tryLoopTransferAbi, checkActive)
    checkActive()
    return BuildPreflight(base, project, config, options, MySigner(context).certificateSha256(), apkName, projectPath)
}

internal fun signingSchemeProblem(
    context: Context, options: BuildOptions, minSdk: Int? = null, targetSdk: Int? = null
): String? {
    return when {
        options.v4 && !options.v2 && !options.v3 -> context.getString(R.string.build_error_v4_needs_apk_signature)
        !options.v1 && !options.v2 && !options.v3 -> context.getString(R.string.build_error_no_signature)
        minSdk != null && !options.v1 && (minSdk < 24 || (!options.v2 && minSdk < 28)) ->
            context.getString(R.string.build_error_signature_min_sdk, minSdk)
        targetSdk != null && targetSdk >= 30 && !options.v2 && !options.v3 ->
            context.getString(R.string.build_error_signature_target_sdk, targetSdk)
        else -> null
    }
}

private data class InstalledBase(
    val path: Path,
    val identity: ApkIdentity,
    val lastUpdateTime: Long,
    val size: Long,
    val modified: FileTime,
    val fileKey: Any?
)

private fun freezeBaseApk(
    context: Context,
    packageName: String,
    target: File,
    checkActive: () -> Unit
): FrozenBaseApk {
    val base = readInstalledBase(context, packageName)
    val digest = hashFile(base.path, target.toPath(), checkActive)
    if (base != readInstalledBase(context, packageName) || target.length() != base.size) {
        throw IOException(context.getString(R.string.build_error_base_changed, packageName))
    }
    if (manifestRequiresSplits(readBuildManifest(target))) {
        throw IOException(context.getString(R.string.build_error_base_split, packageName))
    }
    val archive = context.packageManager.readBaseArchive(target)
    if (archive == null || archive.identity() != base.identity) {
        throw IOException(context.getString(R.string.build_error_base_changed, packageName))
    }
    if (!archive.splitNames.isNullOrEmpty()) {
        throw IOException(context.getString(R.string.build_error_base_split, packageName))
    }
    val metadata = archive.applicationInfo?.metaData
    val abi = metadata?.getInt("com.nekolaska.luajpp.try_loop_transfer") ?: 0
    val supportsInitReturnTable = metadata?.getInt("com.nekolaska.luajpp.init_return_table") == 1
    return FrozenBaseApk(
        target, base.identity, base.path.toString(), base.modified.toMillis(), digest, abi, supportsInitReturnTable
    )
}

internal fun manifestRequiresSplits(manifest: AndroidManifestBlock): Boolean {
    val root = manifest.documentElement
    val splitRequired = sequenceOf(root, manifest.applicationElement).any { element ->
        val attribute = element?.searchAttributeByResourceId(AndroidManifest.ID_isSplitRequired)
        when (attribute?.valueType) {
            ValueType.BOOLEAN, ValueType.DEC, ValueType.HEX -> attribute.data != 0
            else -> false
        }
    }
    return manifest.isSplit || splitRequired ||
        root?.elements?.asSequence()?.any { it.name == "uses-split" && it.uri.isNullOrEmpty() } == true
}

@Suppress("DEPRECATION")
private fun readInstalledBase(context: Context, packageName: String): InstalledBase {
    val info = try {
        context.packageManager.getPackageInfo(packageName, 0)
    } catch (error: PackageManager.NameNotFoundException) {
        throw IOException(context.getString(R.string.build_error_base_missing, packageName), error)
    }
    val app = info.applicationInfo
    if (!info.splitNames.isNullOrEmpty() || !app?.splitSourceDirs.isNullOrEmpty()) {
        throw IOException(context.getString(R.string.build_error_base_split, packageName))
    }
    val source = app?.sourceDir?.let(::File)?.canonicalFile
    if (source == null || !source.isFile || !source.canRead()) {
        throw IOException(context.getString(R.string.build_error_base_source, packageName))
    }
    val path = source.toPath()
    val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    return InstalledBase(
        path, info.identity(), info.lastUpdateTime, attributes.size(), attributes.lastModifiedTime(), attributes.fileKey()
    )
}

@Suppress("DEPRECATION")
internal fun PackageInfo.identity() = ApkIdentity(
    packageName,
    versionName,
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else versionCode.toLong()
)

@Suppress("DEPRECATION")
private fun PackageManager.readBaseArchive(apk: File): PackageInfo? {
    val flags = PackageManager.GET_META_DATA
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getPackageArchiveInfo(apk.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
    } else {
        getPackageArchiveInfo(apk.absolutePath, flags)
    }
}

/** Anchor the selection to the external-storage root, never to an updated project symlink. */
internal fun resolveSelectedProject(projectDir: File, externalStorage: File): File {
    val storagePath = externalStorage.absoluteFile.toPath().normalize()
    val projectsPath = storagePath.resolve("LuaJ").resolve("Projects")
    val realProjectsPath = storagePath.toRealPath().resolve("LuaJ").resolve("Projects")
    val selectedPath = projectDir.absoluteFile.toPath().normalize()
    val pinnedPath = when {
        selectedPath.startsWith(realProjectsPath) -> selectedPath
        selectedPath.startsWith(projectsPath) -> realProjectsPath.resolve(projectsPath.relativize(selectedPath))
        else -> throw IOException("Project is outside LuaJ/Projects: $selectedPath")
    }
    if (pinnedPath == realProjectsPath || pinnedPath.toRealPath() != pinnedPath) {
        throw IOException("Project directory changed or is outside LuaJ/Projects: $selectedPath")
    }
    return pinnedPath.toFile()
}

internal fun snapshotProject(source: File, target: File, checkActive: () -> Unit = {}) {
    val sourcePath = source.toPath()
    requireUnredirected(sourcePath)
    val copied = readProjectTree(sourcePath, target.toPath(), checkActive)
    // Content comparison also catches same-size edits with coarse external-storage timestamps.
    if (copied != readProjectTree(sourcePath, null, checkActive)) {
        throw IOException("Project files changed while preparing the build. Review the inputs again.")
    }
    requireUnredirected(sourcePath)
}

private fun readProjectTree(source: Path, target: Path?, checkActive: () -> Unit): Map<Path, String?> {
    val contents = mutableMapOf<Path, String?>()
    Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkActive()
            requireUnredirected(dir)
            val relative = source.relativize(dir)
            target?.let { Files.createDirectory(it.resolve(relative)) }
            contents[relative] = null
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkActive()
            // Independent projects inside the tree can have their own init lock. Never open it.
            if (file.fileName.toString() == InitConfigLock.FILE_NAME) return FileVisitResult.CONTINUE
            val relative = source.relativize(file)
            if (!attrs.isRegularFile) throw IOException("Unsupported project file: $relative")
            requireUnredirected(file.parent)
            contents[relative] = hashFile(file, target?.resolve(relative), checkActive)
            return FileVisitResult.CONTINUE
        }
    })
    return contents
}

private fun requireUnredirected(path: Path) {
    if (path.toRealPath() != path) throw IOException("Project path changed while preparing the build: $path")
}

internal fun sha256(file: File, checkActive: () -> Unit): String = hashFile(file.toPath(), null, checkActive)

internal fun hashFile(source: Path, target: Path?, checkActive: () -> Unit, expectedSize: Long? = null): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(source, NOFOLLOW_LINKS).use { input ->
        target?.let { Files.newOutputStream(it, CREATE_NEW) }.use { output ->
            val buffer = ByteArray(64 * 1024)
            var remaining = expectedSize
            while (true) {
                checkActive()
                val length = input.read(buffer)
                if (length < 0) break
                if (remaining != null) {
                    remaining -= length
                    if (remaining < 0) throw IOException("File grew while copying: $source")
                }
                digest.update(buffer, 0, length)
                output?.write(buffer, 0, length)
            }
            if (remaining != null && remaining != 0L) throw IOException("File shrank while copying: $source")
        }
    }
    return digest.digest().hexString()
}

internal fun ByteArray.hexString(): String = buildString(size * 2) {
    val hex = "0123456789abcdef"
    for (byte in this@hexString) {
        val value = byte.toInt() and 0xff
        append(hex[value ushr 4])
        append(hex[value and 0x0f])
    }
}
