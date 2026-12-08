package com.nekolaska.apk

import android.content.Context
import android.content.SharedPreferences
import com.android.apksig.ApkSigner
import com.android.apksig.JKSKeyStoreProvider
import com.android.apksigner.GenerateSignKey
import com.nekolaska.ktx.io.replaceWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.interfaces.DSAKey
import java.util.Locale
import java.util.UUID

class MySigner internal constructor(filesDir: File, private val prefs: SharedPreferences) {
    constructor(context: Context) : this(
        context.filesDir,
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    companion object {
        const val PREFS_NAME = "sign_config"
        const val DEFAULT_EXPORT_FILE_NAME = "neluaj-signing-key.jks"
        const val DEFAULT_ALIAS = "Alias@neluaj"
        const val DEFAULT_KEY_PASS = "KeyPass@neluaj"
        const val DEFAULT_STORE_PASS = "StorePass@neluaj"
        const val DEFAULT_CN = "NeLuaJ"
        const val DEFAULT_ORG = "NeLuaJ"
        const val DEFAULT_COUNTRY = "CN"
        const val DEFAULT_VALIDITY_YEARS = 60
        internal const val MAX_VALIDITY_YEARS = Int.MAX_VALUE / (30 * 12)

        private const val LEGACY_KEY_SEEN = "legacySigningKeySeen"
        private const val KEY_TRANSACTION_ID = "signingKeyTransactionId"
        private val keyLock = Any()
    }

    private val keyFile = filesDir.resolve("neluaj.jks")
    private val pendingKey = filesDir.resolve("neluaj.jks.pending")
    private val previousKey = filesDir.resolve("neluaj.jks.previous")
    private val journalFile = filesDir.resolve("neluaj.jks.replacement")
    private val journalTemp = filesDir.resolve("neluaj.jks.replacement.tmp")

    internal fun settings(): SigningSettings = synchronized(keyLock) {
        recoverReplacementLocked()
        readSettingsLocked()
    }

    internal fun saveSettings(
        expected: SigningSettings,
        config: SigningConfig,
        checkActive: () -> Unit
    ) = synchronized(keyLock) {
        requireCurrentSettingsLocked(expected)
        if (config == expected.config) return@synchronized

        if (config.credentials != expected.config.credentials) {
            if (!expected.hasKey) throw MissingSigningKeyException()
            val jks = openJks(readCurrentKeyLocked(), config.credentials.storePass)
            val candidate = loadSigningKey(jks, config.credentials)
            val currentAlias = jks.providerAlias(expected.config.credentials.alias)
            val currentCertificate = currentAlias?.let(jks.store::getCertificateChain)?.firstOrNull()
            if (currentCertificate != null && candidate.certificateSha256 != currentCertificate.encoded.sha256()) {
                throw DifferentSigningAliasException()
            }
            // If the old alias is missing, only a single private-key entry is unambiguous.
            if (currentCertificate == null && jks.keyEntryCount != 1) {
                throw DifferentSigningAliasException()
            }
        }

        checkActive()
        commitSettingsLocked(config, expected.transactionId)
    }

    internal fun stageImport(
        input: InputStream,
        credentials: SigningCredentials,
        checkActive: () -> Unit
    ): StagedSigningKey {
        val bytes = readJksBytes(input, checkActive)
        val key = loadSigningKey(bytes, credentials)
        checkActive()
        return StagedSigningKey(bytes, credentials, key.certificateSha256)
    }

    internal fun stageNewIdentity(config: SigningConfig, checkActive: () -> Unit): StagedSigningKey {
        checkActive()
        val bytes = generateKey(config)
        checkActive()
        val key = loadSigningKey(bytes, config.credentials)
        checkActive()
        return StagedSigningKey(bytes, config.credentials, key.certificateSha256)
    }

    internal fun replaceWithStagedKey(
        expected: SigningSettings,
        staged: StagedSigningKey,
        config: SigningConfig = expected.config.copy(credentials = staged.credentials),
        checkActive: () -> Unit
    ) = synchronized(keyLock) {
        requireCurrentSettingsLocked(expected)
        checkActive()
        val fingerprint = loadSigningKey(staged.bytes, config.credentials).certificateSha256
        if (fingerprint != staged.certificateSha256) throw SigningIdentityChangedException()
        replaceKeyLocked(expected, config, staged.bytes, checkActive)
    }

    fun ensureKey() {
        synchronized(keyLock) { openSigningKeyLocked(allowCreate = true) }
    }

    internal fun prepareExport(expected: SigningSettings? = null): String = synchronized(keyLock) {
        prepareExportLocked(expected, allowCreate = false)
        keyFile.sha256()
    }

    fun exportKey(output: OutputStream) {
        synchronized(keyLock) {
            prepareExportLocked(allowCreate = true)
            copySigningKey(keyFile, output)
        }
    }

    internal fun exportKey(expectedHash: String, openOutput: () -> OutputStream) {
        synchronized(keyLock) {
            recoverReplacementLocked()
            if (!keyIsRegularLocked() || keyFile.sha256() != expectedHash) {
                throw SigningIdentityChangedException()
            }
            openOutput().use { output -> copySigningKey(keyFile, output) }
        }
    }

    /** Opens the signing key for preflight; call on an IO dispatcher. */
    fun certificateSha256(): String = synchronized(keyLock) {
        openSigningKeyLocked(allowCreate = true).certificateSha256
    }

    /** Read the registered identity for display without provisioning a signing key. */
    internal fun currentCertificateSha256(expected: SigningSettings): String? = synchronized(keyLock) {
        requireCurrentSettingsLocked(expected)
        if (!expected.hasKey) return@synchronized null
        loadSigningKey(readCurrentKeyLocked(), expected.config.credentials).certificateSha256
    }

    fun start(
        input: String, output: String,
        v1: Boolean = true,
        v2: Boolean = true,
        v3: Boolean = true,
        v4: Boolean = false,
        expectedCertificateSha256: String? = null
    ) {
        synchronized(keyLock) {
            val key = openSigningKeyLocked(allowCreate = expectedCertificateSha256 == null)
            if (expectedCertificateSha256 != null &&
                normalizeCertificateSha256(expectedCertificateSha256) != key.certificateSha256
            ) {
                throw SigningIdentityChangedException()
            }

            val inputApk = File(input)
            val outputApk = File(output).absoluteFile
            val temporaryOutput = if (inputApk.canonicalFile == outputApk.canonicalFile) {
                File.createTempFile("neluaj-signed-", ".apk", outputApk.parentFile)
            } else {
                null
            }
            try {
                val signer = ApkSigner.SignerConfig.Builder("XCERT", key.privateKey, key.certificates)
                    .build()
                val apkSigner = ApkSigner.Builder(listOf(signer))
                    .setInputApk(inputApk)
                    .setOutputApk(temporaryOutput ?: outputApk)
                    .setV1SigningEnabled(v1)
                    .setV2SigningEnabled(v2)
                    .setV3SigningEnabled(v3)
                    .setV4SigningEnabled(v4)
                    .setV4ErrorReportingEnabled(v4)
                    .setVerityEnabled(false)
                if (v4) {
                    val signatureFile = File("${outputApk.path}.idsig")
                    Files.deleteIfExists(signatureFile.toPath())
                    apkSigner.setV4SignatureOutputFile(signatureFile)
                }
                apkSigner.build().sign()
                temporaryOutput?.let(outputApk::replaceWith)
            } finally {
                temporaryOutput?.delete()
            }
        }
    }

    private fun openSigningKeyLocked(allowCreate: Boolean): LoadedSigningKey {
        recoverReplacementLocked()
        val settings = readSettingsLocked()
        if (settings.hasKey) {
            // Remember legacy keys as well, so a missing file after first use does not rotate it.
            recordLegacyKeyLocked(settings)
            return loadSigningKey(readCurrentKeyLocked(), settings.config.credentials)
        }
        if (!allowCreate) throw SigningIdentityChangedException()
        if (settings.transactionId != null || prefs.getBoolean(LEGACY_KEY_SEEN, false)) {
            throw IOException("The current signing key is missing; import a backup or confirm a new key")
        }

        val bytes = generateKey(settings.config)
        val key = loadSigningKey(bytes, settings.config.credentials)
        replaceKeyLocked(settings, settings.config, bytes) {}
        return key
    }

    private fun prepareExportLocked(expected: SigningSettings? = null, allowCreate: Boolean) {
        recoverReplacementLocked()
        val settings = readSettingsLocked()
        if (expected != null && (settings != expected || !settings.hasKey)) {
            throw SigningIdentityChangedException()
        }
        if (!settings.hasKey) {
            if (!allowCreate) throw MissingSigningKeyException()
            openSigningKeyLocked(allowCreate = true)
        }
        // Preserve access to a backup even if the saved credentials no longer work.
        check(keyIsRegularLocked() && keyFile.length() > 0L) { "Signing key is unavailable" }
    }

    private fun recordLegacyKeyLocked(settings: SigningSettings) {
        if (settings.transactionId == null && !prefs.getBoolean(LEGACY_KEY_SEEN, false)) {
            if (!prefs.edit().putBoolean(LEGACY_KEY_SEEN, true).commit()) {
                throw IOException("Could not remember the current signing key")
            }
        }
    }

    private fun readCurrentKeyLocked(): ByteArray {
        if (!keyIsRegularLocked()) throw InvalidSigningKeyException()
        return keyFile.inputStream().use { readJksBytes(it) }
    }

    private fun keyIsRegularLocked() = Files.isRegularFile(keyFile.toPath(), NOFOLLOW_LINKS)

    private fun readSettingsLocked() = SigningSettings(
        config = SigningConfig(
            credentials = SigningCredentials(
                alias = prefs.getString("alias", DEFAULT_ALIAS) ?: DEFAULT_ALIAS,
                keyPass = prefs.getString("keyPass", DEFAULT_KEY_PASS) ?: DEFAULT_KEY_PASS,
                storePass = prefs.getString("storePass", DEFAULT_STORE_PASS) ?: DEFAULT_STORE_PASS
            ),
            commonName = prefs.getString("cn", DEFAULT_CN) ?: DEFAULT_CN,
            organization = prefs.getString("org", DEFAULT_ORG) ?: DEFAULT_ORG,
            country = prefs.getString("country", DEFAULT_COUNTRY) ?: DEFAULT_COUNTRY,
            validityYears = prefs.getInt("validityYears", DEFAULT_VALIDITY_YEARS)
        ),
        hasKey = hasKeyLocked(),
        transactionId = prefs.getString(KEY_TRANSACTION_ID, null)
    )

    private fun hasKeyLocked() = !Files.notExists(keyFile.toPath(), NOFOLLOW_LINKS)

    private fun requireCurrentSettingsLocked(expected: SigningSettings) {
        recoverReplacementLocked()
        if (readSettingsLocked() != expected) throw SigningIdentityChangedException()
    }

    private fun commitSettingsLocked(config: SigningConfig, transactionId: String?) {
        val oldValues = prefs.all
        val editor = prefs.edit()
            .putString("alias", config.credentials.alias)
            .putString("keyPass", config.credentials.keyPass)
            .putString("storePass", config.credentials.storePass)
            .putString("cn", config.commonName)
            .putString("org", config.organization)
            .putString("country", config.country)
            .putInt("validityYears", config.validityYears)
            .putString(KEY_TRANSACTION_ID, transactionId)
        try {
            if (!editor.commit()) throw IOException("Could not write signing settings")
        } catch (failure: Exception) {
            // SharedPreferences can update its in-memory values even when commit fails.
            try {
                val rollback = prefs.edit()
                for (name in listOf("alias", "keyPass", "storePass", "cn", "org", "country", KEY_TRANSACTION_ID)) {
                    rollback.putString(name, oldValues[name] as String?)
                }
                val validity = oldValues["validityYears"] as Int?
                if (validity != null) {
                    rollback.putInt("validityYears", validity)
                } else {
                    rollback.remove("validityYears")
                }
                if (!rollback.commit()) throw IOException("Could not restore signing settings")
            } catch (rollbackFailure: Exception) {
                failure.addSuppressed(rollbackFailure)
            }
            throw failure
        }
    }

    private fun replaceKeyLocked(
        previous: SigningSettings,
        config: SigningConfig,
        bytes: ByteArray,
        checkActive: () -> Unit
    ) {
        val transactionId = UUID.randomUUID().toString()
        try {
            pendingKey.writeSynced { it.write(bytes) }
            val previousHash = if (previous.hasKey) {
                check(keyIsRegularLocked()) { "Signing key path is not a regular file" }
                // Keep the original in place until the atomic replacement itself.
                copySynced(keyFile, previousKey)
                previousKey.sha256()
            } else null
            checkActive()
            journalTemp.writeSynced { it.write("$transactionId\n${previousHash ?: "-"}".toByteArray()) }
            moveKey(journalTemp, journalFile)
            moveKey(pendingKey, keyFile)
            checkActive()
            // Once this synchronous commit starts, complete it or roll it back under the lock.
            commitSettingsLocked(config, transactionId)
        } catch (failure: Exception) {
            try {
                recoverReplacementLocked()
            } catch (rollbackFailure: Exception) {
                failure.addSuppressed(rollbackFailure)
            }
            throw failure
        }
        // If cleanup cannot finish, the next operation can replay the completed journal.
        if (journalFile.delete()) previousKey.delete()
    }

    private fun recoverReplacementLocked() {
        pendingKey.delete()
        journalTemp.delete()
        if (!Files.notExists(journalFile.toPath(), NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(journalFile.toPath(), NOFOLLOW_LINKS) || journalFile.length() !in 38L..101L) {
                throw IOException("Could not read signing replacement journal")
            }
            val values = journalFile.readLines()
            if (values.size != 2) throw IOException("Could not read signing replacement journal")
            val (transactionId, previousHash) = values
            if (transactionId.length != 36 || (previousHash != "-" && previousHash.length != 64)) {
                throw IOException("Could not read signing replacement journal")
            }
            // A new ID distinguishes re-importing the same bytes with a different alias.
            if (transactionId != prefs.getString(KEY_TRANSACTION_ID, null)) {
                if (previousHash == "-") {
                    Files.deleteIfExists(keyFile.toPath())
                } else if (Files.isRegularFile(previousKey.toPath(), NOFOLLOW_LINKS) && previousKey.sha256() == previousHash) {
                    moveKey(previousKey, keyFile)
                } else if (!keyIsRegularLocked() || keyFile.sha256() != previousHash) {
                    // If recovery itself was interrupted after the move, the current file is already restored.
                    throw IOException("Could not restore the previous signing key")
                }
            }
            Files.delete(journalFile.toPath())
        }
        previousKey.delete()
    }

    private fun copySynced(from: File, to: File) {
        from.inputStream().use { input -> to.writeSynced { output -> input.copyTo(output) } }
    }

    private inline fun File.writeSynced(write: (OutputStream) -> Unit) {
        outputStream().use { output ->
            write(output)
            output.fd.sync()
        }
    }

    private fun moveKey(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }
}

internal data class SigningCredentials(val alias: String, val keyPass: String, val storePass: String) {
    override fun toString() = "SigningCredentials(redacted)"
}

internal data class SigningConfig(
    val credentials: SigningCredentials,
    val commonName: String,
    val organization: String,
    val country: String,
    val validityYears: Int
)

internal data class SigningSettings(
    val config: SigningConfig,
    val hasKey: Boolean,
    val transactionId: String?
)

internal class StagedSigningKey(
    internal val bytes: ByteArray,
    internal val credentials: SigningCredentials,
    val certificateSha256: String
)

internal class InvalidSigningKeyException : IOException("Could not open a usable JKS signing key")
internal class MissingSigningKeyException : IOException("There is no signing key to validate the credentials against")
internal class DifferentSigningAliasException : IOException("The alias selects a different signing identity")
internal class SigningIdentityChangedException : IOException("Signing identity or settings changed; review and try again")

private class LoadedSigningKey(val privateKey: PrivateKey, val certificates: List<X509Certificate>) {
    val certificateSha256 = certificates.first().encoded.sha256()
}

internal fun canonicalJksAlias(alias: String): String = alias.lowercase(Locale.ROOT)

private fun generateKey(config: SigningConfig): ByteArray = try {
    require(config.validityYears in 1..MySigner.MAX_VALIDITY_YEARS)
    GenerateSignKey("JKS").apply {
        setAlias(canonicalJksAlias(config.credentials.alias))
        setKeyPass(config.credentials.keyPass)
        setStorePass(config.credentials.storePass)
        setSigAlg("SHA256WithRSA")
        setKeyAlg("RSA")
        setKeySize(2048)
        setValidityDay(30 * 12 * config.validityYears)
        setCommonName(config.commonName)
        setOrganization(config.organization)
        setCountry(config.country)
    }.generateKey()
} catch (_: Exception) {
    throw IOException("Could not generate a signing key")
}

private const val MAX_JKS_BYTES = 16 * 1024 * 1024
private const val JKS_MAGIC = 0xFEEDFEED.toInt()
private const val JKS_DIGEST_SIZE = 20
private val legacyAliasLocales = listOf("tr", "az", "lt").map(Locale::forLanguageTag)

private class OpenedJks(
    val store: KeyStore,
    private val aliases: Map<String, String>,
    val keyEntryCount: Int
) {
    fun providerAlias(requested: String): String? {
        val canonical = canonicalJksAlias(requested)
        // Older generators applied locale-specific lowercasing before writing the alias.
        val legacy = legacyAliasLocales.map { requested.lowercase(it) }
        var match: String? = null
        for ((stored, providerAlias) in aliases) {
            if (canonicalJksAlias(stored) != canonical && stored !in legacy) continue
            // An exact spelling cannot override another key the saved alias previously selected.
            if (match != null) throw InvalidSigningKeyException()
            match = providerAlias
        }
        return match
    }
}

private fun readJksBytes(input: InputStream, checkActive: () -> Unit = {}): ByteArray {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        checkActive()
        val count = input.read(buffer)
        if (count < 0) return bytes.toByteArray()
        if (bytes.size() + count > MAX_JKS_BYTES) throw InvalidSigningKeyException()
        bytes.write(buffer, 0, count)
    }
}

