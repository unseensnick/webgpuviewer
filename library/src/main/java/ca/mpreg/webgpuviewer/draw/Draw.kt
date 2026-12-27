package ca.mpreg.webgpuviewer.draw

import androidx.webgpu.GPUCommandEncoder
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer
import ca.mpreg.webgpuviewer.renderer.submit

object Draw {
    internal val device get() = WebGpuRenderer.device

    fun submit(block: Draw.(GPUCommandEncoder) -> Unit) {
        device.createCommandEncoder().use { encoder ->
            block.invoke(this, encoder)
            encoder.submit()
        }
    }
}
