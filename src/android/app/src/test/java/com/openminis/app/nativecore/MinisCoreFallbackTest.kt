package com.openminis.app.nativecore

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [W3 Phase B] JVM-side contract of the bridge: with no libminiscore.so on the
 * unit-test JVM, class init must not throw, [MinisCore.available] must be
 * false, and both guarded calls must return null (the fallback contract the
 * OpenAIProvider gate relies on). isReturnDefaultValues=true keeps
 * android.util.Log from throwing the Stub! exception during init.
 */
class MinisCoreFallbackTest {

    @Test
    fun native_unavailable_null_contract() {
        assertFalse("JVM has no libminiscore.so — availability must be false", MinisCore.available)
        assertNull(MinisCore.parseSse("""{"choices":[]}""".toByteArray()))
        assertNull(MinisCore.renderBody(byteArrayOf(0, 0, 0, 0), byteArrayOf(0, 0, 0, 0)))
        assertNull(MinisCore.contextOp(1, """{"chars":1}""".toByteArray()))
    }
}
