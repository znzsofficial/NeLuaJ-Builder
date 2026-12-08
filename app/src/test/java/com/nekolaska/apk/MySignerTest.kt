package com.nekolaska.apk

import android.content.SharedPreferences
import com.android.apksig.ApkVerifier
import com.android.apksig.JKSKeyStoreProvider
import com.android.apksigner.GenerateSignKey
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MySignerTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun exportsTheCompleteSigningKey() {
        val key = File.createTempFile("signing-key", ".jks")
        try {
            val expected = ByteArray(4096) { (it % 251).toByte() }
            key.writeBytes(expected)
            val output = ByteArrayOutputStream()

            copySigningKey(key, output)

            assertArrayEquals(expected, output.toByteArray())
        } finally {
            key.delete()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAnEmptySigningKey() {
        val key = File.createTempFile("empty-signing-key", ".jks")
        try {
            copySigningKey(key, ByteArrayOutputStream())
        } finally {
            key.delete()
        }
    }

    @Test
    fun savesMetadataWithoutChangingTheLegacyKeyAndRejectsEachWrongCredential() {
        val (signer, key, _) = signingFiles()
        val original = key.readBytes()
        assertEquals(expectedFingerprint(original, legacyCredentials), signer.certificateSha256())
        val settings = signer.settings()
        val metadata = settings.config.copy(commonName = "Next key", organization = "New Org", validityYears = 25)
        signer.saveSettings(settings, metadata) {}
        assertEquals(metadata, signer.settings().config)
        assertArrayEquals(original, key.readBytes())

        val saved = signer.settings()
        for (invalid in listOf(
            legacyCredentials.copy(alias = "unknown"),
            legacyCredentials.copy(storePass = "wrong"),
            legacyCredentials.copy(keyPass = "wrong")
        )) {
            assertThrows(InvalidSigningKeyException::class.java) {
                signer.saveSettings(saved, saved.config.copy(credentials = invalid)) {}
            }
            assertEquals(saved, signer.settings())
            assertArrayEquals(original, key.readBytes())
        }
    }

    @Test
    fun importRequiresPrivateKeyAndDoesNotCommitUntilConfirmed() {
        val (signer, key, _) = signingFiles()
        val original = key.readBytes()
        val before = signer.settings()
        val imported = generateFixture(importCredentials)
        val holder = KeyStore.getInstance("JKS").apply {
            load(imported.inputStream(), importCredentials.storePass.toCharArray())
        }
        val certificate = holder.getCertificate(importCredentials.alias)
        val certOnly = KeyStore.getInstance("JKS").apply {
            load(null, null)
            setCertificateEntry(importCredentials.alias, certificate)
        }
        assertThrows(InvalidSigningKeyException::class.java) {
            signer.stageImport(asBytes(certOnly).inputStream(), importCredentials) {}
        }
        val differentKey = KeyStore.getInstance("JKS").apply {
            load(original.inputStream(), legacyCredentials.storePass.toCharArray())
        }.getKey(legacyCredentials.alias, legacyCredentials.keyPass.toCharArray())
        val mismatched = KeyStore.getInstance("JKS").apply {
            load(null, null)
            setKeyEntry(importCredentials.alias, differentKey, importCredentials.keyPass.toCharArray(), arrayOf(certificate))
        }
        assertThrows(InvalidSigningKeyException::class.java) {
            signer.stageImport(asBytes(mismatched).inputStream(), importCredentials) {}
        }

        val staged = signer.stageImport(imported.inputStream(), importCredentials) {}
        assertEquals(expectedFingerprint(imported, importCredentials), staged.certificateSha256)
        assertEquals(before, signer.settings())
        assertArrayEquals(original, key.readBytes())
        signer.replaceWithStagedKey(before, staged) {}
        assertArrayEquals(imported, key.readBytes())
        assertEquals(importCredentials, signer.settings().config.credentials)
        assertEquals(staged.certificateSha256, signer.certificateSha256())
        assertThrows(SigningIdentityChangedException::class.java) {
            signer.replaceWithStagedKey(before, staged) {}
        }
    }

    @Test
    fun previewsSignsAndExportsTheSameJksAcrossLocales() {
        val directory = folder.newFolder()
        val signer = MySigner(directory, MemoryPreferences().prefs)
        val credentials = importCredentials.copy(alias = "SIGNING")
        val storedCredentials = credentials.copy(alias = "signing")
        val bytes = generateFixture(storedCredentials)
        val fingerprint = expectedFingerprint(bytes, storedCredentials)
        val staged = withLocale(turkish) { signer.stageImport(bytes.inputStream(), credentials) {} }
        assertEquals(fingerprint, staged.certificateSha256)
        assertFalse(directory.resolve("neluaj.jks").exists())

        val unsigned = unsignedApk()
        val signed = directory.resolve("signed.apk")
        val exportHash = withLocale(Locale.US) {
            signer.replaceWithStagedKey(signer.settings(), staged) {}
            assertEquals(fingerprint, signer.certificateSha256())
            signer.prepareExport()
        }
        val exported = ByteArrayOutputStream()
        withLocale(turkish) {
            assertEquals(fingerprint, signer.certificateSha256())
            signer.start(unsigned.path, signed.path, v3 = false, expectedCertificateSha256 = fingerprint)
            signer.exportKey(exportHash) { exported }
        }

        val verified = ApkVerifier.Builder(signed).build().verify()
        assertTrue(verified.isVerified)
        assertTrue(verified.isVerifiedUsingV1Scheme)
        assertTrue(verified.isVerifiedUsingV2Scheme)
        assertEquals(fingerprint, sha256(verified.signerCertificates.single().encoded))
        assertEquals(sha256(bytes), exportHash)
        assertArrayEquals(bytes, exported.toByteArray())
        assertArrayEquals(bytes, directory.resolve("neluaj.jks").readBytes())
        assertEquals(credentials, signer.settings().config.credentials)
    }

    @Test
    fun settingsCompareTheActualEntryInACaseExactJks() {
        val directory = folder.newFolder()
        val signer = MySigner(directory, MemoryPreferences().prefs)
        val first = generateFixture(importCredentials)
        val second = generateFixture(importCredentials)
        val caseExact = KeyStore.getInstance("CaseExactJKS").apply {
            load(null, null)
            addFixtureEntry("SiGNING", first)
            addFixtureEntry("other", second)
        }
        val bytes = asBytes(caseExact)
        val credentials = importCredentials.copy(alias = "SIGNING")
        val fingerprint = expectedFingerprint(first, importCredentials)

        withLocale(turkish) {
            val staged = signer.stageImport(bytes.inputStream(), credentials) {}
            assertEquals(fingerprint, staged.certificateSha256)
            signer.replaceWithStagedKey(signer.settings(), staged) {}
            val initial = signer.settings()
            val sameEntry = initial.config.copy(credentials = credentials.copy(alias = "signing"))
            signer.saveSettings(initial, sameEntry) {}

            val saved = signer.settings()
            assertEquals(sameEntry, saved.config)
            assertThrows(DifferentSigningAliasException::class.java) {
                signer.saveSettings(saved, sameEntry.copy(credentials = credentials.copy(alias = "other"))) {}
            }
            assertEquals(saved, signer.settings())
            assertEquals(fingerprint, signer.certificateSha256())
        }

        caseExact.addFixtureEntry("signing", second)
        assertThrows(InvalidSigningKeyException::class.java) {
            signer.stageImport(asBytes(caseExact).inputStream(), credentials.copy(alias = "signing")) {}
        }
        assertArrayEquals(bytes, directory.resolve("neluaj.jks").readBytes())
    }

    @Test
    fun canonicalGenerationAliasIsInvariantBeforeTheProviderReceivesIt() {
        // The desktop JKS provider can mask a missing normalization step.
        withLocale(turkish) {
            assertEquals("signing", canonicalJksAlias("SIGNING"))
            assertEquals("i\u0307", canonicalJksAlias("\u0130"))
        }
    }

    @Test
    fun usesRootAliasesForNewKeysAndRejectsAmbiguousHistoricalMatches() {
        val directory = folder.newFolder()
        val signer = MySigner(directory, MemoryPreferences().prefs)
        val credentials = importCredentials.copy(alias = "SIGNING")
        val settings = signer.settings()
        val config = settings.config.copy(credentials = credentials, commonName = "Replacement")
        val keyFile = directory.resolve("neluaj.jks")
        withLocale(turkish) {
            val staged = signer.stageNewIdentity(config) {}
            assertFalse(keyFile.exists())
            assertEquals(settings, signer.settings())
            signer.replaceWithStagedKey(settings, staged, config) {}
        }
        val generated = keyFile.readBytes()
        val store = KeyStore.getInstance("JKS", JKSKeyStoreProvider()).apply {
            load(generated.inputStream(), null)
        }
        assertEquals(listOf("signing"), store.aliases().asSequence().toList())
        assertEquals(config, signer.settings().config)
        val fingerprint = expectedFingerprint(generated, credentials.copy(alias = "signing"))
        assertEquals(fingerprint, signer.certificateSha256())

        val oldKey = generateFixture(importCredentials)
        val historical = KeyStore.getInstance("JKS", JKSKeyStoreProvider()).apply { load(null, null) }
        val legacyBytes = withLocale(turkish) {
            historical.addFixtureEntry("SIGNING", oldKey)
            asBytes(historical)
        }
        assertEquals(listOf("s\u0131gn\u0131ng"), historical.aliases().asSequence().toList())
        withLocale(Locale.US) {
            val legacy = signer.stageImport(legacyBytes.inputStream(), credentials) {}
            assertEquals(expectedFingerprint(oldKey, importCredentials), legacy.certificateSha256)
        }

        historical.addFixtureEntry("signing", generateFixture(importCredentials))
        val ambiguous = asBytes(historical)
        val saved = signer.settings()
        for (locale in listOf(turkish, Locale.US)) {
            withLocale(locale) {
                assertThrows(InvalidSigningKeyException::class.java) {
                    signer.stageImport(ambiguous.inputStream(), credentials) {}
                }
            }
        }
        assertEquals(saved, signer.settings())
        assertArrayEquals(generated, keyFile.readBytes())
    }

    @Test
    fun cancellationAndPreferenceWriteFailureKeepTheOldKeyAndConfig() {
        val (signer, key, preferences) = signingFiles()
        val original = key.readBytes()
        val before = signer.settings()
        val staged = signer.stageImport(generateFixture(importCredentials).inputStream(), importCredentials) {}
        assertThrows(CancellationException::class.java) {
            signer.replaceWithStagedKey(before, staged) {
                if (!original.contentEquals(key.readBytes())) throw CancellationException()
            }
        }
        assertArrayEquals(original, key.readBytes())
        assertEquals(before, signer.settings())

        preferences.failNextCommit = true
        assertThrows(IOException::class.java) { signer.replaceWithStagedKey(before, staged) {} }
        assertArrayEquals(original, key.readBytes())
        assertEquals(before, signer.settings())
        assertEquals(listOf("neluaj.jks"), key.parentFile?.list()?.toList())
    }

    @Test
    fun cancellationAfterThePreferenceCommitStartsKeepsTheNewKeyAndConfig() {
        val (signer, key, preferences) = signingFiles()
        val before = signer.settings()
        val imported = generateFixture(importCredentials)
        val staged = signer.stageImport(imported.inputStream(), importCredentials) {}
        var cancelled = false
        preferences.beforeCommit = { cancelled = true }

        signer.replaceWithStagedKey(before, staged) {
            if (cancelled) throw CancellationException()
        }

        assertTrue(cancelled)
        assertArrayEquals(imported, key.readBytes())
        assertEquals(before.config.copy(credentials = importCredentials), signer.settings().config)
        assertEquals(staged.certificateSha256, signer.certificateSha256())
        assertEquals(listOf("neluaj.jks"), key.parentFile?.list()?.toList())
    }

    @Test
    fun recoversBeforeReadingSettingsAfterAnInterruptedReplacement() {
        val (signer, key, preferences) = signingFiles()
        val expected = signer.settings()
        val original = key.readBytes()
        val journal = key.resolveSibling("neluaj.jks.replacement")
        key.resolveSibling("neluaj.jks.previous").writeBytes(original)
        val digest = MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { "%02X".format(it) }
        journal.writeText("${UUID.randomUUID()}\n$digest")
        key.writeBytes(generateFixture(importCredentials))
        assertEquals(expected, MySigner(key.parentFile!!, preferences.prefs).settings())
        assertArrayEquals(original, key.readBytes())
        assertFalse(journal.exists())
    }

    @Test
    fun stalePreflightAndExportCannotUseTheReplacement() {
        val (signer, key, _) = signingFiles()
        val before = signer.settings()
        val fingerprint = signer.certificateSha256()
        val backupHash = signer.prepareExport(before)
        assertEquals(fingerprint, normalizeCertificateSha256(fingerprint.lowercase().chunked(2).joinToString(":")))

        val generated = signer.stageNewIdentity(before.config) {}
        assertEquals(fingerprint, signer.certificateSha256())
        signer.replaceWithStagedKey(before, generated, before.config) {}
        assertNotEquals(fingerprint, signer.certificateSha256())
        val output = key.resolveSibling("output.apk")
        assertThrows(SigningIdentityChangedException::class.java) {
            signer.start("unused.apk", output.path, expectedCertificateSha256 = fingerprint)
        }
        assertFalse(output.exists())
        assertThrows(SigningIdentityChangedException::class.java) {
            signer.exportKey(backupHash) { error("Output must not be opened for a different key") }
        }
    }

    @Test
    fun initializesOnlyAMissingFirstKeyAndCanExportAnUnreadableKey() {
        val directory = folder.newFolder()
        val key = directory.resolve("neluaj.jks")
        val signer = MySigner(directory, MemoryPreferences().prefs)
        val unprovisioned = signer.settings()
        assertEquals(null, signer.currentCertificateSha256(unprovisioned))
        assertFalse(key.exists())
        assertThrows(MissingSigningKeyException::class.java) { signer.prepareExport() }
        assertFalse(key.exists())
        val fingerprint = signer.certificateSha256()
        assertThrows(SigningIdentityChangedException::class.java) { signer.currentCertificateSha256(unprovisioned) }
        assertEquals(fingerprint, signer.currentCertificateSha256(signer.settings()))
        val corrupt = byteArrayOf(1, 2, 3)
        key.writeBytes(corrupt)
        assertThrows(InvalidSigningKeyException::class.java) { signer.certificateSha256() }
        val hash = signer.prepareExport()
        val export = ByteArrayOutputStream()
        signer.exportKey(hash) { export }
        assertArrayEquals(corrupt, export.toByteArray())
        assertArrayEquals(corrupt, key.readBytes())
        key.delete()
        assertThrows(IOException::class.java) { signer.certificateSha256() }
        assertFalse(key.exists())
    }

    private val legacyCredentials = SigningCredentials(MySigner.DEFAULT_ALIAS, MySigner.DEFAULT_KEY_PASS, MySigner.DEFAULT_STORE_PASS)
    private val importCredentials = SigningCredentials("imported", "fixture-key-password", "fixture-store-password")
    private val turkish = Locale.forLanguageTag("tr-TR")

    private fun signingFiles(): Triple<MySigner, File, MemoryPreferences> {
        val directory = folder.newFolder()
        val key = directory.resolve("neluaj.jks").apply { writeBytes(generateFixture(legacyCredentials)) }
        val preferences = MemoryPreferences()
        return Triple(MySigner(directory, preferences.prefs), key, preferences)
    }

    private fun generateFixture(credentials: SigningCredentials) = GenerateSignKey("JKS").apply {
        setAlias(credentials.alias)
        setKeyPass(credentials.keyPass)
        setStorePass(credentials.storePass)
        setCommonName("Test signing key")
        setSigAlg("SHA256WithRSA")
        setKeyAlg("RSA")
        setKeySize(2048)
        setValidityDay(365)
    }.generateKey()

    private fun asBytes(store: KeyStore) = ByteArrayOutputStream().use { output ->
        store.store(output, importCredentials.storePass.toCharArray())
        output.toByteArray()
    }

    private fun expectedFingerprint(bytes: ByteArray, credentials: SigningCredentials): String {
        val certificate = KeyStore.getInstance("JKS").apply {
            load(bytes.inputStream(), credentials.storePass.toCharArray())
        }.getCertificate(credentials.alias)
        return sha256(certificate.encoded)
    }

    private fun KeyStore.addFixtureEntry(alias: String, bytes: ByteArray) {
        val source = KeyStore.getInstance("JKS").apply {
            load(bytes.inputStream(), importCredentials.storePass.toCharArray())
        }
        val password = importCredentials.keyPass.toCharArray()
        val key = source.getKey(importCredentials.alias, password)
        val chain = source.getCertificateChain(importCredentials.alias)
        setKeyEntry(alias, key, password, chain)
    }

    private fun unsignedApk(): File {
        val manifest = folder.newFile("AndroidManifest.xml")
        AndroidManifestBlock().apply {
            setPackageName("org.example.signingfixture")
            setVersionCode(1)
            setVersionName("1.0")
            setMinSdkVersion(21)
            setTargetSdkVersion(29)
            getOrCreateApplicationElement()
            refreshFull()
            writeBytes(manifest)
        }
        return folder.newFile("unsigned.apk").apply {
            ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(manifest.name))
                manifest.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02X".format(it) }

    private fun <T> withLocale(locale: Locale, action: () -> T): T {
        val previous = Locale.getDefault()
        val categories = Locale.Category.values().associateWith { Locale.getDefault(it) }
        Locale.setDefault(locale)
        return try {
            action()
        } finally {
            Locale.setDefault(previous)
            categories.forEach(Locale::setDefault)
        }
    }

    internal class MemoryPreferences {
        private val values = mutableMapOf<String, Any>()
        var failNextCommit = false
        var beforeCommit: () -> Unit = {}

        val prefs = proxy(SharedPreferences::class.java) { _, name, args ->
            when (name) {
                "getAll" -> HashMap(values)
                "getString", "getInt", "getBoolean" -> values[args[0]] ?: args[1]
                "edit" -> editor()
                else -> error("Unexpected preferences method: $name")
            }
        }

        private fun editor(): SharedPreferences.Editor {
            val staged = mutableMapOf<String, Any?>()
            return proxy(SharedPreferences.Editor::class.java) { editor, name, args ->
                when (name) {
                    "putString", "putInt", "putBoolean" -> editor.also { staged[args[0] as String] = args[1] }
                    "remove" -> editor.also { staged[args[0] as String] = null }
                    "commit" -> {
                        beforeCommit()
                        // Model the platform updating its memory before attempting its disk write.
                        for ((key, value) in staged) if (value == null) values.remove(key) else values[key] = value
                        (!failNextCommit).also { failNextCommit = false }
                    }
                    else -> error("Unexpected editor method: $name")
                }
            }
        }

        private fun <T : Any> proxy(type: Class<T>, invoke: (Any, String, Array<out Any?>) -> Any?): T =
            requireNotNull(type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { instance, method, args ->
                invoke(instance, method.name, args ?: emptyArray())
            }))
    }
}
