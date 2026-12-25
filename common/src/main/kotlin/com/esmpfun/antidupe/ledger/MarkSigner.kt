package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signs owner marks with a secret only this server (or network) holds, so a mark written
 * anywhere else, by a creative-mode client, an item editor or a command, does not verify.
 *
 * The signature depends on the owner (and material for v2) alone. Anything per-item would stop
 * marked stacks merging. The first key signs; the rest only verify, so marks made before a key
 * change keep working and are re-signed the next time they are written.
 */
class MarkSigner(
    secrets: List<ByteArray>,
    val acceptV1: Boolean = true,
    private val flagUnknownKeysAsForged: Boolean = false,
    retiredKeyIds: Set<String> = emptySet()
) {

    enum class Verdict { VALID, FORGED, OTHER_KEY, RETIRED_KEY }

    private class Key(val id: String, secret: ByteArray) {
        val keySpec = SecretKeySpec(secret, ALGORITHM)
        val cache = ConcurrentHashMap<UUID, String>()
        val cacheV2 = ConcurrentHashMap<Pair<UUID, String>, String>()
    }

    private val ring: List<Key>
    private val retiredSet: Set<String>

    init {
        require(secrets.isNotEmpty()) { "no signing key" }
        ring = secrets.map { raw ->
            require(raw.size >= MIN_KEY_BYTES) { "signing key must be at least $MIN_KEY_BYTES bytes" }
            val copy = raw.copyOf()
            Key(idOf(copy), copy)
        }
        val activeIds = ring.mapTo(HashSet()) { it.id }
        retiredSet = retiredKeyIds
            .map { it.trim().lowercase() }
            .filter { it.length == KEY_ID_CHARS && it !in activeIds }
            .toSet()
    }

    val currentKeyId: String get() = ring.first().id

    val previousKeyCount: Int get() = ring.size - 1

    val previousKeyIds: List<String> get() = ring.drop(1).map { it.id }

    val retiredIds: Set<String> get() = retiredSet

    fun extractKeyId(signature: String): String? {
        val first = signature.indexOf(':')
        if (first != KEY_ID_CHARS) return null
        val id = signature.substring(0, first)
        return if (id.all { it in '0'..'9' || it in 'a'..'f' }) id else null
    }

    fun isV1Signature(signature: String): Boolean {
        val first = signature.indexOf(':')
        return first > 0 && signature.indexOf(':', first + 1) < 0 && looksSigned(signature, first)
    }

    internal fun sign(owner: UUID): String = ring.first().let { "${it.id}:${mac(it, owner)}" }

    /** Signs an owner mark bound to [material] so a signature cannot be replayed onto another item type. */
    fun sign(owner: UUID, material: Material): String =
        ring.first().let { "${it.id}:$FORMAT_V2_CHAR:${macV2(it, owner, material.name)}" }

    /** True when [signature] has valid v1 or v2 syntax and its key ID exists in this keyring. */
    internal fun hasMatchingKeyId(signature: String): Boolean {
        val first = signature.indexOf(':')
        if (first <= 0) return false
        val second = signature.indexOf(':', first + 1)
        val keyId = if (second < 0) {
            if (!acceptV1 || !looksSigned(signature, first)) return false
            signature.substring(0, first)
        } else {
            if (!looksSignedV2(signature, first, second)) return false
            signature.substring(0, first)
        }
        return ring.any { it.id == keyId }
    }

    fun verify(owner: UUID, signature: String): Verdict {
        val split = signature.indexOf(':')
        if (split <= 0) return Verdict.FORGED
        // Only a well-formed signature can come from another server's key; anything else was
        // written by hand and must not pass as one to dodge the faked-mark alert.
        if (!looksSigned(signature, split)) return Verdict.FORGED
        val keyId = signature.substring(0, split)
        val matching = ring.filter { it.id == keyId }
        if (matching.isEmpty()) {
            return when {
                keyId in retiredSet -> Verdict.RETIRED_KEY
                flagUnknownKeysAsForged -> Verdict.FORGED
                else -> Verdict.OTHER_KEY
            }
        }
        val given = signature.substring(split + 1).toByteArray(Charsets.US_ASCII)
        for (key in matching) {
            val cached = key.cache[owner]
            val candidate = cached ?: computeMac(key, owner)
            if (MessageDigest.isEqual(candidate.toByteArray(Charsets.US_ASCII), given)) {
                if (cached == null) cachePut(key.cache, owner, candidate)
                return Verdict.VALID
            }
        }
        return Verdict.FORGED
    }

    /** Verifies a material-bound v2 signature, or falls back to legacy v1 when allowed. */
    fun verify(owner: UUID, material: Material, signature: String): Verdict {
        val first = signature.indexOf(':')
        if (first <= 0) return Verdict.FORGED
        val second = signature.indexOf(':', first + 1)
        if (second < 0) {
            val verdict = verify(owner, signature)
            // A real mark in the old format is not trusted here, but nobody faked it either.
            return if (verdict == Verdict.VALID && !acceptV1) Verdict.RETIRED_KEY else verdict
        }
        if (!looksSignedV2(signature, first, second)) return Verdict.FORGED
        val keyId = signature.substring(0, first)
        val matching = ring.filter { it.id == keyId }
        if (matching.isEmpty()) {
            return when {
                keyId in retiredSet -> Verdict.RETIRED_KEY
                flagUnknownKeysAsForged -> Verdict.FORGED
                else -> Verdict.OTHER_KEY
            }
        }
        val materialName = material.name
        val cacheKey = owner to materialName
        val given = signature.substring(second + 1).toByteArray(Charsets.US_ASCII)
        for (key in matching) {
            val cached = key.cacheV2[cacheKey]
            val candidate = cached ?: computeMacV2(key, owner, materialName)
            if (MessageDigest.isEqual(candidate.toByteArray(Charsets.US_ASCII), given)) {
                if (cached == null) cachePut(key.cacheV2, cacheKey, candidate)
                return Verdict.VALID
            }
        }
        return Verdict.FORGED
    }

    private fun looksSigned(signature: String, split: Int): Boolean {
        if (split != KEY_ID_CHARS || signature.length != split + 1 + MAC_CHARS) return false
        for (i in 0 until split) if (signature[i] !in '0'..'9' && signature[i] !in 'a'..'f') return false
        for (i in split + 1 until signature.length) {
            val c = signature[i]
            if (c !in 'A'..'Z' && c !in 'a'..'z' && c !in '0'..'9' && c != '-' && c != '_') return false
        }
        return true
    }

    private fun looksSignedV2(signature: String, first: Int, second: Int): Boolean {
        if (first != KEY_ID_CHARS || second != first + 2) return false
        if (signature[first + 1] != FORMAT_V2_CHAR) return false
        if (signature.length != second + 1 + MAC_CHARS) return false
        for (i in 0 until first) if (signature[i] !in '0'..'9' && signature[i] !in 'a'..'f') return false
        for (i in second + 1 until signature.length) {
            val c = signature[i]
            if (c !in 'A'..'Z' && c !in 'a'..'z' && c !in '0'..'9' && c != '-' && c != '_') return false
        }
        return true
    }

    /** True for a valid signature made with an older key, which should be rewritten. */
    fun isOutdated(signature: String): Boolean = !signature.startsWith(currentKeyId + ":")

    /** True for a valid signature made with an older key or the pre-material-bound format. */
    fun isOutdatedMaterialBound(signature: String): Boolean = !signature.startsWith("$currentKeyId:$FORMAT_V2_CHAR:")

    private fun <K : Any> cachePut(cache: ConcurrentHashMap<K, String>, key: K, value: String) {
        if (cache.size >= MAX_CACHED) cache.clear()
        cache[key] = value
    }

    private fun computeMac(key: Key, owner: UUID): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(key.keySpec)
        val raw = mac.doFinal((DOMAIN + owner.toString()).toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.copyOf(MAC_BYTES))
    }

    private fun computeMacV2(key: Key, owner: UUID, materialName: String): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(key.keySpec)
        val raw = mac.doFinal(("$DOMAIN_V2$owner|$materialName").toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.copyOf(MAC_BYTES))
    }

    private fun mac(key: Key, owner: UUID): String {
        key.cache[owner]?.let { return it }
        return computeMac(key, owner).also { cachePut(key.cache, owner, it) }
    }

    private fun macV2(key: Key, owner: UUID, materialName: String): String {
        val cacheKey = owner to materialName
        key.cacheV2[cacheKey]?.let { return it }
        return computeMacV2(key, owner, materialName).also { cachePut(key.cacheV2, cacheKey, it) }
    }

    companion object {
        private const val ALGORITHM = "HmacSHA256"
        internal const val MIN_KEY_BYTES = 16
        // Bumping this invalidates every mark, so it only changes with the mark format.
        private const val DOMAIN = "adp-owner-mark-v1|"
        private const val DOMAIN_V2 = "adp-owner-mark-v2|"
        private const val FORMAT_V2_CHAR = '2'
        // 96 bits: a guessed signature is right once in 2^96 tries.
        private const val MAC_BYTES = 12
        /** 12 bytes in unpadded base64. */
        private const val MAC_CHARS = 16
        private const val KEY_ID_CHARS = 4
        private const val MAX_CACHED = 50_000

        /** Four hex characters naming a key without revealing anything about it. */
        fun idOf(secret: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(secret).copyOf(2).joinToString("") { "%02x".format(it) }

        fun newSecret(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
    }
}

/**
 * The key file, `plugins/BetterAntiDupe/mark-signing.key`. Plain `name=value` lines so an admin
 * can copy it between servers; the secrets never go into config.yml, which gets pasted around.
 */
class MarkKeyFile(private val file: File) {

    /** What to do with unsigned marks, decided once when the file is created. */
    enum class LegacyMarks { ACCEPT, IGNORE }

    class Contents(
        val keys: List<ByteArray>,
        val legacyMarks: LegacyMarks,
        val created: String,
        val acceptV1: Boolean = true,
        val previousAddedAt: Map<String, String> = emptyMap(),
        val retiredKeyIds: Set<String> = emptySet()
    )

    fun exists(): Boolean = file.isFile

    fun load(logger: Logger? = null): Contents? {
        if (!file.isFile) return null
        warnIfLoosePermissions(logger)
        var primary: ByteArray? = null
        var corruptPrimary = false
        val previous = ArrayList<ByteArray>()
        val previousAddedAt = LinkedHashMap<String, String>()
        val retiredKeyIds = LinkedHashSet<String>()
        var legacy = LegacyMarks.ACCEPT
        var acceptV1 = true
        var created = ""
        for ((index, raw) in file.readLines().withIndex()) {
            val lineNumber = index + 1
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq <= 0) {
                logger?.warning("[Marks] Line $lineNumber of ${file.path} is not a 'name=value' entry and was skipped.")
                continue
            }
            val name = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            when (name) {
                "key" -> {
                    val (decoded, error) = decodeKey(value)
                    if (decoded == null) {
                        corruptPrimary = true
                        logger?.warning("[Marks] Line $lineNumber of ${file.path} has an invalid 'key=' entry ($error) and was skipped.")
                    } else if (primary == null) {
                        primary = decoded
                    } else {
                        logger?.warning("[Marks] Line $lineNumber of ${file.path} has a second 'key=' entry; keeping the first as active and treating this one as previous.")
                        previous.add(decoded)
                    }
                }
                "previous" -> {
                    val (decoded, error) = decodeKey(value)
                    if (decoded == null) {
                        logger?.warning("[Marks] Line $lineNumber of ${file.path} has an invalid 'previous=' entry ($error) and was skipped. Items signed with that key will not verify until fixed.")
                    } else {
                        previous.add(decoded)
                    }
                }
                "previous-added" -> {
                    val colon = value.indexOf(':')
                    if (colon > 0) {
                        val id = value.substring(0, colon).trim().lowercase()
                        val ts = value.substring(colon + 1).trim()
                        if (id.length == 4 && ts.isNotEmpty()) previousAddedAt[id] = ts
                    }
                }
                "retired-id" -> {
                    val id = value.trim().lowercase()
                    if (id.length == 4 && id.all { it in '0'..'9' || it in 'a'..'f' }) {
                        retiredKeyIds.add(id)
                    }
                }
                "legacy-marks" -> when {
                    value.equals("ACCEPT", true) -> legacy = LegacyMarks.ACCEPT
                    value.equals("IGNORE", true) -> legacy = LegacyMarks.IGNORE
                    else -> {
                        logger?.warning("[Marks] Line $lineNumber of ${file.path} has an unrecognized legacy-marks='$value' (expected ACCEPT or IGNORE); using IGNORE for safety.")
                        legacy = LegacyMarks.IGNORE
                    }
                }
                "v1-marks" -> when {
                    value.equals("ACCEPT", true) -> acceptV1 = true
                    value.equals("IGNORE", true) -> acceptV1 = false
                    else -> {
                        logger?.warning("[Marks] Line $lineNumber of ${file.path} has an unrecognized v1-marks='$value' (expected ACCEPT or IGNORE); using IGNORE for safety.")
                        acceptV1 = false
                    }
                }
                "created" -> created = value
            }
        }
        val active = primary
        if (active == null) {
            if (corruptPrimary || previous.isNotEmpty()) {
                logger?.warning("[Marks] ${file.path} is missing a valid active 'key=' entry; refusing to promote a previous key.")
            } else {
                logger?.warning("[Marks] ${file.path} does not contain a 'key=' entry.")
            }
            return null
        }
        return Contents(
            keys = listOf(active) + previous,
            legacyMarks = legacy,
            created = created,
            acceptV1 = acceptV1,
            previousAddedAt = previousAddedAt,
            retiredKeyIds = retiredKeyIds
        )
    }

    private fun warnIfLoosePermissions(logger: Logger?) {
        if (logger == null) return
        val perms = try {
            Files.getPosixFilePermissions(file.toPath())
        } catch (_: Exception) {
            return
        }
        val loose = perms.any { it.name.startsWith("GROUP_") || it.name.startsWith("OTHERS_") }
        if (loose) {
            val mode = PosixFilePermissions.toString(perms)
            logger.warning(
                "[Marks] ${file.path} is readable or writable by other users on this machine ($mode)." +
                    " Anyone with this secret can fake owner marks. Tighten it with: chmod 600 ${file.path}"
            )
        }
    }

    private fun decodeKey(value: String): Pair<ByteArray?, String> {
        val bytes = try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            return null to "not valid Base64"
        }
        if (bytes.size < MarkSigner.MIN_KEY_BYTES) {
            return null to "too short (${bytes.size} bytes; keys must be at least ${MarkSigner.MIN_KEY_BYTES} bytes)"
        }
        return bytes to ""
    }

    fun save(contents: Contents) {
        val parent = file.parentFile
        parent?.mkdirs()
        val encoder = Base64.getEncoder()
        val text = buildString {
            appendLine("# The secret that signs owner marks. Keep it private: anyone who has it can fake marks.")
            appendLine("# If this server shares items with others (for example through an inventory sync plugin),")
            appendLine("# copy this file to each of them. Servers sharing a Redis database share it automatically.")
            appendLine("# Never delete it: marks signed with a lost key stop counting.")
            appendLine("created=${contents.created.ifEmpty { Instant.now().toString() }}")
            appendLine("legacy-marks=${contents.legacyMarks}")
            appendLine("v1-marks=${if (contents.acceptV1) "ACCEPT" else "IGNORE"}")
            contents.keys.forEachIndexed { i, key ->
                appendLine("${if (i == 0) "key" else "previous"}=${encoder.encodeToString(key)}")
            }
            for ((keyId, addedAt) in contents.previousAddedAt) {
                appendLine("previous-added=$keyId:$addedAt")
            }
            for (retiredId in contents.retiredKeyIds.sorted()) {
                appendLine("retired-id=$retiredId")
            }
        }
        val dirPath = (parent ?: File(".")).toPath()
        val tmpPath = try {
            Files.createTempFile(
                dirPath,
                file.name + ".",
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            )
        } catch (_: UnsupportedOperationException) {
            Files.createTempFile(dirPath, file.name + ".", ".tmp")
        }
        try {
            Files.writeString(tmpPath, text, Charsets.UTF_8)
            restrict(tmpPath.toFile())
            try {
                Files.move(
                    tmpPath,
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpPath, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(tmpPath) }
        }
    }

    /** Owner read and write only, where the file system supports it. */
    private fun restrict(f: File) {
        try {
            Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString("rw-------"))
        } catch (_: Exception) {
            // Windows and some network storage have no POSIX permissions.
        }
    }
}

