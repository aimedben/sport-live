package com.vivid.irlbroadcaster

import android.app.Application
import coil.ImageLoader
import com.vivid.BuildConfig
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.request.ImageRequest
import com.vivid.core.data.SettingsRepository
import com.vivid.core.log.LogBuffer
import com.vivid.core.log.LogBufferTree
import com.vivid.core.log.LogStore
import com.vivid.core.startup.CrashAdvisoryReporter
import com.vivid.core.startup.CrashLoopGuard
import com.vivid.core.startup.CrashLoopPolicy
import com.vivid.core.remote.RemoteControlServer
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class VividApplication : Application(), ImageLoaderFactory {

    @Inject
    lateinit var remoteControlServer: RemoteControlServer

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var logBuffer: LogBuffer

    @Inject
    lateinit var logStore: LogStore

    @Inject
    lateinit var crashLoopGuard: CrashLoopGuard

    // Fault-tolerant background scope: startup jobs (log retention, Sentry
    // mirror, remote-control server) must never crash the process. The handler
    // is the last line of defense against residual races that bypass the
    // caller's runCatching (e.g. Ktor bind after the port probe).
    private val applicationScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, throwable ->
                Timber.e(throwable, "Unhandled error in application background scope")
            },
    )

    /** Coil ImageLoader with a 25 MB disk cache for Twitch emotes. */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve("emote_cache"))
                .maxSizeBytes(25L * 1024 * 1024)
                .build()
        }
        .respectCacheHeaders(false)
        .build()

    override fun onCreate() {
        super.onCreate()
        // Startup safe mode (crash-loop detection): before anything else,
        // answer whether this launch may even attempt the full UI. In
        // SAFE_MODE the diagnostics activity is activated via
        // CrashSafeModeState and the heavyweight remainder (Sentry,
        // remote-control server) is skipped - the diagnostics therefore
        // stay independent of any possible crash cause.
        val attempts = crashLoopGuard.currentAttempts()
        val safeMode = CrashLoopPolicy.decide(attempts) ==
            CrashLoopPolicy.Decision.SAFE_MODE
        CrashSafeModeState.active = safeMode
        if (!safeMode) {
            crashLoopGuard.recordAttempt()
        }
        // In-app log: plant the Timber trees so the existing Timber.* calls
        // take effect for the first time. DebugTree writes to logcat in debug
        // builds; LogBufferTree keeps the last 500 lines (redacted) for the
        // in-app viewer and additionally persists them into the daily log
        // files (rotation + retention).
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
        val logBufferTree = LogBufferTree(logBuffer, store = logStore)
        Timber.plant(logBufferTree)
        // Crash advisory (version-bound known crash candidates): check
        // against the installed version at startup and report hits clearly
        // marked CRASH to the in-app log - right after the log is set up,
        // fault-tolerantly (runCatching), so the diagnosis itself never
        // becomes a startup crash.
        runCatching {
            CrashAdvisoryReporter(logBuffer).reportIfAny(BuildConfig.VERSION_CODE)
        }
        // Write crashes clearly marked to the in-app log (isCrash) before the
        // previous handler (Sentry) picks up the crash - that keeps them evaluable.
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { logBufferTree.crash("Vivid", throwable) }
            previousHandler?.uncaughtException(thread, throwable)
        }
        // Clean up old log files according to the retention period (on app start).
        applicationScope.launch {
            val retention = settingsRepository.appSettingsFlow.first().logsRetentionDays
            logStore.prune(retention)
        }
        // Start web remote control over LAN - fault-tolerant and only when
        // the setting is on (kill switch against the EADDRINUSE startup crash,
        // candidate REMOTE-EADDRINUSE-STARTUP). Skipped in safe mode
        // (diagnostics do not need a server).
        if (!safeMode) {
            applicationScope.launch {
                val remoteEnabled = runCatching {
                    settingsRepository.appSettingsFlow.first().remoteControlEnabled
                }.getOrDefault(true)
                if (!remoteEnabled) {
                    Timber.i("Web remote control disabled in settings - no server bind")
                    return@launch
                }
                runCatching { remoteControlServer.start() }
                    .onFailure { Timber.e(it, "Web remote control server could not be started") }
            }
        }
    }
}
