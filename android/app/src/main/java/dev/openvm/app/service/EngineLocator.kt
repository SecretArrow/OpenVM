package dev.openvm.app.service

import android.content.Context
import dev.openvm.app.bridge.EngineBridge
import dev.openvm.app.engine.EngineController
import kotlinx.coroutines.CoroutineScope

/**
 * Process-wide singleton holding the single [EngineBridge] instance.
 *
 * The engine must live exactly once per process so the VM survives service
 * restarts (START_STICKY) and is shared between the foreground service and
 * the UI. The caller passes its coroutine scope on first use; later callers
 * receive the cached instance. Double-checked locking keeps `get` cheap and
 * thread-safe.
 */
object EngineLocator {
    @Volatile
    private var instance: EngineBridge? = null

    fun get(context: Context, scope: CoroutineScope): EngineBridge {
        instance?.let { return it }
        return synchronized(this) {
            instance?.let { return it }
            // Application context: the locator outlives any Service/Activity.
            EngineController(context.applicationContext, scope).also { instance = it }
        }
    }
}