private fun loadSigningKey(bytes: ByteArray, credentials: SigningCredentials): LoadedSigningKey =
    loadSigningKey(openJks(bytes, credentials.storePass), credentials)

private fun loadSigningKey(jks: OpenedJks, credentials: SigningCredentials): LoadedSigningKey {
    try {
        val alias = jks.providerAlias(credentials.alias) ?: throw InvalidSigningKeyException()
        val password = credentials.keyPass.toCharArray()
        val privateKey = try {
            jks.store.getKey(alias, password) as? PrivateKey ?: throw InvalidSigningKeyException()
        } finally {
            password.fill('\u0000')
        }
        val certificates = jks.store.getCertificateChain(alias)?.map { it as X509Certificate }
            .orEmpty()
        val publicKey = certificates.first().publicKey
        val algorithm = when (publicKey.algorithm.uppercase()) {
            "RSA" -> "SHA256withRSA"
            "EC", "ECDSA" -> "SHA256withECDSA"
            "DSA" -> if ((publicKey as DSAKey).params.q.bitLength() <= 160) "SHA1withDSA" else "SHA256withDSA"
            else -> throw InvalidSigningKeyException()
        }
        val challenge = "NeLuaJ Builder signing key validation".toByteArray()
        val proof = Signature.getInstance(algorithm).run {
            initSign(privateKey)
            update(challenge)
            sign()
        }
        val verified = Signature.getInstance(algorithm).run {
            initVerify(publicKey)
            update(challenge)
            verify(proof)
        }
        if (!verified) throw InvalidSigningKeyException()
        return LoadedSigningKey(privateKey, certificates)
    } catch (_: Exception) {
        throw InvalidSigningKeyException()
    }
}

