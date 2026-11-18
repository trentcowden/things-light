package com.trentcowden.things.storage

import com.trentcowden.things.cloud.CloudAccount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File

/** On disk: the email in plain text; the password and history key sealed with [TokenCipher]. */
@Serializable
private data class StoredConfig(
    val email: String? = null,
    val sealedPassword: String? = null,
    /** Things Cloud history key: reads and writes the whole account, so sealed like the password. */
    val sealedHistoryKey: String? = null,
    /** Project the tool opens to; null = the default (see homeProject). */
    val homeProject: String? = null,
)

/**
 * The Things account the tool signs in to Things Cloud with. The password and history key
 * are sealed with the Android Keystore (as in audiobookshelf-light), so a copy of the tool's
 * files alone doesn't reveal them. All access is synchronized: sync runs on background threads.
 */
object ConfigStore {
    /** 2: Things Cloud account (1 held the relay's address and token). */
    private const val VERSION = 2
    private var cipher: TokenCipher? = null
    private var file: VersionedJsonFile<StoredConfig>? = null
    private var loaded = false
    private var emailValue: String? = null
    private var passwordValue: String? = null
    private var historyKeyValue: String? = null
    private var homeProjectValue: String? = null
    private val _accountVersion = MutableStateFlow(0)

    /** Bumped when the email or password changes, so screens showing sign-in state redraw. */
    val accountVersion: StateFlow<Int> = _accountVersion.asStateFlow()

    fun init(filesDir: File, tokenCipher: TokenCipher = KeystoreTokenCipher()) = synchronized(this) {
        if (file != null) return@synchronized
        cipher = tokenCipher
        file = VersionedJsonFile(File(filesDir, "config.json"), StoredConfig.serializer(), VERSION, ::migrate)
    }

    /** From version 1 keep only the home project: the relay's token means nothing to Things Cloud. */
    private fun migrate(fromVersion: Int, data: JsonElement): JsonElement? =
        if (fromVersion == 1 && data is JsonObject) JsonObject(data.filterKeys { it == "homeProject" }) else null

    private fun load() {
        if (loaded) return
        val stored = file?.read()
        emailValue = stored?.email?.takeIf { it.isNotBlank() }
        passwordValue = stored?.sealedPassword?.let { cipher?.open(it) }
        historyKeyValue = stored?.sealedHistoryKey?.let { cipher?.open(it) }
        homeProjectValue = stored?.homeProject
        loaded = true
    }

    val homeProject: String? get() = synchronized(this) { load(); homeProjectValue }

    fun setHomeProject(uuid: String?) = synchronized(this) {
        load()
        homeProjectValue = uuid
        persist()
    }

    val email: String? get() = synchronized(this) { load(); emailValue }

    /** An email and password are set. */
    val hasAccount: Boolean get() = synchronized(this) { load(); !emailValue.isNullOrEmpty() && !passwordValue.isNullOrEmpty() }

    /** What the Things Cloud client needs, or null until signed in. */
    val account: CloudAccount?
        get() = synchronized(this) {
            load()
            val email = emailValue ?: return null
            val password = passwordValue?.takeIf { it.isNotEmpty() } ?: return null
            CloudAccount(email, password, historyKeyValue)
        }

    fun setEmail(email: String) = synchronized(this) {
        load()
        val new = email.trim().takeIf { it.isNotEmpty() }
        if (new != emailValue) historyKeyValue = null
        emailValue = new
        persist()
        _accountVersion.value++
    }

    fun setPassword(password: String) = synchronized(this) {
        load()
        passwordValue = password.takeIf { it.isNotEmpty() }
        historyKeyValue = null // sign in again with it
        persist()
        _accountVersion.value++
    }

    fun setHistoryKey(key: String?) = synchronized(this) {
        load()
        historyKeyValue = key
        persist()
    }

    private fun persist() {
        file?.write(
            StoredConfig(
                email = emailValue,
                sealedPassword = passwordValue?.let { cipher?.seal(it) },
                sealedHistoryKey = historyKeyValue?.let { cipher?.seal(it) },
                homeProject = homeProjectValue,
            ),
        )
    }

    /** Test hook: forget the in-memory state so the next read comes from disk. */
    internal fun resetForTest() = synchronized(this) {
        file = null
        cipher = null
        loaded = false
        emailValue = null
        passwordValue = null
        historyKeyValue = null
        homeProjectValue = null
    }
}
