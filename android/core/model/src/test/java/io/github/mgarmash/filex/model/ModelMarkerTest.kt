package io.github.mgarmash.filex.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ModelMarkerTest {
    @Test
    fun modelMarkerIsStable() {
        assertEquals("filex-model", MODEL_NAME)
    }
}
