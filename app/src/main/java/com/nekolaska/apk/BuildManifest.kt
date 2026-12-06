package com.nekolaska.apk

import com.nekolaska.data.PLATFORM_PERMISSION_PREFIX
import com.nekolaska.data.manifestPermissionName
import com.reandroid.app.AndroidManifest
import com.reandroid.arsc.chunk.xml.ResXmlElement
import com.reandroid.arsc.coder.XmlSanitizer
import com.reandroid.arsc.value.ValueType
import org.w3c.dom.Element
import java.io.File
import java.io.IOException
import javax.xml.XMLConstants

private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
private const val VERSION_CODE_MAJOR_ID = 0x01010576
private const val STARTUP_AUTHORITY_PREFIX = "startup."

private val permissionRequests = setOf("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m")
private val launcherKinds = setOf("activity", "activity-alias")
private val launcherCategories = setOf("android.intent.category.LAUNCHER", "android.intent.category.LEANBACK_LAUNCHER")
private val componentClassFields = mapOf(
    "activity" to listOf("name", "parentActivityName"),
    "activity-alias" to listOf("name", "targetActivity", "parentActivityName"),
    "service" to listOf("name"),
    "receiver" to listOf("name"),
    "provider" to listOf("name")
)
private val applicationClassFields = listOf("name", "backupAgent", "manageSpaceActivity", "appComponentFactory")

internal data class ManifestExpectation(
    val identity: ApkIdentity,
    val minSdk: Int,
    val targetSdk: Int,
    val debuggable: Boolean,
    val services: Set<String>,
    val standardPermissions: Set<String>,
    val customPermissions: Set<String>,
    val providers: Set<ManifestProviderAuthorities>,
    val appLabel: String,
    val launcherLabels: Set<ManifestLauncher>
)

internal data class ManifestProviderAuthorities(val className: String, val authorities: Set<String>)
internal data class ManifestLauncher(val kind: String, val className: String)

