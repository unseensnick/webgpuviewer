package ca.mpreg.webgpuviewer.viewer

import ca.mpreg.webgpuviewer.renderer.FrameResult
import ca.mpreg.webgpuviewer.renderer.Hdr
import ca.mpreg.webgpuviewer.renderer.Image
import ca.mpreg.webgpuviewer.renderer.presentFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
