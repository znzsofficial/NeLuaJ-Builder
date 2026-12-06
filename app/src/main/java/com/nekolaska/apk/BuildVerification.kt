package com.nekolaska.apk

import com.android.apksig.ApkVerifier
import com.nekolaska.data.BuildOptions
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.zip.ZipFile

// android:versionCodeMajor's binary XML ID, independent of the device doing the build.
private const val VERSION_CODE_MAJOR_ID = 0x01010576

internal fun verifyBuild(
    apk: File,
    idsig: File?,
    expectedApp: ApkIdentity,
    expectedCertificateSha256: String,
    options: BuildOptions,
    checkActive: () -> Unit = {}
): List<String> {
    if (!apk.isFile) throw IOException("Signing did not produce an APK")
    if (options.v4 && idsig?.isFile != true) {
        throw IOException("V4 signing did not produce an .idsig file")
    }
    val result = verifySignatures(apk, idsig.takeIf { options.v4 })
    checkSigner(result.signerCertificates.singleOrNull(), expectedCertificateSha256, "APK")

    // The manifest-scoped pass can skip older schemes. Check those separately, without the
    // V4 sidecar, on the last API before the next signature scheme was introduced.
    if (options.v1) {
        checkActive()
        val v1 = if (result.isVerifiedUsingV1Scheme) result else verifySignatures(apk, platform = 23)
        if (!v1.isVerifiedUsingV1Scheme) throw IOException("APK has no verified V1 signature")
        checkSigner(v1.v1SchemeSigners.singleOrNull()?.certificate, expectedCertificateSha256, "V1")
    }
    if (options.v2) {
        checkActive()
        val v2 = if (result.isVerifiedUsingV2Scheme) result else verifySignatures(apk, platform = 27)
        if (!v2.isVerifiedUsingV2Scheme) throw IOException("APK has no verified V2 signature")
        checkSigner(v2.v2SchemeSigners.singleOrNull()?.certificate, expectedCertificateSha256, "V2")
    }
    if (options.v3) {
        if (!result.isVerifiedUsingV3Scheme) throw IOException("APK has no verified V3 signature")
        checkSigner(result.v3SchemeSigners.singleOrNull()?.certificate, expectedCertificateSha256, "V3")
    }
    if (options.v4) {
        if (!result.isVerifiedUsingV4Scheme) throw IOException("APK has no verified V4 signature")
        checkSigner(result.v4SchemeSigners.singleOrNull()?.certificate, expectedCertificateSha256, "V4")
    }

    checkApkIdentity(apk, expectedApp)
    return options.signingSchemes
}

/** Only the APK is handed off; its standalone signature and identity must match the export. */
internal fun verifyHandoffApk(apk: File, expectedApp: ApkIdentity, certificateSha256: String) {
    val result = verifySignatures(apk)
    checkSigner(result.signerCertificates.singleOrNull(), certificateSha256, "APK")
    checkApkIdentity(apk, expectedApp)
}

private fun checkApkIdentity(apk: File, expectedApp: ApkIdentity) {
    // Read the binary manifest even when this device is below the output APK's minimum SDK.
    val manifest = readBuildManifest(apk)
    val name = manifest.packageName ?: throw IOException("The signed APK has no package name")
    val version = manifest.versionCode ?: throw IOException("The signed APK has no version code")
    val major = manifest.manifestElement?.searchAttributeByResourceId(VERSION_CODE_MAJOR_ID)?.data ?: 0
    val actual = ApkIdentity(name, manifest.versionName, (major.toLong() shl 32) or (version.toLong() and 0xffffffffL))
    if (actual != expectedApp) {
        throw IOException("APK package or version differs from confirmation. Expected $expectedApp; found $actual.")
    }
}

private fun verifySignatures(apk: File, idsig: File? = null, platform: Int? = null): ApkVerifier.Result {
    val description = if (platform == null) "APK signature" else "APK signature on API $platform"
    val result = try {
        ApkVerifier.Builder(apk).apply {
            if (idsig != null) setV4SignatureFile(idsig)
            if (platform != null) {
                setMinCheckedPlatformVersion(platform)
                setMaxCheckedPlatformVersion(platform)
            }
        }.build().verify()
    } catch (error: Exception) {
        throw IOException("$description verification failed: ${error.message}", error)
    }
    if (!result.isVerified) {
        val details = result.allErrors.joinToString("\n")
        throw IOException("$description verification failed.\n$details".trimEnd())
    }
    return result
}

private fun checkSigner(certificate: X509Certificate?, expectedSha256: String, signature: String) {
    if (certificate == null) throw IOException("$signature does not have exactly one verified signer")
    val actualDigest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).hexString()
    if (!actualDigest.equals(expectedSha256, ignoreCase = true)) {
        throw IOException("$signature signing certificate differs from the confirmed certificate")
    }
}

internal fun readBuildManifest(apk: File): AndroidManifestBlock = ZipFile(apk).use { zip ->
    val entry = zip.getEntry("AndroidManifest.xml") ?: throw IOException("The APK has no manifest")
    AndroidManifestBlock().apply { zip.getInputStream(entry).use { readBytes(it) } }
}
