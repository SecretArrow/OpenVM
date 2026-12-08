package dev.openvm.app.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain-JVM tests for the config model, validation messages (Indonesian), the exact JSON
 * wire form, and the SharedPreferences mapping helpers in [ConfigKeys].
 */
class OpenVmConfigTest {

    // ---------- defaults ----------

    @Test
    fun defaults_matchSpecPins() {
        val c = OpenVmConfig.DEFAULT
        assertEquals(512, c.ramMiB)
        assertEquals(1, c.cpus)
        assertEquals(14, c.fontSize)
        assertEquals(false, c.autoStartOnBoot)
        assertEquals(false, c.keepScreenOn)
        assertEquals("http://127.0.0.1:9223", c.agentBrowserEndpoint)
    }

    // ---------- validate ----------

    @Test
    fun validate_defaultConfigIsEmpty() {
        assertTrue(OpenVmConfig.DEFAULT.validate().isEmpty())
    }

    @Test
    fun validate_ramMiB_acceptsAnyValueInRange() {
        assertTrue(OpenVmConfig(ramMiB = 256).validate().isEmpty())
        assertTrue(OpenVmConfig(ramMiB = 2048).validate().isEmpty())
        // Values between the 128 MiB steps are allowed (256..2048 range check only).
        assertTrue(OpenVmConfig(ramMiB = 300).validate().isEmpty())
        assertTrue(OpenVmConfig(ramMiB = 1024).validate().isEmpty())
    }

    @Test
    fun validate_ramMiB_rejectsOutOfBoundsWithIndonesianMessage() {
        val errors = OpenVmConfig(ramMiB = 255).validate()
        assertEquals(1, errors.size)
        assertEquals("RAM tidak valid: 255 MiB (harus 256-2048 MiB)", errors[0])
        assertEquals(
            "RAM tidak valid: 2049 MiB (harus 256-2048 MiB)",
            OpenVmConfig(ramMiB = 2049).validate()[0],
        )
    }

    @Test
    fun validate_cpus_boundsAndMessage() {
        assertTrue(OpenVmConfig(cpus = 1).validate().isEmpty())
        assertTrue(OpenVmConfig(cpus = 4).validate().isEmpty())
        val errors = OpenVmConfig(cpus = 0).validate()
        assertEquals(1, errors.size)
        assertEquals("CPU tidak valid: 0 (harus 1-4)", errors[0])
        assertEquals("CPU tidak valid: 5 (harus 1-4)", OpenVmConfig(cpus = 5).validate()[0])
    }

    @Test
    fun validate_fontSize_boundsAndMessage() {
        assertTrue(OpenVmConfig(fontSize = 12).validate().isEmpty())
        assertTrue(OpenVmConfig(fontSize = 20).validate().isEmpty())
        val errors = OpenVmConfig(fontSize = 11).validate()
        assertEquals(1, errors.size)
        assertEquals("Ukuran font tidak valid: 11 (harus 12-20)", errors[0])
        assertEquals(
            "Ukuran font tidak valid: 21 (harus 12-20)",
            OpenVmConfig(fontSize = 21).validate()[0],
        )
    }

    @Test
    fun validate_endpoint_acceptsHttpAndHttps() {
        assertTrue(OpenVmConfig(agentBrowserEndpoint = "http://127.0.0.1:9223").validate().isEmpty())
        assertTrue(OpenVmConfig(agentBrowserEndpoint = "https://example.com").validate().isEmpty())
        // Scheme check is case-insensitive.
        assertTrue(OpenVmConfig(agentBrowserEndpoint = "HTTP://example.com").validate().isEmpty())
        assertTrue(OpenVmConfig(agentBrowserEndpoint = "HTTPS://example.com").validate().isEmpty())
    }

    @Test
    fun validate_endpoint_rejectsNonHttpSchemes() {
        for (bad in listOf(
            "ftp://example.com",
            "ws://127.0.0.1:9223",
            "http:/no-slashes",
            "example.com",
            "",
            "http://",
            "https://",
        )) {
            val errors = OpenVmConfig(agentBrowserEndpoint = bad).validate()
            assertEquals("expected exactly one error for endpoint '$bad'", 1, errors.size)
            assertEquals(
                "Endpoint agent-browser tidak valid: $bad (harus dimulai dengan http:// atau https://)",
                errors[0],
            )
        }
    }

    @Test
    fun validate_aggregatesAllErrorsInFieldOrder() {
        val errors = OpenVmConfig(
            ramMiB = 128,
            cpus = 8,
            fontSize = 30,
            agentBrowserEndpoint = "ftp://nope",
        ).validate()
        assertEquals(4, errors.size)
        assertTrue(errors[0].startsWith("RAM tidak valid"))
        assertTrue(errors[1].startsWith("CPU tidak valid"))
        assertTrue(errors[2].startsWith("Ukuran font tidak valid"))
        assertTrue(errors[3].startsWith("Endpoint agent-browser tidak valid"))
    }

