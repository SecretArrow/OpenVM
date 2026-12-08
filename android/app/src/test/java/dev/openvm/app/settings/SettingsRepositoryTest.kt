package dev.openvm.app.settings

import dev.openvm.app.config.OpenVmConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the preference <-> config mapping in [SettingsRepository]
 * (no Android runtime: SharedPreferences is replaced by an in-memory fake
 * implementing [PrefsStore]).
 */
private class FakePrefsStore(initial: Map<String, Any> = emptyMap()) : PrefsStore {
    val data: HashMap<String, Any> = HashMap(initial)
    var putCount: Int = 0
        private set

    override fun getAll(): Map<String, Any?> = HashMap(data)

    override fun putAll(map: Map<String, Any>) {
        data.putAll(map)
        putCount += 1
    }
}

class SettingsRepositoryTest {

    @Test
    fun `load with empty store returns DEFAULT config`() {
        assertEquals(OpenVmConfig.DEFAULT, SettingsRepository(FakePrefsStore()).load())
    }

    @Test
    fun `load maps every shared pref key to its config field`() {
        val store = FakePrefsStore(
            mapOf(
                SettingsRepository.KEY_RAM_MIB to 1024,
                SettingsRepository.KEY_CPUS to 3,
                SettingsRepository.KEY_FONT_SIZE to 16,
                SettingsRepository.KEY_AUTO_START_ON_BOOT to true,
                SettingsRepository.KEY_KEEP_SCREEN_ON to true,
                SettingsRepository.KEY_AGENTBROWSER_ENDPOINT to "http://127.0.0.1:9223",
            ),
        )
        val config = SettingsRepository(store).load()
        assertEquals(1024, config.ramMiB)
        assertEquals(3, config.cpus)
        assertEquals(16, config.fontSize)
        assertTrue(config.autoStartOnBoot)
        assertTrue(config.keepScreenOn)
        assertEquals("http://127.0.0.1:9223", config.agentBrowserEndpoint)
    }

    @Test
    fun `load falls back to defaults for missing or mistyped entries`() {
        val store = FakePrefsStore(
            mapOf(
                SettingsRepository.KEY_CPUS to 4,
                SettingsRepository.KEY_RAM_MIB to "not-a-number",
            ),
        )
        val config = SettingsRepository(store).load()
        assertEquals(4, config.cpus)
        assertEquals(OpenVmConfig.DEFAULT.ramMiB, config.ramMiB)
        assertEquals(OpenVmConfig.DEFAULT.fontSize, config.fontSize)
        assertEquals(OpenVmConfig.DEFAULT.agentBrowserEndpoint, config.agentBrowserEndpoint)
    }

    @Test
    fun `save persists every shared key and load round-trips`() {
        val store = FakePrefsStore()
        val repository = SettingsRepository(store)
        val config = OpenVmConfig(
            ramMiB = 768,
            cpus = 2,
            fontSize = 18,
            autoStartOnBoot = true,
            keepScreenOn = false,
            agentBrowserEndpoint = "https://example.org:9222",
        )
        assertTrue(repository.save(config).isEmpty())
        assertEquals(config, repository.load())
        assertEquals(768, store.data[SettingsRepository.KEY_RAM_MIB])
        assertEquals(2, store.data[SettingsRepository.KEY_CPUS])
        assertEquals(18, store.data[SettingsRepository.KEY_FONT_SIZE])
        assertEquals(true, store.data[SettingsRepository.KEY_AUTO_START_ON_BOOT])
        assertEquals(false, store.data[SettingsRepository.KEY_KEEP_SCREEN_ON])
        assertEquals("https://example.org:9222", store.data[SettingsRepository.KEY_AGENTBROWSER_ENDPOINT])
    }

    @Test
    fun `save of an invalid config returns errors and writes nothing`() {
        val store = FakePrefsStore()
        val repository = SettingsRepository(store)
        val invalid = OpenVmConfig(
            ramMiB = 100,
            cpus = 9,
            agentBrowserEndpoint = "not-a-url",
        )
        val errors = repository.save(invalid)
        assertTrue("expected OpenVmConfig.validate() to reject the invalid draft", errors.isNotEmpty())
        assertTrue(store.data.isEmpty())
        assertEquals(0, store.putCount)
    }

    @Test
    fun `endpoint validation accepts absolute http(s) URLs only`() {
        assertTrue(SettingsRepository.isEndpointValid("http://127.0.0.1:9223"))
        assertTrue(SettingsRepository.isEndpointValid("https://browser.example.org"))
        assertTrue(SettingsRepository.isEndpointValid("http://10.0.0.8"))
        assertFalse(SettingsRepository.isEndpointValid(""))
        assertFalse(SettingsRepository.isEndpointValid("   "))
        assertFalse(SettingsRepository.isEndpointValid("ftp://127.0.0.1:9223"))
        assertFalse(SettingsRepository.isEndpointValid("127.0.0.1:9223"))
        assertFalse(SettingsRepository.isEndpointValid("http://"))
        assertFalse(SettingsRepository.isEndpointValid(":://broken"))
    }
}