internal fun patchBuildManifest(
    file: File,
    preflight: BuildPreflight,
    resources: DecodedApkResources? = null,
    applyIcon: (icon: String?, roundIcon: String?) -> Unit
): ManifestExpectation {
    val document = readBuildXml(file)
    val manifest = document.documentElement?.takeIf { it.tagName == "manifest" && it.namespaceURI == null }
        ?: throw IOException("Decoded APK has no manifest root")
    val originalPackage = manifest.getAttribute("package").takeIf(String::isNotBlank)
        ?: throw IOException("Decoded manifest has no package name")
    val basePackage = preflight.base.identity.packageName
    if (originalPackage != basePackage) {
        throw IOException("Decoded manifest package differs from the prepared base. Expected $basePackage; found $originalPackage.")
    }
    val children = manifest.childElements().toList()
    val application = children.firstOrNull { it.tagName == "application" }
        ?: throw IOException("Decoded manifest has no application")

    val config = preflight.config
    val options = preflight.options
    val identity = preflight.appIdentity
    val newPackage = identity.packageName
    val minSdk = config.minSDK
    val targetSdk = config.targetSDK
    val debuggable = config.debuggable
    val appName = config.appName
    manifest.setAttribute("package", newPackage)
    manifest.setAndroidAttribute("versionCode", identity.versionCode.toString())
    // Escape text that APKEditor's value encoder would otherwise interpret as a typed value.
    manifest.setAndroidAttribute("versionName", XmlSanitizer.escapeDecodedValue(checkNotNull(identity.versionName)))
    manifest.removeAttributeNS(ANDROID_NAMESPACE, "versionCodeMajor")
    val sdk = children.filter { it.tagName == "uses-sdk" }.ifEmpty {
        listOf(document.createElement("uses-sdk").also { manifest.insertBefore(it, application) })
    }
    for (element in sdk) {
        element.setAndroidAttribute("minSdkVersion", minSdk.toString())
        element.setAndroidAttribute("targetSdkVersion", targetSdk.toString())
    }
    application.setAndroidAttribute("debuggable", debuggable.toString())

    val removedServices = setOfNotNull(
        "com.androlua.LuaService".takeUnless { options.keepLuaService },
        "com.androlua.LuaAccessibilityService".takeUnless { options.keepAService },
        "com.androlua.LuaWallpaperService".takeUnless { options.keepWService },
        "com.androlua.LuaNotificationListenerService".takeUnless { options.keepNotificationService }
    )
    for (service in application.childElements().filter { it.tagName == "service" }.toList()) {
        val name = service.androidAttribute("name")?.resolveClassName(originalPackage)
        if (name in removedServices) application.removeChild(service)
    }
    val components = application.childElements().filter { it.tagName in componentClassFields }.toList()

    if (originalPackage != newPackage) {
        application.qualifyClassFields(originalPackage, applicationClassFields)
        // Zygote preload names use ComponentName's leading-dot-only resolution.
        val preload = application.getAttributeNodeNS(ANDROID_NAMESPACE, "zygotePreloadName")
        if (preload?.value?.startsWith('.') == true) preload.value = originalPackage + preload.value
        for (element in components) {
            element.qualifyClassFields(originalPackage, componentClassFields.getValue(element.tagName))
        }
        for (element in children.filter { it.tagName == "instrumentation" }) {
            element.qualifyClassFields(originalPackage, listOf("name"))
        }
        // A process's optional android:name is its Application subclass. android:process is its identifier.
        for (processes in application.childElements().filter { it.tagName == "processes" }) {
            for (process in processes.childElements().filter { it.tagName == "process" }) {
                process.qualifyClassFields(originalPackage, listOf("name"))
            }
        }
        remapCustomPermissions(children, application, components, originalPackage, newPackage)
    }

    // Replace inherited platform requests while retaining the base's custom requests and their SDK limits.
    val permissions = config.userPermission.mapTo(linkedSetOf()) { name ->
        requireNotNull(manifestPermissionName(name)) { "Invalid init.lua user_permission: $name" }
    }
    val inheritedCustom = mutableSetOf<String>()
    for (element in children.filter { it.tagName in permissionRequests }) {
        val name = element.androidAttribute("name") ?: continue
        if (name.startsWith(PLATFORM_PERMISSION_PREFIX)) {
            manifest.removeChild(element)
        } else {
            inheritedCustom.add(name)
        }
    }
    for (permission in permissions - inheritedCustom) {
        val element = document.createElement("uses-permission")
        manifest.insertBefore(element, application)
        element.setAndroidAttribute("name", permission)
    }

    val services = components.asSequence().filter { it.tagName == "service" }
        .mapNotNull { it.androidAttribute("name")?.resolveClassName(newPackage) }.toSet()

    val launchers = components.filterTo(mutableSetOf()) {
        (it.tagName == "activity-alias" || it.hasAttributeNS(ANDROID_NAMESPACE, "label")) && it.isLauncher()
    }
    val providers = remapAuthorities(components, originalPackage, newPackage, resources)
    applyIcon(application.androidAttribute("icon"), application.androidAttribute("roundIcon"))
    // The label resource can also be used by layouts or code. Leave its definitions intact.
    val literalLabel = XmlSanitizer.escapeDecodedValue(appName)
    application.setAndroidAttribute("label", literalLabel)
    val launcherLabels = launchers.mapNotNullTo(mutableSetOf()) { launcher ->
        launcher.setAndroidAttribute("label", literalLabel)
        launcher.androidAttribute("name")?.resolveClassName(newPackage)?.let { ManifestLauncher(launcher.tagName, it) }
    }
    if (originalPackage != newPackage) {
        // Keep other labels pointing to the same resources after their owning package is renamed.
        manifest.descendantElements().filter { it != application && it !in launchers }
            .forEach { it.unqualifyLocalResource("label", basePackage) }
    }
    application.unqualifyLocalResource("icon", basePackage)
    application.unqualifyLocalResource("roundIcon", basePackage)
    manifest.normalizeAndroidAttributePrefixes()
    writeBuildXml(document, file)
    val standardPermissions = permissions.filterTo(linkedSetOf()) { it.startsWith(PLATFORM_PERMISSION_PREFIX) }
    return ManifestExpectation(
        identity, minSdk, targetSdk, debuggable, services, standardPermissions,
        inheritedCustom + (permissions - standardPermissions), providers, appName, launcherLabels
    )
}

private fun Element.isLauncher(): Boolean = tagName in launcherKinds &&
    childElements().filter { it.tagName == "intent-filter" }.any { filter ->
        val entries = filter.childElements()
        entries.any { it.tagName == "action" && it.androidAttribute("name") == "android.intent.action.MAIN" } &&
            entries.any { it.tagName == "category" && it.androidAttribute("name") in launcherCategories }
    }

