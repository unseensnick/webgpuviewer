package ca.mpreg.webgpuviewer.renderer

import android.annotation.SuppressLint
import android.util.Log
import android.view.Surface
import androidx.webgpu.DeviceLostCallback
import androidx.webgpu.FeatureLevel
import androidx.webgpu.FeatureName
import androidx.webgpu.FilterMode
import androidx.webgpu.GPU.createInstance
import androidx.webgpu.GPUAdapter
import androidx.webgpu.GPUCommandEncoder
import androidx.webgpu.GPUDevice
import androidx.webgpu.GPUDeviceDescriptor
import androidx.webgpu.GPUInstance
import androidx.webgpu.GPUInstanceDescriptor
import androidx.webgpu.GPULimits
import androidx.webgpu.GPURequestAdapterOptions
import androidx.webgpu.GPUSamplerDescriptor
import androidx.webgpu.GPUSurface
import androidx.webgpu.GPUSurfaceConfiguration
import androidx.webgpu.GPUSurfaceDescriptor
import androidx.webgpu.GPUSurfaceSourceAndroidNativeWindow
import androidx.webgpu.GPUTexture
import androidx.webgpu.SurfaceGetCurrentTextureStatus
import androidx.webgpu.TextureUsage
import androidx.webgpu.UncapturedErrorCallback
import androidx.webgpu.WGSLLanguageFeatureName
import androidx.webgpu.helper.Util.windowFromSurface
import androidx.webgpu.helper.initLibrary
import ca.mpreg.webgpuviewer.filter.FullscreenFilterChain
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer.Companion.mutex
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer.Companion.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.concurrent.Executor
import java.util.concurrent.Executors

enum class FrameResult {
    Drawn,
    Retry,
    Unavailable,
}

/** A closed swapchain can still own its Android window until the next queue serial completes. */
internal class SurfaceRetirement(
    private val submit: () -> Unit,
    private val complete: suspend () -> Unit,
) {
    private var ticket: WeakReference<Surface>? = null

    fun closed(owner: Surface) {
        ticket = WeakReference(owner)
    }

    fun pending(owner: Surface) = ticket?.get() === owner

    suspend fun drain(owner: Surface) {
        val old = ticket ?: return
        if (old.get() !== owner) return
        currentCoroutineContext().ensureActive()
        submit()
        complete()
        currentCoroutineContext().ensureActive()
        if (ticket === old) ticket = null
    }
}

