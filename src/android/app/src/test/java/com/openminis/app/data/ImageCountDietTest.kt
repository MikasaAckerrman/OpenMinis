package com.openminis.app.data

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P3-image-count-diet] The outbound image count view: newest images stay
 * inline, older ones become text placeholders that name their linuxPath,
 * and the current (last) message's images are never touched.
 */
class ImageCountDietTest {

    @After
    fun tearDown() {
        ImageCountDiet.mode = LiveDietMode.OFF
        ImageCountDiet.sink = null
    }

    private fun bytesFor(id: Int) = ByteArray(8) { (id * 10 + it).toByte() }

    private fun shot(id: Int, content: String = "screenshot $id"): LLMMessage =
        LLMMessage(
            role = LLMMessage.Role.USER,
            content = "",
            contentParts = listOf(
                AgentContentPart.ToolResult(
                    id = "call_$id",
                    name = "browser_use",
                    content = content,
                    imageData = bytesFor(id),
                    imageMimeType = "image/jpeg",
                    imageLinuxPath = "/var/minis/browser/shot_$id.jpg",
                ),
            ),
        )

    private fun shotHistory(n: Int): List<LLMMessage> = (1..n).map { shot(it) }

    @Test
    fun `keeps the newest five images and replaces older ones with path placeholders`() {
        val input = shotHistory(10)
        val view = ImageCountDiet.view(input)

        assertTrue(view.mutated)
        assertEquals(10, view.imagesTotal)
        assertEquals(5, view.imagesKept)
        assertEquals(5, view.imagesElided)
        assertEquals(1, view.currentImagesKept) // last message is protected
        assertEquals(5 * 8, view.bytesElided)
        assertEquals(10, view.messages.size)
        assertFalse("view must be a new list when it edits", view.messages === input)

        // Old five: ToolResult structural fields survive; bytes become a path stub.
        for (i in 0 until 5) {
            val orig = input[i].contentParts.single() as AgentContentPart.ToolResult
            val wire = view.messages[i].contentParts.single() as AgentContentPart.ToolResult
            assertNull(wire.imageData)
            assertNull(wire.imageMimeType)
            assertNull("elided ToolResult no longer claims an attached image", wire.imageLinuxPath)
            assertEquals(orig.id, wire.id)
            assertEquals(orig.name, wire.name)
            assertTrue(wire.content.startsWith("screenshot ${i + 1}"))
            assertTrue(wire.content.contains(ImageCountDiet.MARKER_PREFIX))
            assertTrue(
                "old image stub must name its path",
                wire.content.contains("/var/minis/browser/shot_${i + 1}.jpg"),
            )
            // The input history is untouched.
            assertNotNull(orig.imageData)
            assertEquals(8, orig.imageData!!.size)
            assertEquals("screenshot ${i + 1}", orig.content)
        }

        // Newest five: same message instances, bytes intact.
        for (i in 5 until 10) {
            assertSame(input[i], view.messages[i])
            val part = view.messages[i].contentParts.single() as AgentContentPart.ToolResult
            assertNotNull(part.imageData)
            assertEquals(8, part.imageData!!.size)
        }
    }

    @Test
    fun `keepRecentImages three is honored`() {
        val input = shotHistory(8)
        val view = ImageCountDiet.view(input, keepRecentImages = 3)

        assertEquals(8, view.imagesTotal)
        assertEquals(3, view.imagesKept)
        assertEquals(5, view.imagesElided)
        assertEquals(1, view.currentImagesKept) // only the last message is protected
        for (i in 0 until 5) {
            val part = view.messages[i].contentParts.single() as AgentContentPart.ToolResult
            assertNull(part.imageData)
            assertTrue(part.content.contains("shot_${i + 1}.jpg"))
        }
        for (i in 5 until 8) {
            assertSame(input[i], view.messages[i])
        }
    }

