package dev.openvm.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import dev.openvm.app.R
import dev.openvm.app.bridge.VmState
import dev.openvm.app.bridge.VmStatus
import dev.openvm.app.config.OpenVmConfig
import dev.openvm.app.bridge.EngineBridge
import dev.openvm.app.notify.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service (manifest type `dataSync`, START_STICKY) that keeps the
 * VM running in the background (SPEC section 2 & 4).
 *
 * State handling (from [EngineBridge.state]):
 * - BOOTING  -> startForeground(ID_SERVICE, serviceNotification) + progress notification
 * - RUNNING  -> update service notification, cancel progress, event "VM berjalan"
 * - STOPPED  -> cancel progress, event "VM berhenti", stopForeground + stopSelf
 * - ERROR    -> error notification + update service notification
 *
 * Wake lock: PARTIAL_WAKE_LOCK (tag "openvm:boot") acquired with a 5-minute
 * timeout at boot start, released on RUNNING / ERROR / STOPPED. Never held
 * while the VM is simply running.
 *
 * Action strings are namespaced constants; Start is the default when the
 * intent has no action (system restart of a sticky service passes null).
 */
class VmForegroundService : Service() {

    companion object {
        const val ACTION_START = "dev.openvm.app.service.action.START"
        const val ACTION_STOP = "dev.openvm.app.service.action.STOP"
        const val ACTION_RESTART = "dev.openvm.app.service.action.RESTART"

        const val WAKE_LOCK_TAG = "openvm:boot"

        private const val TAG = "OpenVMService"
        private const val WAKE_LOCK_TIMEOUT_MS = 5 * 60 * 1000L

        /** Fallback gate reset for a restart whose BOOTING never arrives. */
        private const val RESTART_GATE_RESET_MS = 15_000L
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val config = OpenVmConfig()

    private var engine: EngineBridge? = null
    private var collectorJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** True once BOOTING/RUNNING/ERROR was observed; guards against the idle STOPPED snapshot. */
    @Volatile
    private var sawActiveState = false

    /** True while a restart is stop+start in flight; suppresses the mid-restart STOPPED stop. */
    @Volatile
    private var restartInProgress = false

    /** Last state handled; dedupes one-shot events on repeated emissions. */
    private var lastStatus: VmStatus? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> handleStop()
            ACTION_RESTART -> handleRestart()
            else -> handleStart()
        }
        return START_STICKY
    }

    private fun handleStart() {
        val booting = bootingState()
        startForegroundSafe(Notifications.serviceNotification(this, booting))
        Notifications.notify(this, Notifications.ID_PROGRESS, Notifications.progress(this, booting))
        acquireBootWakeLock()
        ensureCollector()
        serviceScope.launch {
            runCatching { engineOrInit().start(config) }
                .onFailure { Log.w(TAG, "engine.start failed", it) }
        }
    }

    private fun handleRestart() {
        restartInProgress = true
        val booting = bootingState()
        startForegroundSafe(Notifications.serviceNotification(this, booting))
        Notifications.notify(this, Notifications.ID_PROGRESS, Notifications.progress(this, booting))
        acquireBootWakeLock()
        ensureCollector()
        serviceScope.launch {
            runCatching { engineOrInit().stop() }
                .onFailure { Log.w(TAG, "engine.stop (restart) failed", it) }
            runCatching { engineOrInit().start(config) }
                .onFailure { Log.w(TAG, "engine.start (restart) failed", it) }
            delay(RESTART_GATE_RESET_MS)
            restartInProgress = false
        }
    }

    private fun handleStop() {
        // Always enter foreground first: when started via startForegroundService
        // (notification action / boot receiver) the system requires startForeground.
        startForegroundSafe(stoppingNotification())
        serviceScope.launch {
            runCatching { engineOrInit().stop() }
                .onFailure { Log.w(TAG, "engine.stop failed", it) }
            withContext(Dispatchers.Main.immediate) {
                releaseWakeLock()
                cancelProgress()
                if (sawActiveState) {
                    Notifications.notify(
                        this@VmForegroundService,
                        Notifications.ID_EVENT_BASE,
                        Notifications.event(
                            this@VmForegroundService,
                            getString(R.string.notif_stopped_title),
                            getString(R.string.notif_stopped_text),
                        ),
                    )
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun ensureCollector() {
        if (collectorJob?.isActive == true) return
        collectorJob = serviceScope.launch(Dispatchers.Main.immediate) {
            engineOrInit().state.collect { handleState(it) }
        }
    }

    private fun handleState(state: VmState) {
        val previous = lastStatus
        lastStatus = state.status
        when (state.status) {
            VmStatus.BOOTING -> {
                sawActiveState = true
                restartInProgress = false
                acquireBootWakeLock()
                startForegroundSafe(Notifications.serviceNotification(this, state))
                Notifications.notify(this, Notifications.ID_PROGRESS, Notifications.progress(this, state))
            }
            VmStatus.RUNNING -> {
                sawActiveState = true
                releaseWakeLock()
                startForegroundSafe(Notifications.serviceNotification(this, state))
                cancelProgress()
                if (previous != VmStatus.RUNNING) {
                    Notifications.notify(
                        this,
                        Notifications.ID_EVENT_BASE,
                        Notifications.event(
                            this,
                            getString(R.string.notif_running_title),
                            getString(R.string.notif_event_boot_done),
                        ),
                    )
                }
            }
            VmStatus.STOPPED -> {
                // Ignore the idle snapshot delivered before the first boot and
                // the transient STOPPED emitted while a restart reboots the VM.
                if (!sawActiveState || restartInProgress) return
                releaseWakeLock()
                cancelProgress()
                Notifications.notify(
                    this,
                    Notifications.ID_EVENT_BASE,
                    Notifications.event(
                        this,
                        getString(R.string.notif_stopped_title),
                        getString(R.string.notif_stopped_text),
                    ),
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            VmStatus.ERROR -> {
                sawActiveState = true
                releaseWakeLock()
                cancelProgress()
                if (previous != VmStatus.ERROR) {
                    Notifications.notify(
                        this,
                        Notifications.ID_EVENT_BASE,
                        Notifications.error(
                            this,
                            getString(R.string.notif_error_title),
                            state.message.ifBlank { getString(R.string.notif_error_text) },
                        ),
                    )
                }
                // Keep the foreground service so Stop / Restart actions stay available.
                startForegroundSafe(Notifications.serviceNotification(this, state))
            }
        }
    }

    private fun startForegroundSafe(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    Notifications.ID_SERVICE,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(Notifications.ID_SERVICE, notification)
            }
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException & friends on API 31+
            // background starts; never crash, degrade to plain notifications.
            Log.w(TAG, "startForeground failed", e)
        }
    }

    private fun acquireBootWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock
        if (lock != null && lock.isHeld) {
            runCatching { lock.release() }
        }
        wakeLock = null
    }

    private fun cancelProgress() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.cancel(Notifications.ID_PROGRESS)
    }

    private fun engineOrInit(): EngineBridge =
        engine ?: EngineLocator.get(applicationContext, serviceScope).also { engine = it }

    private fun bootingState(): VmState = VmState(
        status = VmStatus.BOOTING,
        progress = 0,
        message = getString(R.string.notif_booting_text),
    )

    private fun stoppingNotification(): Notification = Notifications.serviceNotification(
        this,
        VmState(
            status = VmStatus.STOPPED,
            progress = 0,
            message = getString(R.string.notif_stopping_text),
        ),
    )

    /** Android 15: dataSync foreground services have a time limit; stop cleanly. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "dataSync foreground service timeout; stopping")
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        collectorJob?.cancel()
        collectorJob = null
        releaseWakeLock()
        // Stop the engine best-effort; the process may die right after.
        val currentEngine = engine
        if (currentEngine != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                runCatching { currentEngine.stop() }
                    .onFailure { Log.w(TAG, "engine.stop (destroy) failed", it) }
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }
}
