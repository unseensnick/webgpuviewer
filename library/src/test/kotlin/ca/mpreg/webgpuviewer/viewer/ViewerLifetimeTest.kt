package ca.mpreg.webgpuviewer.viewer

import android.graphics.SurfaceTexture
import android.view.Surface
import androidx.webgpu.GPUCommandBuffer
import androidx.webgpu.GPUDevice
import androidx.webgpu.GPUInstance
import androidx.webgpu.GPUQueue
import androidx.webgpu.GPURequestCallback
import androidx.webgpu.GPUSurface
import androidx.webgpu.GPUTexture
import androidx.webgpu.helper.Util
import ca.mpreg.webgpuviewer.renderer.FrameResult
import ca.mpreg.webgpuviewer.renderer.Hdr
import ca.mpreg.webgpuviewer.renderer.Image
import ca.mpreg.webgpuviewer.renderer.ImageFilterChain
import ca.mpreg.webgpuviewer.renderer.ImageFilterWgsl
import ca.mpreg.webgpuviewer.renderer.SurfaceRetirement
import ca.mpreg.webgpuviewer.renderer.TileRenderer
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer
import ca.mpreg.webgpuviewer.renderer.presentFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
class ViewerLifetimeTest {
    // A decoded image with no native textures, so these tests never need an adapter.
    private fun image(): Image = Image::class.java.getDeclaredConstructor(
        Integer.TYPE, Integer.TYPE, java.lang.Boolean.TYPE, java.lang.Float.TYPE
    ).apply { isAccessible = true }.newInstance(4, 4, true, 2f)

    // Fake handles must never cross JNI.
    private fun withDevice(test: suspend CoroutineScope.((Boolean) -> Unit) -> Unit) = runBlocking {
        val renderer = WebGpuRenderer::class.java
        val fields = listOf("instance", "adapter", "device", "initError", "deviceLost")
            .associateWith { renderer.getDeclaredField(it).apply { isAccessible = true } }
        val original = fields.mapValues { it.value.get(null) }
        try {
            for (name in listOf("instance", "adapter", "device")) {
                val field = fields.getValue(name)
                val ctor = field.type.getDeclaredConstructor(java.lang.Long.TYPE)
                ctor.isAccessible = true
                field.set(null, ctor.newInstance(1L))
            }
            fields.getValue("initError").set(null, null)
            val deviceLost = fields.getValue("deviceLost")
            deviceLost.set(null, false)
            check(WebGpuRenderer.isAvailable)
            test { deviceLost.set(null, it) }
        } finally {
            fields.forEach { (name, field) -> field.set(null, original[name]) }
        }
    }

    @Test
    fun queuedWorkCannotReachALostDevice() = withDevice { setLost ->
        val gate = CountDownLatch(1)
        val executor = WebGpuRenderer.dispatcher
        try {
            val filter = ImageFilterWgsl(
                """
                //!PARAM sharpness
                //!DEFAULT 1
                //!HOOK MAIN
                //!BIND HOOKED
                //!COMPUTE 8 8
                override sharpness: f32;
                @group(0) @binding(0) var t: texture_2d<f32>;
                @group(0) @binding(1) var o: texture_storage_2d<rgba16float, write>;
                @compute @workgroup_size(8, 8)
                fn main(@builtin(global_invocation_id) id: vec3<u32>) {}
                """.trimIndent()
            )
            var updates = 0
            filter.onUpdate = { updates++ }
            filter["sharpness"] = 2f
            withContext(executor) { assertEquals(1, updates) }
            executor.dispatch(coroutineContext) { gate.await(10, TimeUnit.SECONDS) }
            filter["sharpness"] = 3f
            var calls = 0
            val uploaded = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { WebGpuRenderer.onDispatcher { calls++ } }.exceptionOrNull()
            }
            val locked = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { WebGpuRenderer.withContext { calls++ } }.exceptionOrNull()
            }
            setLost(true)
            gate.countDown()
            val errors = listOf(uploaded.await(), locked.await())
            assertEquals(0, calls)
            assertEquals(2, errors.filterIsInstance<IllegalStateException>().size)
            assertEquals(1, updates)

