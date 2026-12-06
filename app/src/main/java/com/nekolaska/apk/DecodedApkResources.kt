package com.nekolaska.apk

import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.arsc.coder.XmlSanitizer
import com.reandroid.json.JSONObject
import org.w3c.dom.Element
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** Resource edits belong to the decoded package matching the base application. */
internal class DecodedApkResources private constructor(
    private val packageFile: File,
    private val metadata: JSONObject,
    private val basePackage: String
) {
    val directory: File = checkNotNull(packageFile.parentFile).resolve("res")

    fun renamePackage(packageName: String) {
        if (packageName == basePackage) return
        metadata.put("package_name", packageName)
        packageFile.bufferedWriter(Charsets.UTF_8).use { output ->
            metadata.write(output, 2, 0)
            output.newLine()
        }
    }

    fun replaceLabel(reference: String?, label: String): Boolean {
        val name = localStringName(reference, basePackage) ?: return false
        if (hasStringAlias(name)) return false

        val defaultStrings = directory.resolve("values/strings.xml")
        if (!defaultStrings.isFile || !replaceBuildString(defaultStrings, name, label)) return false

        for (folder in resourceFolders(directory, "values")) {
            val strings = folder.resolve("strings.xml")
            if (strings != defaultStrings && strings.isFile) replaceBuildString(strings, name, label)
        }
        return true
    }

    // An authority is read during package parsing, so it needs an unqualified, fixed value.
    fun fixedString(reference: String): String {
        val name = localStringName(reference, basePackage)
            ?: throw IOException("Expected a local @string resource")
        val definitions = valueEntries().filter { (_, entry) ->
            entry.getAttribute("name") == name &&
                (entry.tagName == "string" || (entry.tagName == "item" && entry.getAttribute("type") == "string"))
        }.toList()
        val default = definitions.singleOrNull()?.takeIf { (file, _) -> file.parentFile?.name == "values" }
            ?: throw IOException("Expected one unqualified value and no qualified variants for $reference")
        val entry = default.second
        val text = XmlSanitizer.unQuoteWhitespace(entry.textContent)
        if (entry.getElementsByTagName("*").length != 0 || !AUTHORITY_LITERAL.matches(text) ||
            text.none { it.isLetterOrDigit() }
        ) {
            throw IOException("Expected a literal authority list for $reference")
        }
        return text
    }

    private fun hasStringAlias(name: String): Boolean = valueEntries().any { (_, entry) ->
        localStringName(entry.textContent.trim(), basePackage) == name
    }

    private fun valueEntries(): Sequence<Pair<File, Element>> = sequence {
        for (folder in resourceFolders(directory, "values")) {
            val files = folder.listFiles() ?: throw IOException("Cannot list decoded values: ${folder.absolutePath}")
            for (file in files.filter { it.isFile && it.extension == "xml" && it.name != "public.xml" }) {
                val root = readBuildXml(file).documentElement
                if (root.tagName != "resources") throw IOException("Invalid values file: ${file.name}")
                val entries = root.childNodes
                for (index in 0 until entries.length) {
                    val entry = entries.item(index) as? Element ?: continue
                    yield(file to entry)
                }
            }
        }
    }

    fun replaceIcon(projectIcon: File, icon: String?, roundIcon: String?) {
        val legacyIcon = ResourceName("drawable", "icon")
        val launcherResources = listOfNotNull(icon, roundIcon).map { reference ->
            localResource(reference, basePackage)?.takeIf { it.type == "drawable" || it.type == "mipmap" }
                ?: throw IOException("The base APK launcher icon is not an app drawable or mipmap: $reference")
        }.ifEmpty { listOf(legacyIcon) }.distinct()

        val targets = linkedSetOf<File>()
        for (resource in launcherResources) {
            val slots = pngSlots(resource)
            if (slots.isEmpty()) {
                throw IOException("The base APK has no PNG slot for @${resource.type}/${resource.name}")
            }
            targets.addAll(slots)
        }
        // The bundled launch screen and Lua runtime can also reference @drawable/icon.
        targets.addAll(pngSlots(legacyIcon))
        for (file in targets) projectIcon.copyTo(file, overwrite = true)
    }

    private fun pngSlots(resource: ResourceName): List<File> = resourceFolders(directory, resource.type)
        .map { it.resolve("${resource.name}.png") }
        .filter(File::isFile)

    private data class ResourceName(val type: String, val name: String)

    companion object {
        private val RESOURCE_REFERENCE = Regex("""@(?:\*?([\w.]+):)?([a-z]+)/([a-zA-Z0-9_.]+)""")
        private val AUTHORITY_LITERAL = Regex("""[A-Za-z0-9_.; \-]+""")

        fun localStringName(reference: String?, basePackage: String): String? =
            localResource(reference, basePackage)?.takeIf { it.type == "string" }?.name

        private fun localResource(reference: String?, basePackage: String): ResourceName? {
            val match = RESOURCE_REFERENCE.matchEntire(reference.orEmpty()) ?: return null
            val (owner, type, name) = match.destructured
            return if (owner.isEmpty() || owner == basePackage) ResourceName(type, name) else null
        }

        fun open(decodedRoot: File, basePackage: String): DecodedApkResources {
            val packages = decodedRoot.resolve("resources").listFiles().orEmpty()
            val matching = packages.asSequence()
                .map { it.resolve("package.json") }
                .filter(File::isFile)
                .map { file -> file to JSONObject(file.readText(Charsets.UTF_8)) }
                .filter { (_, metadata) -> metadata.optString("package_name") == basePackage }
                .toList()
            val (file, metadata) = matching.singleOrNull()
                ?: throw IOException("APKEditor did not decode a unique resource package for $basePackage")
            return DecodedApkResources(file, metadata, basePackage)
        }
    }
}

internal fun readBuiltResourceTable(apk: File): TableBlock? = ZipFile(apk).use { zip ->
    val entry = zip.getEntry(TableBlock.FILE_NAME) ?: return@use null
    zip.getInputStream(entry).use { TableBlock.load(it) }
}

/** APKEditor puts each resource type and its qualified variants under the package's res/. */
internal fun resourceFolders(directory: File, type: String): List<File> = directory.listFiles().orEmpty()
    .filter { it.isDirectory && (it.name == type || it.name.startsWith("$type-")) }
