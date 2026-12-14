package com.openminis.app.provider.openai

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [review-F1] Pins the Android `org.json` reference the native renderer is
 * compared against: libcore's `JSONStringer.string` escapes '/' as "\/" (the
 * RFC-minimal `org.json:json` artifact on the plain JVM classpath does not —
 * that is why a JVM byte-compare cannot stand in for the device).
 *
 * Rust side of the same contract: `slash_is_escaped_like_android_org_json`
 * in `src/native/miniscore/src/body_tests.rs`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AndroidJsonSlashTest {

    @Test
    fun `android org json escapes every slash in a string value`() {
        val obj = org.json.JSONObject()
        obj.put("url", "data:image/jpeg;base64,a/b")
        assertEquals("{\"url\":\"data:image\\/jpeg;base64,a\\/b\"}", obj.toString())
    }

    @Test
    fun `slashes inside a nested tool argument escape once as string content`() {
        val args = org.json.JSONObject().put("path", "/var/minis/workspace/x.sh")
        val call = org.json.JSONObject().put("arguments", args.toString())
        // args.toString() already carries "\/" (Android escapes on the inner
        // serialization); putting it as a STRING value escapes every backslash
        // again: "\/" becomes "\\\/". The renderer does the same char-by-char
        // pass — this is the exact bytes of a tool_call arguments field.
        assertEquals(
            "{\"arguments\":\"{\\\"path\\\":\\\"\\\\\\/var\\\\\\/minis\\\\\\/workspace\\\\\\/x.sh\\\"}\"}",
            call.toString(),
        )
    }
}