/** Loads or creates the key file and, on a shared backend, adopts the key every server uses. */
object MarkKeyring {

    class Loaded(
        val signer: MarkSigner,
        val legacyMarks: MarkKeyFile.LegacyMarks,
        val created: Boolean,
        val adopted: Boolean,
        val retiredOnLoad: List<String> = emptyList()
    )

    data class RotateResult(
        val signer: MarkSigner,
        val newKeyId: String,
        val previousKeyId: String
    )

    sealed class RetireResult {
        class Retired(val signer: MarkSigner, val retiredKeyId: String) : RetireResult()
        class Rejected(val reason: String) : RetireResult()
    }

    private const val FILE_NAME = "mark-signing.key"
    private const val SHARED_NAME = "mark-signing-key"
    internal const val SHARED_KEYRING_NAME = "mark-signing-keyring"

    /** What every server on a shared database does with marks from before signing. */
    internal class SharedPolicy(val legacyMarks: MarkKeyFile.LegacyMarks, val acceptV1: Boolean)

    /** Null when the keyring was written by a version that did not share this. */
    internal fun readPolicy(keyringJson: String?): SharedPolicy? {
        if (keyringJson.isNullOrBlank()) return null
        val obj = runCatching { org.json.JSONObject(keyringJson) }.getOrNull() ?: return null
        val legacy = when (obj.optString("legacyMarks", "")) {
            "ACCEPT" -> MarkKeyFile.LegacyMarks.ACCEPT
            "IGNORE" -> MarkKeyFile.LegacyMarks.IGNORE
            else -> return null
        }
        return SharedPolicy(legacy, obj.optBoolean("acceptV1", legacy == MarkKeyFile.LegacyMarks.ACCEPT))
    }