class WebGpuRenderer {
    companion object {
        const val MIN_SURFACE_DIMENSION = 8

        const val MAX_SURFACE_DIMENSION = 8192

        lateinit var instance: GPUInstance
        lateinit var adapter: GPUAdapter
        lateinit var device: GPUDevice

        // The default queue lives as long as this process-wide device. Resolve its handle once.
        internal val queue by lazy { device.queue }

        // Immutable, clamp-to-edge by default. Share across all viewers on this device.
        internal val linearSampler by lazy {
            device.createSampler(
                GPUSamplerDescriptor(magFilter = FilterMode.Linear, minFilter = FilterMode.Linear)
            )
        }

        /**
         * The device's real texture size ceiling - requested at creation, since Compatibility mode
         * otherwise caps it at 4096 whatever the hardware can do.
         */
        var maxTextureDimension2D = 4096
            private set

        /** What every draw's immediates fit in; several use all of it. */
        private const val IMMEDIATE_BYTES = 64
        private val mutex = Mutex()

        var offsetX: Float = 0f
        var offsetY: Float = 0f

        /** Set if [init]'s adapter/device request throws, so a callsite can fail soft instead. */
        @Volatile
        var initError: Throwable? = null
            private set

        @Volatile
        private var deviceLost = false

        /**
         * Why the device was lost, plus the last uncaptured error before it. Carried in every
         * later "device lost" message, since the log line from the loss itself is easily pruned.
         */
        @Volatile
        private var deviceLostDetail = ""

        @Volatile
        private var lastUncapturedError: String? = null

        /**
         * Called once, on whichever thread the driver reports it from, when the device is lost.
         * Nothing renders after that for the life of the process, so a host should move to a
         * viewer that does not need WebGPU.
         */
        @Volatile
        var onDeviceLost: (() -> Unit)? = null

        val isAvailable: Boolean
            get() = initError == null && !deviceLost &&
                    ::instance.isInitialized && ::adapter.isInitialized && ::device.isInitialized

        val unavailableReason: String?
            get() = when {
                initError != null -> "WebGPU failed to initialize: ${initError?.message}"
                deviceLost -> "WebGPU device lost$deviceLostDetail"
                !::instance.isInitialized || !::adapter.isInitialized ||
                        !::device.isInitialized -> "WebGPU never initialized"

                else -> null
            }

        fun requireAvailable() {
            check(isAvailable) {
                "WebGPU not available" + (initError?.let { ": ${it.message}" }
                    ?: if (deviceLost) ": device lost$deviceLostDetail" else "")
            }
        }

        val dispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "WebGPU-Render-Thread")
        }.asCoroutineDispatcher()

        // Frame time profiling
        var profilingEnabled = false

        /** Guards every field below - written on the render thread, read from wherever polls them. */
        private val profilingLock = Any()
        private var frameCount = 0L
        private var totalFrameTimeNs = 0L
        private var minFrameTimeNs = Long.MAX_VALUE
        private var maxFrameTimeNs = 0L
        private var lastFrameTimeNs = 0L
        private val recentFrameTimes = LongArray(60)
        private var recentFrameIndex = 0

        val lastFrameTimeMs: Float get() = synchronized(profilingLock) { lastFrameTimeNs / 1_000_000f }
        val avgFrameTimeMs: Float
            get() = synchronized(profilingLock) {
                if (frameCount > 0) totalFrameTimeNs / frameCount / 1_000_000f else 0f
            }
        val minFrameTimeMs: Float
            get() = synchronized(profilingLock) {
                if (minFrameTimeNs == Long.MAX_VALUE) 0f else minFrameTimeNs / 1_000_000f
            }
        val maxFrameTimeMs: Float get() = synchronized(profilingLock) { maxFrameTimeNs / 1_000_000f }
        val recentAvgFrameTimeMs: Float
            get() = synchronized(profilingLock) {
                val count = minOf(frameCount.toInt(), 60)
                if (count == 0) return@synchronized 0f
                var sum = 0L
                for (i in 0 until count) {
                    sum += recentFrameTimes[i]
                }
                sum.toFloat() / count / 1_000_000f
            }
        val estimatedFps: Float
            get() = synchronized(profilingLock) {
                if (lastFrameTimeNs > 0) 1_000_000_000f / lastFrameTimeNs else 0f
            }

        fun resetProfiling() = synchronized(profilingLock) {
            frameCount = 0
            totalFrameTimeNs = 0
            minFrameTimeNs = Long.MAX_VALUE
            maxFrameTimeNs = 0
            lastFrameTimeNs = 0
            recentFrameIndex = 0
            recentFrameTimes.fill(0)
        }

        internal fun recordFrameTime(timeNs: Long) {
            if (!profilingEnabled) return
            synchronized(profilingLock) {
                frameCount++
                totalFrameTimeNs += timeNs
                lastFrameTimeNs = timeNs
                if (timeNs < minFrameTimeNs) minFrameTimeNs = timeNs
                if (timeNs > maxFrameTimeNs) maxFrameTimeNs = timeNs
                recentFrameTimes[recentFrameIndex] = timeNs
                recentFrameIndex = (recentFrameIndex + 1) % 60
            }
        }

        init {
            runBlocking {
                try {
                    initLibrary()

                    instance = createInstance(GPUInstanceDescriptor())

                    adapter =
                        instance.requestAdapter(GPURequestAdapterOptions(featureLevel = FeatureLevel.Compatibility))

                    val requiredFeatures =
                        if (adapter.hasFeature(FeatureName.TimestampQuery)) {
                            intArrayOf(FeatureName.TimestampQuery)
                        } else {
                            intArrayOf()
                        }

                    val adapterLimits = adapter.getLimits()

                    device = adapter.requestDevice(
                        GPUDeviceDescriptor(
                            deviceLostCallback = DeviceLostCallback { lost, reason, message ->
                                val first = !deviceLost
                                if (first) {
                                    deviceLostDetail = " (reason=$reason: $message" +
                                            (lastUncapturedError?.let { "; last error: $it" }
                                                ?: "") + ")"
                                }
                                deviceLost = true
                                Log.e(
                                    "WebGpuRenderer",
                                    "WebGPU device lost reason=$reason: $message device=$lost"
                                )
                                if (first) onDeviceLost?.invoke()
                            },
                            deviceLostCallbackExecutor = Executor(Runnable::run),
                            uncapturedErrorCallback = UncapturedErrorCallback { _, type, message ->
                                lastUncapturedError = "type=$type: $message"
                                Log.e(
                                    "WebGpuRenderer",
                                    "Uncaptured WebGPU error type=$type: $message"
                                )
                            },
                            uncapturedErrorCallbackExecutor = Executor(Runnable::run),
                            requiredFeatures = @SuppressLint("WrongConstant") requiredFeatures,
                            requiredLimits = GPULimits(
                                maxTextureDimension2D = adapterLimits.maxTextureDimension2D,
                                maxImmediateSize = adapterLimits.maxImmediateSize,
                            ),
                        )
                    )
                    val limits = device.getLimits()
                    maxTextureDimension2D = limits.maxTextureDimension2D
                    Log.i(
                        "WebGpuRenderer",
                        "maxTextureDimension2D adapter=${adapterLimits.maxTextureDimension2D} device=$maxTextureDimension2D"
                    )
                    check(
                        limits.maxImmediateSize >= IMMEDIATE_BYTES &&
                                instance.hasWGSLLanguageFeature(
                                    WGSLLanguageFeatureName.ImmediateAddressSpace
                                )
                    ) { "no $IMMEDIATE_BYTES bytes of immediates (${limits.maxImmediateSize})" }
                } catch (e: Throwable) {
                    // Fails soft via initError - a driver init failure shouldn't poison the whole class.
                    Log.e("WebGpuRenderer", "Failed to initialize WebGPU", e)
                    initError = e
                }
            }
        }

        @JvmStatic
        suspend fun <R> withContext(block: suspend CoroutineScope.(GPUDevice) -> R): R {
            requireAvailable()
            return withContext(dispatcher) {
                mutex.withLock {
                    // Loss can arrive while this work waits for the dispatcher or a frame.
                    requireAvailable()
                    block(this, device)
                }
            }
        }

        /**
         * Run [block] on the GPU thread *without* taking the render mutex.
         *
         * For long resource work that yields as it goes. [withContext] would defeat that: a
         * [render] call woken by the yield would just block on the mutex and hand the thread
         * straight back, so the work would still run to completion before the next frame. Without
         * the mutex the yield actually lets a frame through.
         *
         * Only safe for work that either owns its resources outright (an image still being built
         * and not yet reachable from a page) or that cannot be observed mid-flight. Anything that
         * has to appear atomically to the renderer belongs in [withContext].
         */
        @JvmStatic
        suspend fun <R> onDispatcher(block: suspend CoroutineScope.(GPUDevice) -> R): R {
            requireAvailable()
            return withContext(dispatcher) {
                requireAvailable()
                block(this, device)
            }
        }
    }

    @Volatile
    private var surface: GPUSurface? = null

    /** The window reference [windowFromSurface] took for [surface], released in [cleanup]; see [NativeWindow]. */
    private var window = 0L

    // Dawn schedules Vulkan surface deletion at the next serial. Waiting only on work
    // submitted before close can leave the old VkSurface attached to this native window.
    private val retirement = SurfaceRetirement(
        submit = { queue.submit() },
        complete = {
            ErrorScopes.pumpingEvents { queue.onSubmittedWorkDone() }
            if (isAvailable) instance.processEvents()
        },
    )

    /**
     * The format the swapchain is currently configured as, so [render] can notice when
     * [Hdr.frameFormat] has moved and rebuild it.
     */
    private var configuredFormat: Int = 0

    /**
     * Post-processing over the finished frame - see [FullscreenFilterChain]. Empty by default, in which
     * case [render] hands the swapchain texture straight to its caller as it always did.
     */
    val filters = FullscreenFilterChain()

    var width: Int = 0
    var height: Int = 0

    private var scope: CoroutineScope? = null

    @Volatile
    private var pendingSurface: Surface? = null

    internal val hasLiveSurface get() = pendingSurface?.isValid == true

    @Volatile
    internal var surfaceFailure: String? = null
        private set

    @Volatile
    private var resizePending = false

    @Synchronized
    fun init(scope: CoroutineScope, surface: Surface, width: Int, height: Int) {
        pendingSurface = surface
        if (!isAvailable) {
            Log.w("WebGpuRenderer", "init called but WebGPU not available: $unavailableReason")
            return
        }
        this.scope = scope
        surfaceFailure = null
        this.width = width.coerceIn(0, MAX_SURFACE_DIMENSION)
        this.height = height.coerceIn(0, MAX_SURFACE_DIMENSION)
        onRenderThread {
            if (!isAvailable || pendingSurface !== surface || this.surface != null) return@onRenderThread
            // A new viewer starts a session. Replacing its swapchain must keep live HDR images.
            Hdr.resetContent()
            if (this.width >= MIN_SURFACE_DIMENSION && this.height >= MIN_SURFACE_DIMENSION) {
                createSurface()
            }
        }
    }

    @Synchronized
    fun resize(width: Int, height: Int) {
        if (!isAvailable) return
        val w = width.coerceIn(0, MAX_SURFACE_DIMENSION)
        val h = height.coerceIn(0, MAX_SURFACE_DIMENSION)
        if (w == this.width && h == this.height && surface != null) return
        this.width = w
        this.height = h

        // A resize can arrive between swapchain loss and retry. Only the next frame may
        // acquire another native window, under the same lock that released the old one.
        resizePending = true
    }

    /** Dispatches only when not already on the render thread, which would deadlock. */
    private fun onRenderThread(block: () -> Unit) {
        if (Thread.currentThread().name == "WebGPU-Render-Thread") {
            block()
        } else {
            runBlocking(dispatcher) { block() }
        }
    }

    /** On the render thread, at first attachment or under the frame lock on a retry. */
    private fun createSurface() {
        val pending = pendingSurface ?: return
        if (!isAvailable || surface != null || retirement.pending(pending) || !pending.isValid) return
        var created: GPUSurface? = null
        try {
            window = windowFromSurface(pending)
            created = instance.createSurface(
                GPUSurfaceDescriptor(
                    surfaceSourceAndroidNativeWindow = GPUSurfaceSourceAndroidNativeWindow(window)
                )
            )
            created.apply {
                // Before the first latch, so the swapchain is configured knowing
                // whether float is even available.
                Hdr.resolve(this, adapter)
                Hdr.latchFrameFormat()
                configure(
                    GPUSurfaceConfiguration(
                        device,
                        this@WebGpuRenderer.width,
                        this@WebGpuRenderer.height,
                        Hdr.frameFormat,
                        TextureUsage.RenderAttachment
                    )
                )
                this@WebGpuRenderer.configuredFormat = Hdr.frameFormat
            }
            surfaceFailure = null
            this@WebGpuRenderer.surface = created
        } catch (e: Throwable) {
            try {
                closeSurface(created)
            } finally {
                releaseWindow()
            }
            if (e is CancellationException || e is Error && e !is OutOfMemoryError) throw e
            surfaceFailure = "render surface creation failed"
            Log.e("WebGpuRenderer", "Surface creation failed", e)
        }
    }

    suspend fun render(fn: suspend (GPUCommandEncoder, GPUTexture) -> Unit): FrameResult {
        if (!isAvailable) return FrameResult.Unavailable
        val startTime = if (profilingEnabled) System.nanoTime() else 0L

        // Never hold the frame lock while waiting. Cleanup must be able to retire the owner.
        val owner = pendingSurface
        if (surface == null && owner != null && retirement.pending(owner)) {
            if (!owner.isValid) return FrameResult.Unavailable
            try {
                retirement.drain(owner)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("WebGpuRenderer", "Surface retirement failed", e)
                return if (isAvailable) FrameResult.Retry else FrameResult.Unavailable
            }
        }

        mutex.withLock {
            if (!isAvailable || owner !== pendingSurface) return FrameResult.Unavailable
            currentCoroutineContext().ensureActive()
            // A stale surface from before a resize shrunk below this would otherwise still reach
            // getCurrentTexture - [createSurface]/[reconfigure] refuse to configure one this small.
            if (width < MIN_SURFACE_DIMENSION || height < MIN_SURFACE_DIMENSION) {
                surfaceFailure = null
                return FrameResult.Unavailable
            }
            if (surface == null) {
                if (!hasLiveSurface) return FrameResult.Unavailable
                resizePending = false
                createSurface()
            }
            val surface = surface ?: return FrameResult.Retry

            // Between frames and under the lock - the only place a rebuild is safe.
            if (resizePending) {
                resizePending = false
                if (!reconfigure(surface)) return FrameResult.Retry
            }

            // An HDR image arriving, or the last one leaving, changes what the swapchain should
            // be. Here rather than at the decode: the format can only change between frames, and
            // this is the one place guaranteed to be between them - hence the latch too.
            try {
                Hdr.latchFrameFormat()
                if (Hdr.frameFormat != configuredFormat) {
                    if (!reconfigure(surface)) return FrameResult.Retry
                    Hdr.syncPresentation()
                } else if (Hdr.consumePresentationDirty()) {
                    // Same format, but a brighter image arrived (or the brightest was freed), so
                    // the headroom asked of the display has moved.
                    Hdr.syncPresentation()
                }
            } catch (e: Exception) {
                // Escaping would end the frame loop.
                Log.e("WebGpuRenderer", "HDR presentation update failed", e)
            }

            val current = try {
                surface.getCurrentTexture()
            } catch (e: Exception) {
                Log.w("WebGpuRenderer", "Failed to get current texture", e)
                return FrameResult.Retry
            }

            if (!isAvailable) return FrameResult.Unavailable
            // A non-success status hands back a null texture, and every GPUTexture read goes
            // straight through its handle - so one segfaults rather than throws. Outdated means
            // a window resize under a frame already in flight.
            val texture = current.texture
            if (!current.status.isSurfaceSuccess() || texture.handle == 0L) {
                Log.w(
                    "WebGpuRenderer",
                    "No surface texture: ${SurfaceGetCurrentTextureStatus.toString(current.status)}"
                )
                if (texture.handle != 0L) texture.close()
                if (current.status == SurfaceGetCurrentTextureStatus.Lost) {
                    return surfaceLost()
                }
                reconfigure(surface)
                return FrameResult.Retry
            }

            val result = try {
                currentCoroutineContext().ensureActive()
                presentFrame {
                    val encoder = device.createCommandEncoder()
                    try {
                        fn(encoder, filters.beginFrame(texture))
                        currentCoroutineContext().ensureActive()
                        if (!isAvailable) return FrameResult.Unavailable
                        filters.endFrame(encoder, texture)
                        encoder.submit()
                    } finally {
                        if (isAvailable) encoder.close()
                    }
                    if (!isAvailable) return FrameResult.Unavailable
                    surface.present()
                }
            } finally {
                if (isAvailable) texture.close()
            }
            surfaceFailure = if (result == FrameResult.Unavailable) "render out of memory" else null
            if (result != FrameResult.Drawn) return result
        }

        if (profilingEnabled) {
            val frameTime = System.nanoTime() - startTime
            recordFrameTime(frameTime)
            Log.d(
                "WebGpuRenderer", "Frame: %.2fms | Avg: %.2fms | FPS: %.1f".format(
                    frameTime / 1_000_000f, recentAvgFrameTimeMs, estimatedFps
                )
            )
        }

        return FrameResult.Drawn
    }

    /** Rebuild the swapchain at the size [init] was last given. Must hold [mutex]. */
    private fun reconfigure(surface: GPUSurface): Boolean {
        if (width < MIN_SURFACE_DIMENSION || height < MIN_SURFACE_DIMENSION) return false
        return try {
            surface.configure(
                GPUSurfaceConfiguration(
                    device, width, height, Hdr.frameFormat, TextureUsage.RenderAttachment
                )
            )
            configuredFormat = Hdr.frameFormat
            true
        } catch (e: Exception) {
            resizePending = true
            Log.w("WebGpuRenderer", "Failed to reconfigure surface", e)
            false
        }
    }

    // Vulkan holds its own window reference until the surface is closed.
    private fun releaseWindow() {
        if (window != 0L) {
            NativeWindow.release(window)
            window = 0L
        }
    }

    /** Called under the render lock. A lost swapchain can be rebuilt on a live Android surface. */
    internal fun surfaceLost(): FrameResult {
        releaseSurface()
        return if (hasLiveSurface) FrameResult.Retry else FrameResult.Unavailable
    }

    private fun closeSurface(old: GPUSurface?) {
        if (old == null || deviceLost) return
        old.close()
        pendingSurface?.let { retirement.closed(it) }
    }

    private fun releaseSurface() {
        val old = surface
        surface = null
        try {
            closeSurface(old)
        } finally {
            releaseWindow()
            resizePending = false
            surfaceFailure = null
        }
    }

    fun cleanup() {
        // Check if already on dispatcher thread to avoid deadlock
        val isOnDispatcherThread = Thread.currentThread().name == "WebGPU-Render-Thread"

        val doCleanup: suspend () -> Unit = {
            mutex.withLock {
                // Once the device is lost there is nothing to free, and calling into its objects
                // crashed in native code.
                try {
                    if (!deviceLost) filters.cleanup()
                } finally {
                    try {
                        releaseSurface()
                    } finally {
                        pendingSurface = null
                    }
                }
            }
        }

        if (isOnDispatcherThread && mutex.isLocked) {
            // The mutex holder is on this thread: blocking would deadlock.
            CoroutineScope(dispatcher).launch { doCleanup() }
        } else if (isOnDispatcherThread) {
            // Already on dispatcher, run synchronously
            runBlocking {
                doCleanup()
            }
        } else {
            runBlocking(dispatcher) {
                doCleanup()
            }
        }
    }
}

/** A failed submit or present never counts as a displayed frame. */
internal inline fun presentFrame(draw: () -> Unit): FrameResult = try {
    draw()
    FrameResult.Drawn
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.e("WebGpuRenderer", "Render error", e)
    FrameResult.Retry
} catch (e: OutOfMemoryError) {
    Log.e("WebGpuRenderer", "Out of memory rendering", e)
    FrameResult.Unavailable
}

/** Suboptimal still draws - it only asks to be reconfigured eventually. */
private fun Int.isSurfaceSuccess(): Boolean =
    this == SurfaceGetCurrentTextureStatus.SuccessOptimal ||
            this == SurfaceGetCurrentTextureStatus.SuccessSuboptimal