private fun remapCustomPermissions(
    manifestChildren: List<Element>,
    application: Element,
    components: List<Element>,
    originalPackage: String,
    newPackage: String
) {
    val declaredPermissions = mutableSetOf<String>()
    val declaredGroups = mutableSetOf<String>()
    val declaredTrees = mutableSetOf<String>()
    for (element in manifestChildren) {
        val declarations = when (element.tagName) {
            "permission" -> declaredPermissions
            "permission-group" -> declaredGroups
            "permission-tree" -> declaredTrees
            else -> continue
        }
        val name = element.getAttributeNodeNS(ANDROID_NAMESPACE, "name") ?: continue
        val value = name.value
        if (!value.startsWith(PLATFORM_PERMISSION_PREFIX) && value.isPackageScoped(originalPackage)) {
            declarations.add(value)
            name.value = newPackage + value.removePrefix(originalPackage)
        }
    }

    // An external request or component permission can share the old package's prefix.
    // Ownership comes from a declaration in this manifest, including a dynamic permission tree.
    fun remapPermission(element: Element, attribute: String) {
        val permission = element.getAttributeNodeNS(ANDROID_NAMESPACE, attribute) ?: return
        val value = permission.value
        if (value in declaredPermissions || declaredTrees.any { value.startsWith("$it.") }) {
            permission.value = newPackage + value.removePrefix(originalPackage)
        }
    }

    for (element in manifestChildren) {
        when (element.tagName) {
            in permissionRequests -> remapPermission(element, "name")
            "permission" -> {
                val group = element.getAttributeNodeNS(ANDROID_NAMESPACE, "permissionGroup") ?: continue
                if (group.value in declaredGroups) {
                    group.value = newPackage + group.value.removePrefix(originalPackage)
                }
            }
        }
    }
    remapPermission(application, "permission")
    for (component in components) {
        remapPermission(component, "permission")
        if (component.tagName == "provider") {
            remapPermission(component, "readPermission")
            remapPermission(component, "writePermission")
            for (path in component.childElements().filter { it.tagName == "path-permission" }) {
                remapPermission(path, "permission")
                remapPermission(path, "readPermission")
                remapPermission(path, "writePermission")
            }
        }
    }
}

private fun remapAuthorities(
    components: List<Element>,
    originalPackage: String,
    newPackage: String,
    resources: DecodedApkResources?
) = buildSet {
    for (provider in components.filter { it.tagName == "provider" }) {
        val authorities = provider.getAttributeNodeNS(ANDROID_NAMESPACE, "authorities") ?: continue
        val reference = authorities.value.trim().takeIf { it.startsWith('@') || it.startsWith('?') }
        val value = if (reference == null) authorities.value else {
            try {
                resources?.fixedString(reference) ?: throw IOException("No decoded resource package is available")
            } catch (error: IOException) {
                throw IOException("Provider ${provider.androidAttribute("name")} authorities $reference: ${error.message}", error)
            }
        }
        val entries = value.split(';')
        val packageStarts = entries.map { it.authorityPackageStart(originalPackage) }
        val packageScoped = packageStarts.any { it >= 0 }
        if (reference == null && !packageScoped) continue
        val remapped = if (packageScoped && originalPackage != newPackage) {
            entries.mapIndexed { index, authority ->
                val start = packageStarts[index]
                if (start < 0) authority else authority.replaceRange(start, start + originalPackage.length, newPackage)
            }.joinToString(";")
        } else value
        if (remapped != value) {
            authorities.value = XmlSanitizer.escapeDecodedValue(remapped)
        } else if (reference != null && originalPackage != newPackage) {
            provider.unqualifyLocalResource("authorities", originalPackage)
        }
        val name = provider.androidAttribute("name")?.resolveClassName(newPackage)
            ?: throw IOException("Cannot identify the provider with authorities ${authorities.value}")
        add(ManifestProviderAuthorities(name, remapped.authorityNames()))
    }
}

private fun String.authorityPackageStart(packageName: String): Int {
    val authority = trim()
    val offset = when {
        authority.isPackageScoped(packageName) -> 0
        // Some startup providers prefix the application ID. Other prefixes can denote third-party ownership.
        authority.startsWith(STARTUP_AUTHORITY_PREFIX) &&
            authority.substring(STARTUP_AUTHORITY_PREFIX.length).isPackageScoped(packageName) -> STARTUP_AUTHORITY_PREFIX.length
        else -> return -1
    }
    return indexOf(authority) + offset
}

