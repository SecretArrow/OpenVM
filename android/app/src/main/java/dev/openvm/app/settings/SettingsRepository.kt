package dev.openvm.app.settings

import android.content.Context
import dev.openvm.app.config.ConfigKeys
import dev.openvm.app.config.OpenVmConfig
import java.net.URI

/**
 * Minimal read/write abstraction over the persisted settings so the mapping
 * logic can be unit-tested on the plain JVM (no Android runtime required).
 *
 * The production implementation is [SharedPreferencesPrefsStore]; unit tests
 * use an in-memory fake. The backing file is [ConfigKeys.PREFS_NAME]
 * (`openvm_settings`) — the same store the boot receiver and the foreground
 * service read (service-agent contract).
 */
interface PrefsStore {
    /** Snapshot of every entry currently persisted. */
    fun getAll(): Map<String, Any?>

    /** Persist every entry of [map] (merge semantics, like the SharedPreferences editors). */
    fun putAll(map: Map<String, Any>)
}

/** Thin Android adapter around SharedPreferences for [PrefsStore]. */
class SharedPreferencesPrefsStore(context: Context) : PrefsStore {

    private val prefs = context.getSharedPreferences(ConfigKeys.PREFS_NAME, Context.MODE_PRIVATE)

    override fun getAll(): Map<String, Any?> = prefs.all

    override fun putAll(map: Map<String, Any>) {
        val editor = prefs.edit()
        for ((key, value) in map) {
            when (value) {
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                else -> throw IllegalArgumentException(
                    "Unsupported preference type for key '$key': ${value::class.java.name}",
                )
            }
        }
        editor.apply()
    }
}

/**
 * Maps between the raw preference entries and [OpenVmConfig].
 *
 * Synchronous by design: SharedPreferences reads are cheap here and the boot
 * receiver / foreground service read the same file synchronously, so no
 * suspend API is exposed.
 */
class SettingsRepository(private val store: PrefsStore) {

    /**
     * Read the persisted settings. Missing or mistyped entries fall back to the
     * [OpenVmConfig.DEFAULT] value field by field, so a partially written store
     * still yields a usable config.
     */
    fun load(): OpenVmConfig {
        val all = store.getAll()
        val default = OpenVmConfig.DEFAULT
        return OpenVmConfig(
            ramMiB = (all[KEY_RAM_MIB] as? Number)?.toInt() ?: default.ramMiB,
            cpus = (all[KEY_CPUS] as? Number)?.toInt() ?: default.cpus,
            fontSize = (all[KEY_FONT_SIZE] as? Number)?.toInt() ?: default.fontSize,
            autoStartOnBoot = all[KEY_AUTO_START_ON_BOOT] as? Boolean ?: default.autoStartOnBoot,
            keepScreenOn = all[KEY_KEEP_SCREEN_ON] as? Boolean ?: default.keepScreenOn,
            agentBrowserEndpoint = all[KEY_AGENTBROWSER_ENDPOINT] as? String ?: default.agentBrowserEndpoint,
        )
    }

    /**
     * Validate then persist [config]. Returns the validation errors; the store
     * is only written when the list is empty, so an invalid draft never lands
     * on disk.
     */
    fun save(config: OpenVmConfig): List<String> {
        val errors = config.validate()
        if (errors.isNotEmpty()) return errors
        store.putAll(
            mapOf(
                KEY_RAM_MIB to config.ramMiB,
                KEY_CPUS to config.cpus,
                KEY_FONT_SIZE to config.fontSize,
                KEY_AUTO_START_ON_BOOT to config.autoStartOnBoot,
                KEY_KEEP_SCREEN_ON to config.keepScreenOn,
                KEY_AGENTBROWSER_ENDPOINT to config.agentBrowserEndpoint,
            ),
        )
        return emptyList()
    }

    companion object {
        // Preference keys, verbatim from the shared config contract (SPEC §2).
        const val KEY_RAM_MIB = "vm.ramMiB"
        const val KEY_CPUS = "vm.cpus"
        const val KEY_FONT_SIZE = "ui.fontSize"
        const val KEY_AUTO_START_ON_BOOT = "behavior.autoStartOnBoot"
        const val KEY_KEEP_SCREEN_ON = "behavior.keepScreenOn"
        const val KEY_AGENTBROWSER_ENDPOINT = "agentbrowser.endpoint"

        /**
         * Inline URL check for the agent-browser endpoint field: must parse as
         * an absolute http(s) URL with a host. Pure JVM so the unit tests cover
         * it directly; the UI uses it for the inline error text and
         * [OpenVmConfig.validate] enforces the same rule before a save.
         */
        fun isEndpointValid(value: String): Boolean {
            if (value.isBlank()) return false
            return try {
                val uri = URI(value)
                val scheme = uri.scheme?.lowercase()
                (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
            } catch (_: Exception) {
                false
            }
        }
    }
}