    /** The first server's [policy] stays in place when another one with its own setting writes the keyring. */
    private suspend fun writeKeyring(storage: LedgerStorage, contents: MarkKeyFile.Contents, policy: SharedPolicy?) =
        storage.writeSharedValue(SHARED_KEYRING_NAME, serializeKeyring(contents, policy))

    internal fun serializeKeyring(
        contents: MarkKeyFile.Contents,
        policy: SharedPolicy? = SharedPolicy(contents.legacyMarks, contents.acceptV1)
    ): String {
        val encoder = Base64.getEncoder()
        val obj = org.json.JSONObject()
        obj.put("active", encoder.encodeToString(contents.keys.first()))
        val prevArr = org.json.JSONArray()
        for (k in contents.keys.drop(1)) {
            val id = MarkSigner.idOf(k)
            val entry = org.json.JSONObject()
                .put("key", encoder.encodeToString(k))
            contents.previousAddedAt[id]?.let { entry.put("addedAt", it) }
            prevArr.put(entry)
        }
        obj.put("previous", prevArr)
        val retiredArr = org.json.JSONArray()
        contents.retiredKeyIds.sorted().forEach { retiredArr.put(it) }
        obj.put("retired", retiredArr)
        if (policy != null) {
            obj.put("legacyMarks", policy.legacyMarks.name)
            obj.put("acceptV1", policy.acceptV1)
        }
        return obj.toString()
    }

