package dev.openvm.app.config

/**
 * SharedPreferences constants for the OpenVM settings store, mirroring the shared config
 * keys pinned in SPEC.md section 2 (keys must match the engine-side names verbatim).
 *
 * `net.mode` is intentionally absent: per SPEC it is fixed per platform, not stored here.
 */
object ConfigKeys {
    const val PREFS_NAME = "openvm_settings"

    const val VM_RAM_MIB = "vm.ramMiB"
    const val VM_CPUS = "vm.cpus"
    const val UI_FONT_SIZE = "ui.fontSize"
    const val BEHAVIOR_AUTO_START_ON_BOOT = "behavior.autoStartOnBoot"
    const val BEHAVIOR_KEEP_SCREEN_ON = "behavior.keepScreenOn"
    const val AGENTBROWSER_ENDPOINT = "agentbrowser.endpoint"

    /** All preference keys owned by this settings store, in config-field order. */
    val ALL_KEYS: List<String> = listOf(
        VM_RAM_MIB,
        VM_CPUS,
        UI_FONT_SIZE,
        BEHAVIOR_AUTO_START_ON_BOOT,
        BEHAVIOR_KEEP_SCREEN_ON,
        AGENTBROWSER_ENDPOINT,
    )

    /**
     * Flattens a config into a preference map (Int/Boolean/String values keyed by the
     * SPEC key names). The result is directly writable to a SharedPreferences editor.
     */
    fun configToPrefs(config: OpenVmConfig): Map<String, Any> = mapOf(
        VM_RAM_MIB to config.ramMiB,
        VM_CPUS to config.cpus,
        UI_FONT_SIZE to config.fontSize,
        BEHAVIOR_AUTO_START_ON_BOOT to config.autoStartOnBoot,
        BEHAVIOR_KEEP_SCREEN_ON to config.keepScreenOn,
        AGENTBROWSER_ENDPOINT to config.agentBrowserEndpoint,
    )

    /**
     * Rebuilds a config from a preference map. Tolerant: values may arrive as Number or
     * String (SharedPreferences always stores typed values, but wrapped/dumped maps may
     * carry strings), and missing keys fall back to the [OpenVmConfig] defaults.
     * Values of unusable types are ignored in favor of the defaults.
     */
    fun prefsToConfig(map: Map<String, Any?>): OpenVmConfig {
        val def = OpenVmConfig.DEFAULT
        fun intOf(value: Any?): Int? = when (value) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }
        fun boolOf(value: Any?): Boolean? = when (value) {
            is Boolean -> value
            is String -> value.trim().toBooleanStrictOrNull()
            else -> null
        }
        return OpenVmConfig(
            ramMiB = intOf(map[VM_RAM_MIB]) ?: def.ramMiB,
            cpus = intOf(map[VM_CPUS]) ?: def.cpus,
            fontSize = intOf(map[UI_FONT_SIZE]) ?: def.fontSize,
            autoStartOnBoot = boolOf(map[BEHAVIOR_AUTO_START_ON_BOOT]) ?: def.autoStartOnBoot,
            keepScreenOn = boolOf(map[BEHAVIOR_KEEP_SCREEN_ON]) ?: def.keepScreenOn,
            agentBrowserEndpoint = (map[AGENTBROWSER_ENDPOINT] as? String)
                ?: def.agentBrowserEndpoint,
        )
    }
}