internal fun verifyBuiltManifest(apk: File, expected: ManifestExpectation) {
    val manifest = readBuildManifest(apk)
    val root = manifest.documentElement?.takeIf { it.name == "manifest" && it.uri.isNullOrEmpty() }
        ?: throw IOException("Rebuilt APK has no manifest root")
    val packageName = root.searchAttribute(null, "package")?.valueAsString
        ?: throw IOException("Rebuilt APK has no package name")
    val versionCode = root.integerAttribute(AndroidManifest.ID_versionCode)
        ?: throw IOException("Rebuilt APK has no version code")
    val versionMajor = root.integerAttribute(VERSION_CODE_MAJOR_ID)
    if (versionMajor == null && root.hasAttribute(VERSION_CODE_MAJOR_ID)) {
        throw IOException("Rebuilt APK has an invalid versionCodeMajor")
    }
    val longVersion = ((versionMajor ?: 0).toLong() shl 32) or (versionCode.toLong() and 0xffffffffL)
    val actual = ApkIdentity(packageName, manifest.versionName, longVersion)
    if (actual != expected.identity) {
        throw IOException("Rebuilt APK package or version differs. Expected ${expected.identity}; found $actual.")
    }

    val sdkElements = root.childElements().filter { it.name == "uses-sdk" }.toList()
    val sdkMatches = sdkElements.isNotEmpty() && sdkElements.all {
        it.integerAttribute(AndroidManifest.ID_minSdkVersion) == expected.minSdk &&
            it.integerAttribute(AndroidManifest.ID_targetSdkVersion) == expected.targetSdk
    }
    if (!sdkMatches) {
        throw IOException("Rebuilt APK does not declare minSdk ${expected.minSdk} and targetSdk ${expected.targetSdk}")
    }
    val application = root.childElements().firstOrNull { it.name == "application" }
        ?: throw IOException("Rebuilt manifest has no application")
    val debugAttribute = application.searchAttributeByResourceId(AndroidManifest.ID_debuggable)
    val debuggable = when (debugAttribute?.valueType) {
        null, ValueType.NULL -> false
        ValueType.BOOLEAN, ValueType.DEC, ValueType.HEX -> debugAttribute.data != 0
        else -> null
    }
    if (debuggable != expected.debuggable) {
        throw IOException("Rebuilt APK does not declare debuggable=${expected.debuggable}")
    }

    val services = application.childElements().filter { it.name == "service" }
        .mapNotNull { it.componentName(packageName) }.toSet()
    if (services != expected.services) {
        throw IOException(
            "Rebuilt APK services differ. Missing: ${expected.services - services}; unexpected: ${services - expected.services}."
        )
    }
    val permissions = root.childElements().filter { it.name in permissionRequests }
        .mapNotNull { it.searchAttributeByResourceId(AndroidManifest.ID_name)?.valueAsString }.toSet()
    val standardPermissions = permissions.filterTo(mutableSetOf()) { it.startsWith(PLATFORM_PERMISSION_PREFIX) }
    if (standardPermissions != expected.standardPermissions) {
        throw IOException(
            "Rebuilt APK permissions differ. Missing: ${expected.standardPermissions - standardPermissions}; " +
                "unexpected: ${standardPermissions - expected.standardPermissions}."
        )
    }
    val customPermissions = permissions - standardPermissions
    if (customPermissions != expected.customPermissions) {
        throw IOException(
            "Rebuilt APK custom permissions differ. Missing: ${expected.customPermissions - customPermissions}; " +
                "unexpected: ${customPermissions - expected.customPermissions}"
        )
    }

    val resourceTable by lazy { readBuiltResourceTable(apk) }
    val expectedProviderNames = expected.providers.mapTo(mutableSetOf()) { it.className }
    val providers = application.childElements().filter { it.name == "provider" }.mapNotNull { provider ->
        val name = provider.componentName(packageName) ?: return@mapNotNull null
        if (name !in expectedProviderNames) return@mapNotNull null
        val attribute = provider.searchAttributeByResourceId(AndroidManifest.ID_authorities)
        val authorities = when (attribute?.valueType) {
            ValueType.STRING -> attribute.valueAsString
            ValueType.REFERENCE, ValueType.DYNAMIC_REFERENCE -> resourceTable?.getEntries(attribute.data)
                ?.asSequence()?.singleOrNull()?.takeIf { it.isDefault && it.valueType == ValueType.STRING }?.valueAsString
            else -> null
        }
        if (authorities == null) return@mapNotNull null
        ManifestProviderAuthorities(name, authorities.authorityNames())
    }.toSet()
    for (provider in expected.providers) {
        if (provider !in providers) {
            throw IOException("Rebuilt APK provider ${provider.className} does not declare authorities ${provider.authorities}")
        }
    }

    fun verifyLabel(element: ResXmlElement, subject: String) {
        val label = element.searchAttributeByResourceId(AndroidManifest.ID_label)
            ?.takeIf { it.valueType == ValueType.STRING }?.valueAsString
        if (label != expected.appLabel) {
            throw IOException("Rebuilt APK $subject label differs. Expected ${expected.appLabel}; found $label.")
        }
    }
    verifyLabel(application, "application")
    for (launcher in expected.launcherLabels) {
        val component = application.childElements().firstOrNull {
            it.name == launcher.kind && it.componentName(packageName) == launcher.className
        } ?: throw IOException("Rebuilt APK has no launcher ${launcher.className}")
        verifyLabel(component, "launcher ${launcher.className}")
    }
}

