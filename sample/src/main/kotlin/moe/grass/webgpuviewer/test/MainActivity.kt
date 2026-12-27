package ca.mpreg.webgpuviewer.test

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import ca.mpreg.imagedecoder.ImageDecoder
import ca.mpreg.webgpuviewer.renderer.Image
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer
import ca.mpreg.webgpuviewer.test.databinding.MainActivityBinding
import ca.mpreg.webgpuviewer.viewer.ImagePage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.EmptyCoroutineContext

/** A continuous strip of the bundled images. */
class MainActivity : AppCompatActivity() {
    private lateinit var binding: MainActivityBinding

    // Render dispatcher only: fetchPage reads it there.
    private val pages = ArrayList<ImagePage>()

    // fetchPage's indexes are relative to the current page.
    @Volatile
    private var current = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            if (!withContext(Dispatchers.Default) { WebGpuRenderer.isAvailable }) {
                finish()
                return@launch
            }
            showImages()
        }
    }

    private fun showImages() {
        binding = MainActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val state = binding.root.state
        state.fetchPage = { index -> pages.getOrNull(current + index) }
        state.onPageChange = { direction -> current += direction }

        lifecycleScope.launch(Dispatchers.IO) {
            for (name in ASSETS) {
                val image = assets.open(name).use { stream ->
                    ImageDecoder.open(stream).use { decoder ->
                        decoder.decodeNext().use { frame ->
                            Image(
                                frame.image, frame.width, frame.height,
                                hdr = decoder.isHdr, hdrHeadroom = decoder.hdrHeadroom,
                            )
                        }
                    }
                }
                var attached = false
                try {
                    withContext(WebGpuRenderer.dispatcher) {
                        pages += ImagePage.ImageSingle(image).apply {
                            parent = state
                            x = homeX
                            y = homeY
                            scale = homeScale
                        }
                        attached = true
                    }
                } finally {
                    if (!attached) image.cleanup()
                }
                state.invalidate()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!::binding.isInitialized) return
        // lifecycleScope is cancelled by now.
        WebGpuRenderer.dispatcher.dispatch(EmptyCoroutineContext) {
            pages.forEach { it.cleanup() }
            pages.clear()
        }
    }

    private companion object {
        val ASSETS = listOf("ref.png", "8192.webp", "anim-icos.webp")
    }
}