    internal fun mergeRemoteKeyring(
        local: MarkKeyFile.Contents,
        remoteJson: String?,
        remoteActiveFallback: String? = null,
        localJustCreated: Boolean = false
    ): Pair<MarkKeyFile.Contents, Boolean> {
        val decoder = Base64.getDecoder()
        fun decodeValid(b64: String?): ByteArray? =
            if (b64.isNullOrBlank()) null
            else runCatching { decoder.decode(b64) }.getOrNull()?.takeIf { it.size >= MarkSigner.MIN_KEY_BYTES }

        var changed = false
        val mergedRetired = LinkedHashSet(local.retiredKeyIds)
        val mergedAddedAt = LinkedHashMap(local.previousAddedAt)
        val mergedPrevious = ArrayList<ByteArray>()
        val seenIds = HashSet<String>()

        var active = local.keys.first()
        var remoteActive: ByteArray? = null
        val remotePrevious = ArrayList<Pair<ByteArray, String?>>()

        if (!remoteJson.isNullOrBlank()) {
            val obj = runCatching { org.json.JSONObject(remoteJson) }.getOrNull()
            if (obj != null) {
                remoteActive = decodeValid(obj.optString("active", ""))
                obj.optJSONArray("retired")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val id = arr.optString(i, "").trim().lowercase()
                        if (id.length == 4 && mergedRetired.add(id)) changed = true
                    }
                }
                obj.optJSONArray("previous")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val entry = arr.optJSONObject(i) ?: continue
                        val bytes = decodeValid(entry.optString("key", "")) ?: continue
                        val addedAt = entry.optString("addedAt", "").takeIf { it.isNotBlank() }
                        remotePrevious.add(bytes to addedAt)
                    }
                }
            }
        }
        if (remoteActive == null) remoteActive = decodeValid(remoteActiveFallback)
        if (remoteActive != null && !remoteActive.contentEquals(active)) {
            val oldActive = active
            active = remoteActive
            seenIds.add(MarkSigner.idOf(active))
            val oldId = MarkSigner.idOf(oldActive)
            // A key made moments ago has signed nothing, so there is nothing to keep it for.
            if (!localJustCreated && oldId !in mergedRetired && seenIds.add(oldId)) {
                mergedPrevious.add(oldActive)
                mergedAddedAt.putIfAbsent(oldId, Instant.now().toString())
            }
            changed = true
        } else {
            seenIds.add(MarkSigner.idOf(active))
        }

        for (k in local.keys.drop(1)) {
            val id = MarkSigner.idOf(k)
            if (id in mergedRetired) {
                changed = true
                continue
            }
            if (seenIds.add(id)) mergedPrevious.add(k)
        }
        for ((k, addedAt) in remotePrevious) {
            val id = MarkSigner.idOf(k)
            if (id in mergedRetired) continue
            if (seenIds.add(id)) {
                mergedPrevious.add(k)
                changed = true
            }
            if (addedAt != null && !mergedAddedAt.containsKey(id)) {
                mergedAddedAt[id] = addedAt
                changed = true
            }
        }
        // Drop timestamps for keys no longer in previous.
        val activePrevIds = mergedPrevious.mapTo(HashSet()) { MarkSigner.idOf(it) }
        mergedAddedAt.keys.retainAll(activePrevIds)
        mergedRetired.remove(MarkSigner.idOf(active))
        val policy = if (localJustCreated) readPolicy(remoteJson) else null

        return MarkKeyFile.Contents(
            keys = listOf(active) + mergedPrevious,
            legacyMarks = policy?.legacyMarks ?: local.legacyMarks,
            created = local.created,
            acceptV1 = policy?.acceptV1 ?: local.acceptV1,
            previousAddedAt = mergedAddedAt,
            retiredKeyIds = mergedRetired
        ) to changed
    }

    internal fun applyGraceRetirement(
        contents: MarkKeyFile.Contents,
        graceDays: Int,
        now: Instant = Instant.now()
    ): Pair<MarkKeyFile.Contents, List<String>> {
        if (graceDays <= 0 || contents.keys.size <= 1) return contents to emptyList()
        val cutoff = now.minusSeconds(graceDays.toLong() * 86_400L)
        val kept = ArrayList<ByteArray>()
        val retiredNow = ArrayList<String>()
        val nextRetired = LinkedHashSet(contents.retiredKeyIds)
        val nextAdded = LinkedHashMap(contents.previousAddedAt)
        for (key in contents.keys.drop(1)) {
            val id = MarkSigner.idOf(key)
            val added = contents.previousAddedAt[id]?.let { runCatching { Instant.parse(it) }.getOrNull() }
            if (added != null && added.isBefore(cutoff)) {
                nextRetired.add(id)
                nextAdded.remove(id)
                retiredNow.add(id)
            } else {
                kept.add(key)
            }
        }
        if (retiredNow.isEmpty()) return contents to emptyList()
        return MarkKeyFile.Contents(
            keys = listOf(contents.keys.first()) + kept,
            legacyMarks = contents.legacyMarks,
            created = contents.created,
            acceptV1 = contents.acceptV1,
            previousAddedAt = nextAdded,
            retiredKeyIds = nextRetired
        ) to retiredNow
    }

    suspend fun load(
        dataFolder: File,
        storage: LedgerStorage,
        logger: Logger,
        acceptV1Override: Boolean? = null,
        flagUnknownKeysAsForged: Boolean = false,
        graceDays: Int = 0
    ): Loaded {
        val rawFile = File(dataFolder, FILE_NAME)
        val keyFile = MarkKeyFile(rawFile)
        var contents = keyFile.load(logger)
        var created = false
        if (contents == null) {
            if (keyFile.exists()) {
                // Unreadable rather than missing: keep it for the admin instead of overwriting it.
                val kept = File(dataFolder, "$FILE_NAME.unreadable-${System.currentTimeMillis()}")
                try {
                    Files.move(rawFile.toPath(), kept.toPath())
                    logger.warning("[Marks] $FILE_NAME could not be read (see warnings above for the exact line)," +
                        " so a new key was made and the old file was kept as ${kept.name}." +
                        " Items signed with the old key count as unmarked until you fix and restore it.")
                } catch (e: Exception) {
                    logger.warning("[Marks] $FILE_NAME could not be read and could not be backed up to ${kept.name}: ${e.message}. Refusing to overwrite it.")
                    throw IllegalStateException("Could not back up unreadable $FILE_NAME", e)
                }
            }
            // A server that already recorded items has unsigned and v1 marks out in the world worth trusting;
            // a new one cannot, so any unsigned or v1 mark there was made by hand.
            val hadHistory = storage.getTrackedPlayers().isNotEmpty()
            contents = MarkKeyFile.Contents(
                listOf(MarkSigner.newSecret()),
                if (hadHistory) MarkKeyFile.LegacyMarks.ACCEPT else MarkKeyFile.LegacyMarks.IGNORE,
                "",
                acceptV1 = hadHistory
            )
            keyFile.save(contents)
            contents = keyFile.load(logger) ?: contents
            created = true
        }

        val encoder = Base64.getEncoder()
        val localB64 = encoder.encodeToString(contents.keys.first())
        val shared = storage.sharedSecret(SHARED_NAME, localB64)
        val remoteKeyring = storage.readSharedValue(SHARED_KEYRING_NAME)
        val (merged, adopted) = mergeRemoteKeyring(
            contents, remoteKeyring, remoteActiveFallback = shared.takeIf { it != localB64 }, localJustCreated = created
        )
        contents = merged
        if (shared != localB64 && !adopted) {
            logger.warning("[Marks] The shared signing key '$SHARED_NAME' in the database is not valid Base64" +
                " or is shorter than ${MarkSigner.MIN_KEY_BYTES} bytes, so this server is keeping its own key." +
                " Fix or remove '$SHARED_NAME' in your shared storage and restart to sync keys.")
        }

        val (afterGrace, retiredOnLoad) = applyGraceRetirement(contents, graceDays)
        contents = afterGrace
        if (adopted || retiredOnLoad.isNotEmpty()) {
            keyFile.save(contents)
        }
        if (retiredOnLoad.isNotEmpty()) {
            logger.info("[Marks] Auto-retired ${retiredOnLoad.size} signing key(s) past grace period (${graceDays}d): ${retiredOnLoad.joinToString(", ")}")
        }
        val sharedPolicy = readPolicy(remoteKeyring)
        // A server that just joined only guessed its own policy, so it leaves that to the others.
        val ownPolicy = if (created && adopted) null else SharedPolicy(contents.legacyMarks, contents.acceptV1)
        if (remoteKeyring == null || retiredOnLoad.isNotEmpty() || (sharedPolicy == null && ownPolicy != null)) {
            runCatching { writeKeyring(storage, contents, sharedPolicy ?: ownPolicy) }
        }
        val effectiveAcceptV1 = acceptV1Override ?: contents.acceptV1
        return Loaded(
            MarkSigner(
                contents.keys,
                acceptV1 = effectiveAcceptV1,
                flagUnknownKeysAsForged = flagUnknownKeysAsForged,
                retiredKeyIds = contents.retiredKeyIds
            ),
            contents.legacyMarks,
            created,
            adopted,
            retiredOnLoad
        )
    }

    /** Another server may have changed the shared keys since this one last read them. */
    private suspend fun withSharedKeys(
        local: MarkKeyFile.Contents,
        storage: LedgerStorage
    ): Pair<MarkKeyFile.Contents, SharedPolicy> {
        val remote = storage.readSharedValue(SHARED_KEYRING_NAME)
        val merged = mergeRemoteKeyring(local, remote, remoteActiveFallback = storage.readSharedValue(SHARED_NAME)).first
        return merged to (readPolicy(remote) ?: SharedPolicy(local.legacyMarks, local.acceptV1))
    }

    suspend fun rotate(
        dataFolder: File,
        storage: LedgerStorage,
        logger: Logger,
        acceptV1Override: Boolean? = null,
        flagUnknownKeysAsForged: Boolean = false
    ): RotateResult {
        val keyFile = MarkKeyFile(File(dataFolder, FILE_NAME))
        val local = keyFile.load(logger)
            ?: throw IllegalStateException("$FILE_NAME is missing or unreadable")
        val (current, policy) = withSharedKeys(local, storage)
        val oldActive = current.keys.first()
        val oldId = MarkSigner.idOf(oldActive)
        val takenIds = current.keys.mapTo(HashSet(current.retiredKeyIds)) { MarkSigner.idOf(it) }
        val newActive = generateSequence { MarkSigner.newSecret() }.first { MarkSigner.idOf(it) !in takenIds }
        val newId = MarkSigner.idOf(newActive)
        val nowIso = Instant.now().toString()
        val nextAddedAt = LinkedHashMap(current.previousAddedAt).apply { put(oldId, nowIso) }
        val nextRetired = LinkedHashSet(current.retiredKeyIds).apply { remove(oldId); remove(newId) }
        val updated = MarkKeyFile.Contents(
            keys = listOf(newActive) + current.keys.filterNot { it.contentEquals(newActive) },
            legacyMarks = current.legacyMarks,
            created = current.created,
            acceptV1 = current.acceptV1,
            previousAddedAt = nextAddedAt,
            retiredKeyIds = nextRetired
        )
        keyFile.save(updated)
        val encoder = Base64.getEncoder()
        storage.writeSharedValue(SHARED_NAME, encoder.encodeToString(newActive))
        writeKeyring(storage, updated, policy)
        val signer = MarkSigner(
            updated.keys,
            acceptV1 = acceptV1Override ?: updated.acceptV1,
            flagUnknownKeysAsForged = flagUnknownKeysAsForged,
            retiredKeyIds = updated.retiredKeyIds
        )
        logger.info("[Marks] Rotated signing key: $oldId -> $newId (old key kept for verification)")
        return RotateResult(signer, newId, oldId)
    }

    suspend fun retire(
        dataFolder: File,
        storage: LedgerStorage,
        logger: Logger,
        keyId: String,
        acceptV1Override: Boolean? = null,
        flagUnknownKeysAsForged: Boolean = false
    ): RetireResult {
        val normalized = keyId.trim().lowercase()
        val keyFile = MarkKeyFile(File(dataFolder, FILE_NAME))
        val local = keyFile.load(logger)
            ?: return RetireResult.Rejected("$FILE_NAME is missing or unreadable.")
        val (current, policy) = withSharedKeys(local, storage)
        val activeId = MarkSigner.idOf(current.keys.first())
        if (normalized == activeId) {
            return RetireResult.Rejected("Cannot retire the active signing key ($activeId). Rotate first.")
        }
        val previous = current.keys.drop(1)
        val remaining = previous.filterNot { MarkSigner.idOf(it) == normalized }
        if (remaining.size == previous.size) {
            return RetireResult.Rejected("Key '$normalized' is not an active previous key.")
        }
        val nextAdded = LinkedHashMap(current.previousAddedAt).apply { remove(normalized) }
        val nextRetired = LinkedHashSet(current.retiredKeyIds).apply { add(normalized) }
        val updated = MarkKeyFile.Contents(
            keys = listOf(current.keys.first()) + remaining,
            legacyMarks = current.legacyMarks,
            created = current.created,
            acceptV1 = current.acceptV1,
            previousAddedAt = nextAdded,
            retiredKeyIds = nextRetired
        )
        keyFile.save(updated)
        writeKeyring(storage, updated, policy)
        val signer = MarkSigner(
            updated.keys,
            acceptV1 = acceptV1Override ?: updated.acceptV1,
            flagUnknownKeysAsForged = flagUnknownKeysAsForged,
            retiredKeyIds = updated.retiredKeyIds
        )
        logger.info("[Marks] Retired signing key $normalized; marks signed with it now report RETIRED_KEY.")
        return RetireResult.Retired(signer, normalized)
    }
}
