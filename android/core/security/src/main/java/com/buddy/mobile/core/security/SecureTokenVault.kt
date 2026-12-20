package com.buddy.mobile.core.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Short-lived customer authentication tokens held in the encrypted vault.
 */
data class AuthTokens(
    val accountId: String,
    val accessToken: String,
    val refreshToken: String,
    val accessTokenExpiresAtEpochMs: Long
)

/**
 * Abstraction over key-value secret storage so [SecureTokenVault] can be tested on JVM
 * while production builds use Android Keystore-backed [EncryptedSharedPreferences].
 */
interface EncryptedKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun getLong(key: String, defaultValue: Long = 0L): Long
    fun putLong(key: String, value: Long)
    fun remove(key: String)
    fun clear()
}

/**
 * Android Keystore + EncryptedSharedPreferences implementation of [EncryptedKeyValueStore].
 */
@Singleton
class AndroidEncryptedKeyValueStore @Inject constructor(
    @ApplicationContext context: Context
) : EncryptedKeyValueStore {

    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getLong(key: String, defaultValue: Long): Long = prefs.getLong(key, defaultValue)

    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_FILE_NAME = "buddy_secure_token_vault"
    }
}

/**
 * Pure-JVM thread-safe in-memory store for unit tests.
 */
class InMemoryEncryptedKeyValueStore : EncryptedKeyValueStore {
    private val strings = ConcurrentHashMap<String, String>()
    private val longs = ConcurrentHashMap<String, Long>()

    override fun getString(key: String): String? = strings[key]

    override fun putString(key: String, value: String) {
        strings[key] = value
    }

    override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue

    override fun putLong(key: String, value: Long) {
        longs[key] = value
    }

    override fun remove(key: String) {
        strings.remove(key)
        longs.remove(key)
    }

    override fun clear() {
        strings.clear()
        longs.clear()
    }
}

/**
 * Contract for managing short-lived auth tokens, ephemeral cloud AI session tokens,
 * and per-robot pairing secrets. Never stores raw Gemini API keys or admin secrets.
 */
interface TokenVault {
    fun saveAuthTokens(tokens: AuthTokens)
    fun getAuthTokens(): AuthTokens?
    fun getAccessToken(): String?
    fun getRefreshToken(): String?
    fun getActiveAccountId(): String?
    fun isAccessTokenExpired(nowEpochMs: Long = System.currentTimeMillis(), skewMs: Long = 30_000L): Boolean

    fun saveRobotSecret(accountId: String, robotId: String, secret: String)
    fun getRobotSecret(accountId: String, robotId: String): String?
    fun removeRobotSecret(accountId: String, robotId: String)

    fun saveCloudRobotId(accountId: String, robotUid: String, cloudRobotId: String) {}
    fun getCloudRobotId(accountId: String, robotUid: String): String? = null

    fun saveCloudAiSessionToken(accountId: String, token: String, expiresAtEpochMs: Long)
    fun getCloudAiSessionToken(accountId: String, nowEpochMs: Long = System.currentTimeMillis()): String?

    fun clearAuthSession()
    fun clearAll()
}

/**
 * Encrypted credential vault backed by Android Keystore in production.
 */