    @Test
    fun `current message is untouched even when it exceeds the budget`() {
        val input = shotHistory(3) + LLMMessage(
            role = LLMMessage.Role.USER,
            content = "",
            contentParts = (1..4).map { i ->
                AgentContentPart.ImageData(
                    data = bytesFor(100 + i),
                    mimeType = "image/png",
                    linuxPath = "/var/minis/current_$i.png",
                )
            },
        )
        val view = ImageCountDiet.view(input, keepRecentImages = 3)

        assertEquals(7, view.imagesTotal)
        assertEquals(4, view.imagesKept)
        assertEquals(3, view.imagesElided)
        assertEquals(4, view.currentImagesKept)
        // Last message is the same instance: not one of its 4 images was touched.
        assertSame(input.last(), view.messages.last())
        assertEquals(
            4,
            view.messages.last().contentParts.count { it is AgentContentPart.ImageData },
        )
        // All older images were elided because the current message ate the budget.
        for (i in 0 until 3) {
            val part = view.messages[i].contentParts.single() as AgentContentPart.ToolResult
            assertNull(part.imageData)
            assertTrue(part.content.contains("shot_${i + 1}.jpg"))
        }
        assertNotNull((input[0].contentParts.single() as AgentContentPart.ToolResult).imageData)
    }

    @Test
    fun `last message image is protected and consumes the budget`() {
        val input = shotHistory(6)
        val view = ImageCountDiet.view(input, keepRecentImages = 3)

        assertEquals(3, view.imagesKept)
        assertEquals(3, view.imagesElided)
        // Images 4 and 5 plus the protected image 6 ride the wire; 1..3 are stubs.
        for (i in 0 until 3) {
            val part = view.messages[i].contentParts.single() as AgentContentPart.ToolResult
            assertNull(part.imageData)
        }
        for (i in 3 until 6) {
            assertSame(input[i], view.messages[i])
        }
    }

    @Test
    fun `current turn imageParts count toward the budget and stay untouched`() {
        val input = shotHistory(5)
        // Two current-turn attachments ride outside messages and are always kept.
        val view = ImageCountDiet.view(input, keepRecentImages = 5, currentImageCount = 2)

        assertEquals(7, view.imagesTotal)
        assertEquals(5, view.imagesKept)
        assertEquals(2, view.imagesElided)
        assertEquals(2 + 1, view.currentImagesKept) // 2 attachments + last history message
        // Two oldest history images elided; messages 3,4,5 stay inline (with 5's protection).
        for (i in 0 until 2) {
            val part = view.messages[i].contentParts.single() as AgentContentPart.ToolResult
            assertNull(part.imageData)
            assertTrue(part.content.contains("shot_${i + 1}.jpg"))
        }
        for (i in 2 until 5) {
            assertSame(input[i], view.messages[i])
        }
    }

    @Test
    fun `standalone ImageData becomes a Text placeholder in the same slot`() {
        val oldText = AgentContentPart.Text("before")
        val afterText = AgentContentPart.Text("after")
        val input = listOf(
            LLMMessage(
                role = LLMMessage.Role.USER,
                content = "",
                contentParts = listOf(
                    oldText,
                    AgentContentPart.ImageData(
                        data = bytesFor(1),
                        mimeType = "image/png",
                        linuxPath = "/var/minis/attachments/uploads/old.png",
                    ),
                    afterText,
                ),
            ),
            LLMMessage(
                role = LLMMessage.Role.USER,
                content = "",
                contentParts = listOf(
                    AgentContentPart.ImageData(
                        data = bytesFor(2),
                        mimeType = "image/png",
                        linuxPath = "/var/minis/attachments/uploads/current.png",
                    ),
                ),
            ),
        )
        val view = ImageCountDiet.view(input, keepRecentImages = 1)

        assertEquals(1, view.imagesElided)
        val parts = view.messages[0].contentParts
        assertEquals(3, parts.size)
        assertSame(oldText, parts[0])
        assertSame(afterText, parts[2])
        val stub = parts[1]
        assertTrue(stub is AgentContentPart.Text)
        assertTrue((stub as AgentContentPart.Text).text.contains(ImageCountDiet.MARKER_PREFIX))
        assertTrue(stub.text.contains("/var/minis/attachments/uploads/old.png"))
        // Current message untouched.
        assertSame(input[1], view.messages[1])
        assertEquals(1, view.imagesKept)
    }