    // ---------- toJson ----------

    @Test
    fun toJson_defaultMatchesCanonicalForm() {
        assertEquals(
            "{\"ramMiB\":512,\"cpus\":1,\"fontSize\":14,\"autoStartOnBoot\":false," +
                "\"keepScreenOn\":false,\"agentBrowserEndpoint\":\"http://127.0.0.1:9223\"}",
            OpenVmConfig.DEFAULT.toJson(),
        )
    }

    @Test
    fun toJson_customValuesInPinnedFieldOrder() {
        val json = OpenVmConfig(
            ramMiB = 768,
            cpus = 2,
            fontSize = 18,
            autoStartOnBoot = true,
            keepScreenOn = true,
            agentBrowserEndpoint = "https://vm.example.co.id:9223",
        ).toJson()
        assertEquals(
            "{\"ramMiB\":768,\"cpus\":2,\"fontSize\":18,\"autoStartOnBoot\":true," +
                "\"keepScreenOn\":true,\"agentBrowserEndpoint\":\"https://vm.example.co.id:9223\"}",
            json,
        )
    }

    @Test
    fun toJson_escapesSpecialCharactersInEndpoint() {
        val json = OpenVmConfig(agentBrowserEndpoint = "http://a\"b\\c").toJson()
        assertEquals(
            "{\"ramMiB\":512,\"cpus\":1,\"fontSize\":14,\"autoStartOnBoot\":false," +
                "\"keepScreenOn\":false,\"agentBrowserEndpoint\":\"http://a\\\"b\\\\c\"}",
            json,
        )
    }

    // ---------- fromJson ----------

    @Test
    fun fromJson_parsesAllFields() {
        val c = OpenVmConfig.fromJson(
            "{\"ramMiB\":1024,\"cpus\":3,\"fontSize\":18,\"autoStartOnBoot\":true," +
                "\"keepScreenOn\":true,\"agentBrowserEndpoint\":\"https://example.com\"}",
        )
        assertEquals(1024, c.ramMiB)
        assertEquals(3, c.cpus)
        assertEquals(18, c.fontSize)
        assertEquals(true, c.autoStartOnBoot)
        assertEquals(true, c.keepScreenOn)
        assertEquals("https://example.com", c.agentBrowserEndpoint)
    }

    @Test
    fun fromJson_missingFieldsFallBackToDefaults() {
        val c = OpenVmConfig.fromJson("{\"ramMiB\":768}")
        assertEquals(768, c.ramMiB)
        assertEquals(OpenVmConfig.DEFAULT.cpus, c.cpus)
        assertEquals(OpenVmConfig.DEFAULT.fontSize, c.fontSize)
        assertEquals(OpenVmConfig.DEFAULT.autoStartOnBoot, c.autoStartOnBoot)
        assertEquals(OpenVmConfig.DEFAULT.keepScreenOn, c.keepScreenOn)
        assertEquals(OpenVmConfig.DEFAULT.agentBrowserEndpoint, c.agentBrowserEndpoint)
    }

    @Test
    fun fromJson_ignoresUnknownFields() {
        val c = OpenVmConfig.fromJson("{\"ramMiB\":256,\"net.mode\":\"wisp\",\"x\":123}")
        assertEquals(256, c.ramMiB)
        assertTrue(c.validate().isEmpty())
    }

    @Test
    fun fromJson_isTolerantOfValueTypes() {
        val c = OpenVmConfig.fromJson(
            "{\"ramMiB\":768.0,\"cpus\":\"2\",\"fontSize\":\"16\"," +
                "\"autoStartOnBoot\":\"true\",\"keepScreenOn\":\"false\"}",
        )
        assertEquals(768, c.ramMiB)
        assertEquals(2, c.cpus)
        assertEquals(16, c.fontSize)
        assertEquals(true, c.autoStartOnBoot)
        assertEquals(false, c.keepScreenOn)
    }

    @Test
    fun fromJson_handlesWhitespaceAndEmptyObject() {
        assertEquals(OpenVmConfig.DEFAULT, OpenVmConfig.fromJson("  { }  "))
        assertEquals(300, OpenVmConfig.fromJson(" {\n  \"ramMiB\" : 300 \n} ").ramMiB)
    }

