package ca.mpreg.webgpuviewer.viewer

import android.graphics.SurfaceTexture
import android.view.Surface
import ca.mpreg.webgpuviewer.renderer.FrameResult
import ca.mpreg.webgpuviewer.renderer.Hdr
import ca.mpreg.webgpuviewer.renderer.Image
import ca.mpreg.webgpuviewer.renderer.ImageFilterChain
import ca.mpreg.webgpuviewer.renderer.ImageFilterWgsl
import ca.mpreg.webgpuviewer.renderer.TileRenderer
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer
import ca.mpreg.webgpuviewer.renderer.presentFrame
import java.util.concurrent.CountDownLatch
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

@RunWith(RobolectricTestRunner::class)
class ViewerLifetimeTest {
    // A decoded image with no native textures, so these tests never need an adapter.
    private fun image(): Image = Image::class.java.getDeclaredConstructor(
        Integer.TYPE, Integer.TYPE, java.lang.Boolean.TYPE, java.lang.Float.TYPE
    ).apply { isAccessible = true }.newInstance(4, 4, true, 2f)

    @Test
    fun queuedWorkCannotReachALostDevice() = runBlocking {
        // Fake handles never cross JNI. Hold the dispatcher until both calls have queued.
        val renderer = WebGpuRenderer::class.java
        val fields = listOf("instance", "adapter", "device", "initError", "deviceLost")
            .associateWith { renderer.getDeclaredField(it).apply { isAccessible = true } }
        val original = fields.mapValues { it.value.get(null) }
        val gate = CountDownLatch(1)
        val executor = WebGpuRenderer.dispatcher
        try {
            for (name in listOf("instance", "adapter", "device")) {
                val field = fields.getValue(name)
                val ctor = field.type.getDeclaredConstructor(java.lang.Long.TYPE)
                ctor.isAccessible = true
                field.set(null, ctor.newInstance(1L))
            }
            fields.getValue("initError").set(null, null)
            fields.getValue("deviceLost").set(null, false)
            check(WebGpuRenderer.isAvailable)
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
            fields.getValue("deviceLost").set(null, true)
            gate.countDown()
            val errors = listOf(uploaded.await(), locked.await())
            assertEquals(0, calls)
            assertEquals(2, errors.filterIsInstance<IllegalStateException>().size)
            assertEquals(1, updates)

            // Enter the dispatcher first, then lose the device while waiting for the mutex.
            fields.getValue("deviceLost").set(null, false)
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
                WebGpuRenderer.onDispatcher { fields.getValue("deviceLost").set(null, true) }
            } finally {
                unlock.complete(Unit)
            }
            holder.await()
            assertEquals(IllegalStateException::class.java, waiter.await()?.javaClass)
            assertEquals(0, calls)
        } finally {
            gate.countDown()
            fields.forEach { (name, field) -> field.set(null, original[name]) }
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

    @Test
    fun redrawReclaimsLiveImageButCannotReviveAnEvictedOne() {
        val image = image()
        val claims = Hdr::class.java.getDeclaredField("liveHdrClaims").apply { isAccessible = true }
        fun count() = (claims.get(Hdr) as List<*>).size
        Hdr.resetContent()
        try {
            Hdr.noteHdrDrawn(image, 2f)
            assertEquals(1, count())
            image.releaseHdr()
            assertEquals(0, count())
            Hdr.noteHdrDrawn(image, 2f)
            assertEquals(0, count())
        } finally {
            Hdr.resetContent()
        }
    }
}