    @Test
    fun `pathless image says re-attach instead of inventing a path`() {
        val input = listOf(
            LLMMessage(
                role = LLMMessage.Role.USER,
                content = "",
                contentParts = listOf(
                    AgentContentPart.ImageData(
                        data = bytesFor(1),
                        mimeType = "image/png",
                        linuxPath = null,
                    ),
                ),
            ),
            LLMMessage(
                role = LLMMessage.Role.USER,
                content = "",
                contentParts = listOf(
                    AgentContentPart.ToolResult(
                        id = "call_2",
                        name = "browser_use",
                        content = "ok",
                        imageData = bytesFor(2),
                        imageMimeType = "image/jpeg",
                        imageLinuxPath = null,
                    ),
                ),
            ),
        )
        val view = ImageCountDiet.view(input, keepRecentImages = 1)

        assertEquals(1, view.imagesElided)
        val stub = view.messages[0].contentParts.single() as AgentContentPart.Text
        assertTrue(stub.text.contains("original path unknown"))
        assertTrue(stub.text.contains("re-attach"))
        assertFalse(stub.text.contains("original at"))
    }

    @Test
    fun `output that fits is returned unchanged`() {
        val input = shotHistory(5)
        val view = ImageCountDiet.view(input)

        assertFalse(view.mutated)
        assertSame(input, view.messages)
        assertEquals(5, view.imagesTotal)
        assertEquals(5, view.imagesKept)
        assertEquals(0, view.imagesElided)

        val noImages = listOf(LLMMessage(LLMMessage.Role.USER, "hello"))
        val empty = ImageCountDiet.view(noImages)
        assertSame(noImages, empty.messages)
        assertEquals(0, empty.imagesTotal)
        assertEquals(0, empty.imagesKept)
    }

    @Test
    fun `gate honors off shadow and on`() {
        val input = shotHistory(7)
        val lines = ArrayList<String>()
        ImageCountDiet.sink = { lines.add(it) }

        ImageCountDiet.mode = LiveDietMode.OFF
        assertSame(input, ImageCountDiet.gate(input))
        assertTrue("off must stay silent", lines.isEmpty())

        ImageCountDiet.mode = LiveDietMode.SHADOW
        assertSame("shadow sends the legacy list", input, ImageCountDiet.gate(input))
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("[ImageDiet] mode=shadow wire=legacy"))
        assertTrue(lines[0].contains("images=5/7"))
        assertTrue(lines[0].contains("elided=2"))
        // History untouched in shadow too.
        assertNotNull((input[0].contentParts.single() as AgentContentPart.ToolResult).imageData)

        lines.clear()
        ImageCountDiet.mode = LiveDietMode.ON
        val wire = ImageCountDiet.gate(input)
        assertTrue(wire !== input)
        assertEquals(2, wire.take(2).count {
            (it.contentParts.single() as AgentContentPart.ToolResult).imageData == null
        })
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("[ImageDiet] mode=on wire=dieted"))
    }

    @Test
    fun `placeholder reports whole KB at least one`() {
        val p = ImageCountDiet.placeholder("/var/minis/browser/a.jpg", 2048)
        assertTrue(p.contains("2 KB inline image removed"))
        assertTrue(p.contains("read_image /var/minis/browser/a.jpg"))
        val tiny = ImageCountDiet.placeholder("  /tmp/x.png  ", 1)
        assertTrue(tiny.contains("1 KB inline image removed"))
        assertTrue(tiny.contains("original at /tmp/x.png"))
    }
}