            // Enter the dispatcher first, then lose the device while waiting for the mutex.
            setLost(false)
            val entered = CompletableDeferred<Unit>()
            val unlock = CompletableDeferred<Unit>()
            val holder = async {
                WebGpuRenderer.withContext {
                    entered.complete(Unit)
                    unlock.await()
                }
            }
            entered.await()
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { WebGpuRenderer.withContext { calls++ } }.exceptionOrNull()
            }
            try {
                WebGpuRenderer.onDispatcher { setLost(true) }
            } finally {
                unlock.complete(Unit)
            }
            holder.await()
            assertEquals(IllegalStateException::class.java, waiter.await()?.javaClass)
            assertEquals(0, calls)
        } finally {
            gate.countDown()
        }
    }

    // A real active filter freezes timestamp probes, so only the tiles actually cut can train
    // the cost model. Drive the render-thread state directly without needing a GPU.
    private fun hdrTiles(test: (TileRenderer) -> Unit) {
        val tiles = TileRenderer {}
        val chain = TileRenderer::class.java.getDeclaredField("imageChain")
            .apply { isAccessible = true }.get(tiles) as ImageFilterChain
        chain.filters = listOf(ImageFilterWgsl("""
            //!HOOK MAIN
            //!BIND HOOKED
            //!COMPUTE 8 8
            @group(0) @binding(0) var t: texture_2d<f32>;
            @group(0) @binding(1) var o: texture_storage_2d<rgba16float, write>;
            @compute @workgroup_size(8, 8)
            fn main(@builtin(global_invocation_id) id: vec3<u32>) {}
        """.trimIndent()))
        val format = Hdr::class.java.getDeclaredField("frameFormat").apply { isAccessible = true }
        val oldFormat = format.getInt(null)
        try {
            format.setInt(null, androidx.webgpu.TextureFormat.RGBA16Float)
            test(tiles)
        } finally {
            format.setInt(null, oldFormat)
        }
    }

    @Test
    fun stagedTileSelectionTracksTheRenderedGrid() = hdrTiles { tiles ->
        tiles.setViewport(1440, 3200)
        repeat(16) { tiles.recordTileCost(tiles.preferredTileSize, 10_000.0) }
        assertEquals(256, tiles.preferredTileSize)
        assertEquals(10_000.0, tiles.estimatedNs(256, 0), 0.01)
        repeat(6) { tiles.recordTileCost(tiles.preferredTileSize, 100_000_000.0) }
        assertEquals(128, tiles.preferredTileSize)
        // A queued 256px tile must still be billed at its own size.
        assertEquals(20_008_000.0, tiles.estimatedNs(256, 0), 0.01)
    }

    @Test
    fun fastPagedTilesKeepRoomToPan() = hdrTiles { tiles ->
        for ((w, h) in listOf(1856 to 2160, 2160 to 1856)) {
            tiles.setViewport(w, h)
            repeat(16) { tiles.recordTileCost(tiles.preferredTileSize, 10_000.0) }
            assertEquals(128, tiles.preferredTileSize)
        }
        // A smaller viewport can afford both the larger grid and the margin.
        tiles.setViewport(1080, 1920)
        repeat(16) { tiles.recordTileCost(tiles.preferredTileSize, 10_000.0) }
        assertEquals(256, tiles.preferredTileSize)
    }

    @Implements(GPUTexture::class, isInAndroidSdk = false)
    class FoldTexture {
        @Implementation
        fun getWidth() = 1856
        @Implementation
        fun getHeight() = 2160
    }

    @Test
    @Config(instrumentedPackages = ["androidx.webgpu"], shadows = [FoldTexture::class])
    fun fittedPagesRecoverTheirLearnedSizeAfterPanning() = hdrTiles { tiles ->
        fun page(w: Int, h: Int) = object : ImagePage.ImageSingle(null) {
            override val width = w
            override val height = h
            override val hasUploadedImage = true
        }.apply { homeScale = 1f }
        val fitted = page(1856, 2160)
        val tall = page(1856, 3240)
        val dst = Trace.handle(GPUTexture::class.java)
        val grids = TileRenderer::class.java.getDeclaredField("pages")
            .apply { isAccessible = true }.get(tiles) as Map<*, *>
        fun gridSize(page: ImagePage.ImageSingle): Int {
            val grid = checkNotNull(grids[page])
            return grid.javaClass.getDeclaredField("tileSize").apply { isAccessible = true }.getInt(grid)
        }
        fun draw(page: ImagePage.ImageSingle, scale: Float): Int {
            page.scale = scale
            tiles.ensureTiles(page, 1856, 2160)
            assertEquals(tiles.preferredTileSize, gridSize(page))
            return tiles.preferredTileSize
        }

        assertEquals(128, draw(fitted, 1f))
        repeat(16) { tiles.recordTileCost(draw(fitted, 1f), 10_000.0) }
        assertEquals(256, draw(fitted, 1f))
        repeat(3) {
            assertEquals(128, draw(fitted, 2f))
            repeat(8) { tiles.recordTileCost(tiles.preferredTileSize, 10_000.0) }
            assertEquals(128, tiles.preferredTileSize)
            assertEquals(256, draw(fitted, 1f))
            // Fit-width content can pan even at home. A neighbour must keep its own grid.
            tiles.prewarm(tall, dst)
            assertEquals(128, gridSize(tall))
            assertEquals(256, tiles.preferredTileSize)
            assertEquals(128, draw(tall, 1f))
            tiles.prewarm(fitted, dst)
            assertEquals(256, gridSize(fitted))
            assertEquals(128, tiles.preferredTileSize)
            assertEquals(256, draw(fitted, 1f))
        }
        repeat(6) { tiles.recordTileCost(draw(fitted, 1f), 100_000_000.0) }
        assertEquals(128, draw(fitted, 1f))
    }

    @Test
    fun scrollingAcrossHdrPageBoundariesKeepsTheGrid() = hdrTiles { tiles ->
        val sizes = listOf(1, 2, 1, 6, 2, 1).map {
            tiles.continuousPages = it
            tiles.setViewport(1440, 3200)
            repeat(8) { tiles.recordTileCost(tiles.preferredTileSize, 10_000.0) }
            tiles.preferredTileSize
        }
        assertEquals(List(6) { 128 }, sizes)
        // Two pages fit with a margin. Three can only fit without one, which would otherwise
        // make a larger edge-to-edge grid eligible halfway through the scroll.
        for (pages in listOf(2, 3, 2)) {
            tiles.continuousPages = pages
            tiles.setViewport(1536, 2816)
            repeat(8) { tiles.recordTileCost(tiles.preferredTileSize, 10_000.0) }
            assertEquals(128, tiles.preferredTileSize)
        }
        // A different viewport can use larger tiles again, until a dense strip needs room.
        tiles.setViewport(1080, 1920)
        repeat(8) { tiles.recordTileCost(tiles.preferredTileSize, 10_000.0) }
        assertEquals(256, tiles.preferredTileSize)
        for (pages in listOf(5, 2, 1)) {
            tiles.continuousPages = pages
            tiles.setViewport(1080, 1920)
            repeat(8) { tiles.recordTileCost(tiles.preferredTileSize, 10_000.0) }
            assertEquals(128, tiles.preferredTileSize)
        }
        tiles.continuousPages = 0
        tiles.continuousPages = 1
        tiles.setViewport(1080, 1920)
        repeat(8) { tiles.recordTileCost(tiles.preferredTileSize, 10_000.0) }
        assertEquals(256, tiles.preferredTileSize)
    }

    @Test
    fun cancelledSurfaceDoesNotReportLateFailure() = runBlocking {
        val state = ImageViewerState()
        var outages = 0
        state.onRenderUnavailable = { outages++ }
        val surface = Surface(SurfaceTexture(0))
        state.renderer.init(this, surface, 64, 64)
        assertEquals(FrameResult.Retry, state.renderer.surfaceLost())
        launch {
            // Acquisition can return synchronously after the surface coroutine is cancelled.
            coroutineContext[Job]!!.cancel()
            state.handleFrameResult(FrameResult.Unavailable, this)
        }.join()
        launch {
            state.handleFrameResult(FrameResult.Unavailable, this)
            coroutineContext[Job]!!.cancel()
        }.join()
        state.handleFrameResult(FrameResult.Drawn, this)
        state.handleFrameResult(FrameResult.Unavailable, this)
        state.handleFrameResult(FrameResult.Drawn, this)
        yield()
        state.handleFrameResult(FrameResult.Unavailable, this)
        surface.release()
        assertEquals(FrameResult.Unavailable, state.renderer.surfaceLost())
        yield()
        assertEquals(0, outages)
    }

    @Test
    fun failedPresentationRetriesAndReportsOnlyOneOutageUntilSuccess() = runBlocking {
        val state = ImageViewerState()
        val surface = Surface(SurfaceTexture(0))
        state.renderer.init(this, surface, 64, 64)
        var outages = 0
        state.onRenderUnavailable = { outages++ }
        val failed = presentFrame { error("submission failed") }
        assertEquals(FrameResult.Retry, failed)
        state.handleFrameResult(failed, this)
        yield()
        assertEquals(0, outages)
        repeat(30) { state.handleFrameResult(failed, this) }
        yield()
        assertEquals(1, outages)
        state.handleFrameResult(presentFrame {}, this)
        state.handleFrameResult(presentFrame { throw OutOfMemoryError() }, this)
        yield()
        assertEquals(2, outages)
        surface.release()
    }

    @Test(expected = CancellationException::class)
    fun cancelledPresentationDoesNotRetry() {
        presentFrame { throw CancellationException() }
    }

    @Test
    fun cancelledScopeStillReleasesAnimationOnce() {
        val page = ImagePage.ImageSingle(image()).apply {
            scope = CoroutineScope(Job().also { it.cancel() } + Dispatchers.Unconfined)
        }
        var released = 0
        page.animate(10, { released++ }) { error("Cancelled animation ran") }
        assertEquals(1, released)
        page.cleanup()
        assertEquals(1, released)
    }

    private fun claimCount(): Int {
        val claims = Hdr::class.java.getDeclaredField("liveHdrClaims").apply { isAccessible = true }
        return (claims.get(Hdr) as List<*>).size
    }

    @Test
    fun replacingTheSameWindowNeedsACompletedSerialAfterClose() = runBlocking {
        val texture = SurfaceTexture(0)
        val owner = Surface(texture)
        val otherTexture = SurfaceTexture(0)
        val other = Surface(otherTexture)
        val gate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val retirement = SurfaceRetirement(
            submit = { events += "submit" },
            complete = { gate.await(); events += "complete" },
        )
        try {
            retirement.drain(owner)
            retirement.closed(owner)
            retirement.drain(other)
            assertEquals(emptyList<String>(), events)

            val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { retirement.drain(owner) }
            assertEquals(listOf("submit"), events)
            cancelled.cancel()
            cancelled.join()
            check(retirement.pending(owner))

            val replacement = launch(start = CoroutineStart.UNDISPATCHED) { retirement.drain(owner) }
            check(retirement.pending(owner))
            gate.complete(Unit)
            replacement.join()
            check(!retirement.pending(owner))
            retirement.drain(owner)
            assertEquals(listOf("submit", "submit", "complete"), events)
        } finally {
            owner.release()
            texture.release()
            other.release()
            otherTexture.release()
        }
    }

    // Replace only the native calls. The real renderer must connect loss, close, queue
    // completion and reacquisition, including when the first retry is cancelled.
    private object Trace {
        val events = mutableListOf<String>()
        var complete: (() -> Unit)? = null

        fun <T> handle(type: Class<T>): T = type.getDeclaredConstructor(java.lang.Long.TYPE)
            .apply { isAccessible = true }.newInstance(1L)
    }

    @Implements(GPUSurface::class, isInAndroidSdk = false)
    class FakeSurface {
        @Implementation
        fun close() { Trace.events += "close" }
    }

    @Implements(GPUDevice::class, isInAndroidSdk = false)
    class FakeDevice {
        @Implementation
        fun getQueue() = Trace.handle(GPUQueue::class.java)
    }

    @Implements(GPUQueue::class, isInAndroidSdk = false)
    class FakeQueue {
        @Implementation
        fun submit(commands: Array<GPUCommandBuffer>) {
            assertEquals(0, commands.size)
            Trace.events += "submit"
        }

        @Implementation
        fun onSubmittedWorkDone(executor: Executor, callback: GPURequestCallback<Unit>) {
            Trace.complete = { executor.execute { callback.onResult(Unit) } }
        }
    }

    @Implements(GPUInstance::class, isInAndroidSdk = false)
    class FakeInstance {
        @Implementation
        fun processEvents() = Unit
    }

    @Implements(Util::class, isInAndroidSdk = false)
    class FakeWindow {
        @Implementation
        fun windowFromSurface(surface: Surface): Long {
            check(surface.isValid)
            Trace.events += "acquire"
            error("Stop at the native window boundary")
        }
    }

    @Test(timeout = 10_000)
    @Config(
        instrumentedPackages = ["androidx.webgpu"],
        shadows = [FakeSurface::class, FakeDevice::class, FakeQueue::class, FakeInstance::class, FakeWindow::class],
    )
    fun rendererRetiresTheLostWindowBeforeReacquiringIt() = withDevice {
        val renderer = WebGpuRenderer()
        val texture = SurfaceTexture(0)
        val owner = Surface(texture)
        Trace.events.clear()
        try {
            renderer.init(this, owner, 0, 0)
            WebGpuRenderer::class.java.getDeclaredField("surface").apply {
                isAccessible = true
                set(renderer, Trace.handle(GPUSurface::class.java))
            }
            assertEquals(FrameResult.Retry, renderer.surfaceLost())
            renderer.resize(800, 1200)
            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                renderer.render { _, _ -> error("Unexpected frame") }
            }
            assertEquals(listOf("close", "submit"), Trace.events)
            first.cancel()
            first.join()
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                renderer.render { _, _ -> error("Unexpected frame") }
            }
            assertEquals(listOf("close", "submit", "submit"), Trace.events)
            checkNotNull(Trace.complete).invoke()
            assertEquals(FrameResult.Retry, second.await())
            assertEquals(listOf("close", "submit", "submit", "acquire"), Trace.events)
        } finally {
            Trace.complete = null
            owner.release()
            texture.release()
        }
    }

    @Test
    fun resizeAfterSurfaceLossDefersRecoveryToTheNextFrame() = withDevice {
        val renderer = WebGpuRenderer()
        val texture = SurfaceTexture(0)
        val surface = object : Surface(texture) {
            var checks = 0
            // Allow the loss check, then stop before acquiring a native window.
            override fun isValid() = ++checks == 1
        }
        val image = image()
        try {
            renderer.init(this, surface, 0, 0)
            Hdr.noteHdrDrawn(image, 2f)
            assertEquals(FrameResult.Retry, renderer.surfaceLost())
            renderer.resize(800, 1200)
            assertEquals(1, surface.checks)
            assertEquals(1, claimCount())
            assertEquals(FrameResult.Unavailable, renderer.render { _, _ -> error("No live surface") })
            assertEquals(2, surface.checks)
            assertEquals(1, claimCount())
        } finally {
            image.releaseHdr()
            Hdr.resetContent()
            surface.release()
            texture.release()
        }
    }

    @Test
    fun redrawReclaimsLiveImageButCannotReviveAnEvictedOne() {
        val image = image()
        Hdr.resetContent()
        try {
            Hdr.noteHdrDrawn(image, 2f)
            assertEquals(1, claimCount())
            image.releaseHdr()
            assertEquals(0, claimCount())
            Hdr.noteHdrDrawn(image, 2f)
            assertEquals(0, claimCount())
        } finally {
            Hdr.resetContent()
        }
    }
}
