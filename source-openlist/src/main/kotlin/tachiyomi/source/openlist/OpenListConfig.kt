package tachiyomi.source.openlist

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Everything the source needs to reach one OpenList server.
 *
 * A single source serves any number of mounts: a manga is addressed by its full path under the server, so the
 * configuration only has to describe the server itself.
 */
data class OpenListConfig(
    val serverUrl: String,
    val username: String,
    val password: String,
    /** Paths shown when browsing, one per line. Empty means the server root. */
    val libraries: List<String>,
    val allowSelfSignedCertificate: Boolean,
) {
    val isConfigured: Boolean
        get() = serverUrl.isNotBlank() && username.isNotBlank()
}

/**
 * Reads and writes [OpenListConfig] in the source's own preference file, which the app edits through the
 * source settings screen.
 */
class OpenListConfigStore(
    private val preferences: SharedPreferences,
) {

    fun get(): OpenListConfig = OpenListConfig(
        serverUrl = preferences.getString(KEY_SERVER_URL, "").orEmpty(),
        username = preferences.getString(KEY_USERNAME, "").orEmpty(),
        password = preferences.getString(KEY_PASSWORD, "").orEmpty(),
        libraries = preferences.getString(KEY_LIBRARIES, "").orEmpty()
            .lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toList(),
        allowSelfSignedCertificate = preferences.getBoolean(KEY_ALLOW_BAD_CERT, false),
    )

    fun set(config: OpenListConfig) {
        preferences.edit {
            putString(KEY_SERVER_URL, config.serverUrl)
            putString(KEY_USERNAME, config.username)
            putString(KEY_PASSWORD, config.password)
            putString(KEY_LIBRARIES, config.libraries.joinToString("\n"))
            putBoolean(KEY_ALLOW_BAD_CERT, config.allowSelfSignedCertificate)
        }
    }

    companion object {
        const val KEY_SERVER_URL = "openlist_server_url"
        const val KEY_USERNAME = "openlist_username"
        const val KEY_PASSWORD = "openlist_password"
        const val KEY_LIBRARIES = "openlist_libraries"
        const val KEY_ALLOW_BAD_CERT = "openlist_allow_bad_cert"
    }
}
