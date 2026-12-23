package io.github.martinzitka.trailog.core.recording

import kotlin.test.Test
import kotlin.test.assertTrue

class RecordingEngineNamingTest {

    @Test
    fun `no engine method overrides the JVM's garbage-collection hook`() {
        // A public no-argument finalize() on an implementation overrides Object.finalize, so the
        // garbage collector calls it on any engine it collects. When the engine's "complete this
        // recording" command had that name, a collected test engine finished its session on the
        // finalizer thread against a closed database. Completing a recording must only ever
        // happen because someone asked for it.
        val hooks = RecordingEngine::class.java.methods.filter {
            it.name == "finalize" && it.parameterCount == 0
        }
        assertTrue(hooks.isEmpty(), "RecordingEngine declares $hooks")
    }
}