private fun openJks(bytes: ByteArray, storePass: String): OpenedJks = try {
    val bodySize = bytes.size - JKS_DIGEST_SIZE
    require(bodySize >= 12)
    val digest = MessageDigest.getInstance("SHA-1")
    for (character in storePass) {
        digest.update((character.code ushr 8).toByte())
        digest.update(character.code.toByte())
    }
    digest.update("Mighty Aphrodite".toByteArray(Charsets.US_ASCII))
    digest.update(bytes, 0, bodySize)
    require(MessageDigest.isEqual(digest.digest(), bytes.copyOfRange(bodySize, bytes.size)))

    // Check lengths before the bundled parser uses them to allocate arrays.
    val input = DataInputStream(ByteArrayInputStream(bytes, 0, bodySize))
    require(input.readInt() == JKS_MAGIC)
    val version = input.readInt()
    require(version == 1 || version == 2)
    val entries = input.readInt()
    require(entries in 0..input.available() / 18)

    // The provider stores raw aliases but lowercases each lookup with the current locale.
    // Give it unique lowercase ASCII aliases in a private view of the already verified store.
    val view = ByteArrayOutputStream(bytes.size)
    val output = DataOutputStream(view)
    output.writeInt(JKS_MAGIC)
    output.writeInt(2)
    output.writeInt(entries)
    var copied = bodySize - input.available()
    fun copyToInputPosition() {
        val offset = bodySize - input.available()
        output.write(bytes, copied, offset - copied)
        copied = offset
    }
    fun readCertificate() {
        if (version == 1) {
            // Version 1 omits the certificate type expected by the provider.
            copyToInputPosition()
            output.writeUTF("X.509")
        } else {
            input.skipJksField(input.readUnsignedShort())
        }
        input.skipJksField(input.readInt())
    }
    val aliases = mutableMapOf<String, String>()
    var keyEntryCount = 0
    repeat(entries) { index ->
        val type = input.readInt()
        copyToInputPosition()
        val alias = input.readUTF()
        val providerAlias = "jks-entry-$index"
        require(aliases.put(alias, providerAlias) == null)
        output.writeUTF(providerAlias)
        copied = bodySize - input.available()
        input.readLong()
        when (type) {
            1 -> {
                keyEntryCount++
                input.skipJksField(input.readInt())
                val chainLength = input.readInt()
                require(chainLength in 0..input.available() / 4)
                repeat(chainLength) { readCertificate() }
            }
            2 -> readCertificate()
            else -> throw InvalidSigningKeyException()
        }
    }
    require(input.available() == 0)
    copyToInputPosition()
    output.write(bytes, bodySize, JKS_DIGEST_SIZE)
    val store = KeyStore.getInstance("JKS", JKSKeyStoreProvider()).apply {
        // Integrity was checked on the original bytes, before changing the provider view.
        load(view.toByteArray().inputStream(), null)
    }
    OpenedJks(store, aliases, keyEntryCount)
} catch (_: Exception) {
    throw InvalidSigningKeyException()
}

private fun DataInputStream.skipJksField(size: Int) {
    require(size in 0..available() && skipBytes(size) == size)
}

private fun ByteArray.sha256(): String = MessageDigest.getInstance("SHA-256")
    .digest(this).toHex()

private fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { source ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = source.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().toHex()
}

private fun ByteArray.toHex() = joinToString("") { "%02X".format(it) }

internal fun normalizeCertificateSha256(value: String): String {
    val normalized = value.filterNot { it == ':' || it.isWhitespace() }
    require(normalized.length == 64 && normalized.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }) {
        "Invalid signing certificate SHA-256"
    }
    return normalized.uppercase()
}

internal fun copySigningKey(keyFile: File, output: OutputStream) {
    require(keyFile.isFile && keyFile.length() > 0L) { "Signing key is unavailable" }
    keyFile.inputStream().use { input -> input.copyTo(output) }
    output.flush()
}
