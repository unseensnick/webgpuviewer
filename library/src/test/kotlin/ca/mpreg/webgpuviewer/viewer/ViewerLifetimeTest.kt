package ca.mpreg.webgpuviewer.viewer

import ca.mpreg.webgpuviewer.renderer.FrameResult
import ca.mpreg.webgpuviewer.renderer.Hdr
import ca.mpreg.webgpuviewer.renderer.Image
import ca.mpreg.webgpuviewer.renderer.ImageFilterWgsl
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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

    @Test
    fun failedPresentationRetriesAndReportsOnlyOneOutageUntilSuccess() {
        val state = ImageViewerState()
        var outages = 0
        state.onRenderUnavailable = { outages++ }
        val failed = presentFrame { error("submission failed") }
        assertEquals(FrameResult.Retry, failed)
        state.handleFrameResult(failed)
        assertEquals(0, outages)
        repeat(30) { state.handleFrameResult(failed) }
        assertEquals(1, outages)
        state.handleFrameResult(presentFrame {})
        state.handleFrameResult(presentFrame { throw OutOfMemoryError() })
        assertEquals(2, outages)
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