private fun Element.childElements(): Sequence<Element> = generateSequence(firstChild) { it.nextSibling }
    .filterIsInstance<Element>().filter { it.namespaceURI == null }

private fun Element.descendantElements(): Sequence<Element> {
    val descendants = getElementsByTagName("*")
    return (0 until descendants.length).asSequence().map { descendants.item(it) as Element }
}

private fun ResXmlElement.childElements(): Sequence<ResXmlElement> = elements.asSequence().filter { it.uri.isNullOrEmpty() }

private fun Element.androidAttribute(name: String): String? = getAttributeNodeNS(ANDROID_NAMESPACE, name)?.value

private fun Element.unqualifyLocalResource(name: String, packageName: String) {
    if (packageName == "android") return
    val attribute = getAttributeNodeNS(ANDROID_NAMESPACE, name) ?: return
    val reference = attribute.value
    val owner = reference.substringBefore(':', "")
    if (owner == "@$packageName" || owner == "@*$packageName") {
        val resource = reference.substringAfter(':')
        if ('/' in resource) attribute.value = "@$resource"
    }
}

private fun Element.setAndroidAttribute(name: String, value: String) {
    val attribute = getAttributeNodeNS(ANDROID_NAMESPACE, name)
    if (attribute != null) {
        attribute.value = value
        return
    }
    val prefix = lookupPrefix(ANDROID_NAMESPACE) ?: generateSequence("android") { "${it}_" }
        .first { lookupNamespaceURI(it) == null }.also {
            setAttributeNS(XMLConstants.XMLNS_ATTRIBUTE_NS_URI, "xmlns:$it", ANDROID_NAMESPACE)
        }
    setAttributeNS(ANDROID_NAMESPACE, "$prefix:$name", value)
}

private fun Element.normalizeAndroidAttributePrefixes() {
    // APKEditor's encoder looks up framework attributes using the literal prefix "android".
    if (lookupNamespaceURI("android") == null) {
        setAttributeNS(XMLConstants.XMLNS_ATTRIBUTE_NS_URI, "xmlns:android", ANDROID_NAMESPACE)
    }
    fun normalizeAttributes(element: Element) {
        if (element.lookupNamespaceURI("android") != ANDROID_NAMESPACE) return
        val attributes = element.attributes
        for (index in 0 until attributes.length) {
            val attribute = attributes.item(index)
            if (attribute.namespaceURI == ANDROID_NAMESPACE && attribute.prefix != "android") {
                attribute.prefix = "android"
            }
        }
    }
    normalizeAttributes(this)
    descendantElements().forEach(::normalizeAttributes)
}

private fun Element.qualifyClassFields(packageName: String, fields: List<String>) {
    for (field in fields) {
        val attribute = getAttributeNodeNS(ANDROID_NAMESPACE, field) ?: continue
        attribute.value.resolveClassName(packageName)?.let { attribute.value = it }
    }
}

private fun String.resolveClassName(packageName: String): String? = when {
    isBlank() || startsWith('@') || startsWith('?') || startsWith(':') -> null
    startsWith('.') -> packageName + this
    '.' !in this -> "$packageName.$this"
    else -> this
}

private fun String.isPackageScoped(packageName: String) = this == packageName || startsWith("$packageName.")

private fun String.authorityNames(): Set<String> = splitToSequence(';').map(String::trim).filter(String::isNotEmpty).toSet()

private fun ResXmlElement.componentName(packageName: String): String? =
    searchAttributeByResourceId(AndroidManifest.ID_name)?.valueAsString?.resolveClassName(packageName)

private fun ResXmlElement.integerAttribute(id: Int): Int? = searchAttributeByResourceId(id)
    ?.takeIf { it.valueType == ValueType.DEC || it.valueType == ValueType.HEX }?.data