    @Test
    fun fromJson_malformedInputYieldsDefaults() {
        for (bad in listOf("", "{", "not json", "[1,2]", "null", "{\"ramMiB\":}", "123")) {
            assertEquals("expected DEFAULT for input '$bad'", OpenVmConfig.DEFAULT, OpenVmConfig.fromJson(bad))
        }
    }

    @Test
    fun fromJson_wrongTypeKeepsFieldDefault() {
        val c = OpenVmConfig.fromJson("{\"ramMiB\":true,\"cpus\":[1,2]}")
        assertEquals(OpenVmConfig.DEFAULT.ramMiB, c.ramMiB)
        assertEquals(OpenVmConfig.DEFAULT.cpus, c.cpus)
    }

    @Test
    fun toJson_fromJson_roundTrip() {
        val original = OpenVmConfig(
            ramMiB = 1536,
            cpus = 4,
            fontSize = 20,
            autoStartOnBoot = true,
            keepScreenOn = true,
            agentBrowserEndpoint = "https://agent-browser.local:9223/v1",
        )
        assertEquals(original, OpenVmConfig.fromJson(original.toJson()))
    }

    // ---------- ConfigKeys ----------

    @Test
    fun configKeys_constantsMatchSpecVerbatim() {
        assertEquals("openvm_settings", ConfigKeys.PREFS_NAME)
        assertEquals("vm.ramMiB", ConfigKeys.VM_RAM_MIB)
        assertEquals("vm.cpus", ConfigKeys.VM_CPUS)
        assertEquals("ui.fontSize", ConfigKeys.UI_FONT_SIZE)
        assertEquals("behavior.autoStartOnBoot", ConfigKeys.BEHAVIOR_AUTO_START_ON_BOOT)
        assertEquals("behavior.keepScreenOn", ConfigKeys.BEHAVIOR_KEEP_SCREEN_ON)
        assertEquals("agentbrowser.endpoint", ConfigKeys.AGENTBROWSER_ENDPOINT)
    }

    @Test
    fun configKeys_configToPrefs_usesAllSpecKeys() {
        val prefs = ConfigKeys.configToPrefs(
            OpenVmConfig(
                ramMiB = 768,
                cpus = 2,
                fontSize = 16,
                autoStartOnBoot = true,
                keepScreenOn = true,
                agentBrowserEndpoint = "https://example.com",
            ),
        )
        assertEquals(6, prefs.size)
        assertEquals(768, prefs["vm.ramMiB"])
        assertEquals(2, prefs["vm.cpus"])
        assertEquals(16, prefs["ui.fontSize"])
        assertEquals(true, prefs["behavior.autoStartOnBoot"])
        assertEquals(true, prefs["behavior.keepScreenOn"])
        assertEquals("https://example.com", prefs["agentbrowser.endpoint"])
    }

    @Test
    fun configKeys_prefsToConfig_roundTripsThroughPrefsMap() {
        val original = OpenVmConfig(
            ramMiB = 2048,
            cpus = 4,
            fontSize = 12,
            autoStartOnBoot = true,
            keepScreenOn = false,
            agentBrowserEndpoint = "http://127.0.0.1:9223",
        )
        assertEquals(original, ConfigKeys.prefsToConfig(ConfigKeys.configToPrefs(original)))
    }

    @Test
    fun configKeys_prefsToConfig_emptyMapYieldsDefaults() {
        assertEquals(OpenVmConfig.DEFAULT, ConfigKeys.prefsToConfig(emptyMap()))
    }

    @Test
    fun configKeys_prefsToConfig_isTolerantOfTypes() {
        val c = ConfigKeys.prefsToConfig(
            mapOf(
                "vm.ramMiB" to 768L,
                "vm.cpus" to 2.0,
                "ui.fontSize" to "16",
                "behavior.autoStartOnBoot" to "true",
            ),
        )
        assertEquals(768, c.ramMiB)
        assertEquals(2, c.cpus)
        assertEquals(16, c.fontSize)
        assertEquals(true, c.autoStartOnBoot)
        // Missing keys keep the defaults.
        assertEquals(OpenVmConfig.DEFAULT.keepScreenOn, c.keepScreenOn)
        assertEquals(OpenVmConfig.DEFAULT.agentBrowserEndpoint, c.agentBrowserEndpoint)
    }

    @Test
    fun configKeys_prefsToConfig_unusableTypesKeepDefaults() {
        val c = ConfigKeys.prefsToConfig(
            mapOf(
                "vm.ramMiB" to listOf(512),
                "behavior.keepScreenOn" to "bukan boolean",
            ),
        )
        assertEquals(OpenVmConfig.DEFAULT.ramMiB, c.ramMiB)
        assertEquals(OpenVmConfig.DEFAULT.keepScreenOn, c.keepScreenOn)
    }
}
