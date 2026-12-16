package com.example.car

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * C4: Generation guard and live Android Auto resource tracker.
 * Ensures stale callbacks/coroutines from a previous car session or surface are ignored,
 * tracks live VirtualDisplay/Presentation/MapView/Surface instances without negative counts,
 * and allows rapid reconnects to wait off the main thread for prior VirtualDisplay teardown.
 */
object CarSessionLifecycleGuard {
    private val resourceLock = Object()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val waitExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rahyab-car-teardown-wait").apply { isDaemon = true }
    }

    private val sessionGenCounter = AtomicLong(0L)
    private val surfaceGenCounter = AtomicLong(0L)

    @Volatile private var activeSessionGen: Long = 0L
    @Volatile private var activeSurfaceGen: Long = 0L
    @Volatile private var activeDisplayReleaser: (() -> Unit)? = null

    private val liveVirtualDisplays = HashSet<Int>()
    private val livePresentations = HashSet<Int>()
    private val liveMapViews = HashSet<Int>()
    private val liveSurfaces = HashSet<Int>()

    fun beginSession(): Long {
        val next = sessionGenCounter.incrementAndGet()
        activeSessionGen = next
        return next
    }

    fun endSession(gen: Long) {
        if (activeSessionGen == gen) {
            activeSessionGen = 0L
            invalidateSurfaces()
        }
    }

    fun currentSessionGeneration(): Long = activeSessionGen
    fun isSessionActive(gen: Long): Boolean = gen > 0L && activeSessionGen == gen

    fun beginSurface(): Long {
        val next = surfaceGenCounter.incrementAndGet()
        activeSurfaceGen = next
        return next
    }

    fun invalidateSurfaces() {
        surfaceGenCounter.incrementAndGet()
        activeSurfaceGen = 0L
    }

    fun currentSurfaceGeneration(): Long = activeSurfaceGen
    fun isSurfaceValid(surfaceGen: Long, sessionGen: Long = 0L): Boolean {
        if (surfaceGen <= 0L || activeSurfaceGen != surfaceGen) return false
        return sessionGen <= 0L || activeSessionGen == sessionGen
    }

    fun registerActiveDisplayReleaser(releaser: (() -> Unit)?) {
        activeDisplayReleaser = releaser
    }

    fun onVirtualDisplayAcquired(obj: Any) = synchronized(resourceLock) {
        liveVirtualDisplays.add(System.identityHashCode(obj))
    }

    fun onVirtualDisplayReleased(obj: Any?) = synchronized(resourceLock) {
        if (obj != null) {
            liveVirtualDisplays.remove(System.identityHashCode(obj))
            resourceLock.notifyAll()
        }
    }

    fun onPresentationAcquired(obj: Any) = synchronized(resourceLock) {
        livePresentations.add(System.identityHashCode(obj))
    }

    fun onPresentationReleased(obj: Any?) = synchronized(resourceLock) {
        if (obj != null) livePresentations.remove(System.identityHashCode(obj))
    }

    fun onMapViewAcquired(obj: Any) = synchronized(resourceLock) {
        liveMapViews.add(System.identityHashCode(obj))
    }

    fun onMapViewReleased(obj: Any?) = synchronized(resourceLock) {
        if (obj != null) liveMapViews.remove(System.identityHashCode(obj))
    }

    fun onSurfaceAcquired(obj: Any) = synchronized(resourceLock) {
        liveSurfaces.add(System.identityHashCode(obj))
    }

    fun onSurfaceReleased(obj: Any?) = synchronized(resourceLock) {
        if (obj != null) liveSurfaces.remove(System.identityHashCode(obj))
    }

    fun virtualDisplayCount(): Int = synchronized(resourceLock) { liveVirtualDisplays.size }
    fun presentationCount(): Int = synchronized(resourceLock) { livePresentations.size }
    fun mapViewCount(): Int = synchronized(resourceLock) { liveMapViews.size }
    fun surfaceCount(): Int = synchronized(resourceLock) { liveSurfaces.size }

    fun totalLiveResources(): Int = synchronized(resourceLock) {
        liveVirtualDisplays.size + livePresentations.size + liveMapViews.size + liveSurfaces.size
    }

    fun resourceSummary(): String = synchronized(resourceLock) {
        val vd = liveVirtualDisplays.size
        val pr = livePresentations.size
        val mv = liveMapViews.size
        val sf = liveSurfaces.size
        val total = vd + pr + mv + sf
        "$total (vd=$vd, pres=$pr, mv=$mv, surf=$sf)"
    }

    /**
     * Waits off the main thread up to [timeoutMs] (default 2s) if a prior VirtualDisplay is still
     * releasing during a quick reconnect, then invokes [onReadyOnMain] on the main looper only
     * if [isStillValid] remains true. Ensures two VirtualDisplays are never alive at once.
     */
    fun awaitVirtualDisplayClearThenRun(
        timeoutMs: Long = 2_000L,
        isStillValid: () -> Boolean,
        onReadyOnMain: () -> Unit
    ) {
        if (virtualDisplayCount() == 0) {
            if (isStillValid()) onReadyOnMain()
            return
        }
        waitExecutor.execute {
            val deadline = SystemClock.uptimeMillis() + timeoutMs.coerceAtLeast(50L)
            synchronized(resourceLock) {
                while (liveVirtualDisplays.isNotEmpty() && isStillValid()) {
                    val remaining = deadline - SystemClock.uptimeMillis()
                    if (remaining <= 0L) break
                    runCatching { resourceLock.wait(remaining) }
                }
            }
            if (isStillValid()) {
                mainHandler.post {
                    if (!isStillValid()) return@post
                    if (virtualDisplayCount() > 0) {
                        runCatching { activeDisplayReleaser?.invoke() }
                    }
                    if (isStillValid()) onReadyOnMain()
                }
            }
        }
    }

    fun clearForTest() = synchronized(resourceLock) {
        liveVirtualDisplays.clear()
        livePresentations.clear()
        liveMapViews.clear()
        liveSurfaces.clear()
        activeSessionGen = 0L
        activeSurfaceGen = 0L
        activeDisplayReleaser = null
        resourceLock.notifyAll()
    }
}
