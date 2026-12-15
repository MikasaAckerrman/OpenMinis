package com.openminis.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** [P2-context-budget] The single wire/context ratio. */
class TokenEstimatorTest {

    @Test
    fun `empty input costs nothing`() {
        assertEquals(0, TokenEstimator.ofChars(0))
        assertEquals(0, TokenEstimator.ofText(""))
    }

    @Test
    fun `ceil at 3 point 5 chars per token`() {
        assertEquals(1, TokenEstimator.ofChars(1))
        assertEquals(1, TokenEstimator.ofChars(3))
        assertEquals(2, TokenEstimator.ofChars(4))
        assertEquals(29, TokenEstimator.ofChars(100))
        assertEquals(1_000, TokenEstimator.ofChars(3_500))
    }

    @Test
    fun `text uses the same ratio as chars`() {
        val text = "x".repeat(42)
        assertEquals(TokenEstimator.ofChars(42), TokenEstimator.ofText(text))
    }
}