@Singleton
class SecureTokenVault @Inject constructor(
    private val store: EncryptedKeyValueStore
) : TokenVault {

    @Synchronized
    override fun saveAuthTokens(tokens: AuthTokens) {
        require(tokens.accountId.isNotBlank()) { "accountId must not be blank" }
        require(tokens.accessToken.isNotBlank()) { "accessToken must not be blank" }
        require(tokens.refreshToken.isNotBlank()) { "refreshToken must not be blank" }
        store.putString(KEY_ACCOUNT_ID, tokens.accountId)
        store.putString(KEY_ACCESS_TOKEN, tokens.accessToken)
        store.putString(KEY_REFRESH_TOKEN, tokens.refreshToken)
        store.putLong(KEY_ACCESS_EXPIRES_AT, tokens.accessTokenExpiresAtEpochMs)
    }

    @Synchronized
    override fun getAuthTokens(): AuthTokens? {
        val accountId = store.getString(KEY_ACCOUNT_ID) ?: return null
        val access = store.getString(KEY_ACCESS_TOKEN) ?: return null
        val refresh = store.getString(KEY_REFRESH_TOKEN) ?: return null
        val expiresAt = store.getLong(KEY_ACCESS_EXPIRES_AT, 0L)
        return AuthTokens(
            accountId = accountId,
            accessToken = access,
            refreshToken = refresh,
            accessTokenExpiresAtEpochMs = expiresAt
        )
    }

    @Synchronized
    override fun getAccessToken(): String? = store.getString(KEY_ACCESS_TOKEN)

    @Synchronized
    override fun getRefreshToken(): String? = store.getString(KEY_REFRESH_TOKEN)

    @Synchronized
    override fun getActiveAccountId(): String? = store.getString(KEY_ACCOUNT_ID)

    @Synchronized
    override fun isAccessTokenExpired(nowEpochMs: Long, skewMs: Long): Boolean {
        val expiresAt = store.getLong(KEY_ACCESS_EXPIRES_AT, 0L)
        if (expiresAt <= 0L) return true
        return nowEpochMs + skewMs >= expiresAt
    }

    @Synchronized
    override fun saveRobotSecret(accountId: String, robotId: String, secret: String) {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        require(robotId.isNotBlank()) { "robotId must not be blank" }
        require(secret.isNotBlank()) { "secret must not be blank" }
        store.putString(robotSecretKey(accountId, robotId), secret)
    }

    @Synchronized
    override fun getRobotSecret(accountId: String, robotId: String): String? {
        if (accountId.isBlank() || robotId.isBlank()) return null
        return store.getString(robotSecretKey(accountId, robotId))
    }

    @Synchronized
    override fun removeRobotSecret(accountId: String, robotId: String) {
        if (accountId.isBlank() || robotId.isBlank()) return
        store.remove(robotSecretKey(accountId, robotId))
        store.remove(cloudRobotIdKey(accountId, robotId))
    }

    @Synchronized
    override fun saveCloudRobotId(accountId: String, robotUid: String, cloudRobotId: String) {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        require(robotUid.isNotBlank()) { "robotUid must not be blank" }
        require(cloudRobotId.isNotBlank()) { "cloudRobotId must not be blank" }
        store.putString(cloudRobotIdKey(accountId, robotUid), cloudRobotId)
    }

    @Synchronized
    override fun getCloudRobotId(accountId: String, robotUid: String): String? {
        if (accountId.isBlank() || robotUid.isBlank()) return null
        return store.getString(cloudRobotIdKey(accountId, robotUid))
    }

    @Synchronized
    override fun saveCloudAiSessionToken(accountId: String, token: String, expiresAtEpochMs: Long) {
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        require(token.isNotBlank()) { "token must not be blank" }
        store.putString(cloudAiTokenKey(accountId), token)
        store.putLong(cloudAiExpiryKey(accountId), expiresAtEpochMs)
    }

    @Synchronized
    override fun getCloudAiSessionToken(accountId: String, nowEpochMs: Long): String? {
        if (accountId.isBlank()) return null
        val token = store.getString(cloudAiTokenKey(accountId)) ?: return null
        val expiresAt = store.getLong(cloudAiExpiryKey(accountId), 0L)
        if (expiresAt <= nowEpochMs) {
            store.remove(cloudAiTokenKey(accountId))
            store.remove(cloudAiExpiryKey(accountId))
            return null
        }
        return token
    }

    @Synchronized
    override fun clearAuthSession() {
        val accountId = store.getString(KEY_ACCOUNT_ID)
        store.remove(KEY_ACCOUNT_ID)
        store.remove(KEY_ACCESS_TOKEN)
        store.remove(KEY_REFRESH_TOKEN)
        store.remove(KEY_ACCESS_EXPIRES_AT)
        if (accountId != null) {
            store.remove(cloudAiTokenKey(accountId))
            store.remove(cloudAiExpiryKey(accountId))
        }
    }

    @Synchronized
    override fun clearAll() {
        store.clear()
    }

    private fun robotSecretKey(accountId: String, robotId: String): String =
        "robot_secret_${accountId}_$robotId"

    private fun cloudRobotIdKey(accountId: String, robotUid: String): String =
        "cloud_robot_id_${accountId}_$robotUid"

    private fun cloudAiTokenKey(accountId: String): String =
        "cloud_ai_token_$accountId"

    private fun cloudAiExpiryKey(accountId: String): String =
        "cloud_ai_expiry_$accountId"

    companion object {
        private const val KEY_ACCOUNT_ID = "auth_account_id"
        private const val KEY_ACCESS_TOKEN = "auth_access_token"
        private const val KEY_REFRESH_TOKEN = "auth_refresh_token"
        private const val KEY_ACCESS_EXPIRES_AT = "auth_access_expires_at"
    }
}
