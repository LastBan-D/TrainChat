package dev.trainchat.di

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/** Owns process lifecycle observers for one initialized app graph. */
internal class AppLifecycleBindings(
    private val lifecycle: Lifecycle,
    private val backgroundPause: BackgroundPauseController,
    private val onStop: () -> Unit,
) {
    private var started = false

    private val joinApprovalObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_STOP) onStop()
    }

    @Suppress("TooGenericExceptionCaught") // Release registered observers before rethrowing startup failures.
    fun start() {
        if (started) return
        lifecycle.addObserver(joinApprovalObserver)
        try {
            backgroundPause.start()
            started = true
        } catch (error: Throwable) {
            backgroundPause.stop()
            lifecycle.removeObserver(joinApprovalObserver)
            throw error
        }
    }

    fun stop() {
        if (!started) return
        lifecycle.removeObserver(joinApprovalObserver)
        backgroundPause.stop()
        started = false
    }
}
