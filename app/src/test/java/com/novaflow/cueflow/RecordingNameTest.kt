package com.novaflow.cueflow

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingNameTest {
    private val start = LocalDateTime.of(2026, 11, 16, 23, 59, 58)

    @Test fun namesUseTakeStartAndThreeSafeTitleWords() {
        val timeName = "2026-11-16_23-59-58.mp4"
        assertEquals(timeName, recordingName(RecordingNameStyle.START_TIME, start, "Hello"))
        for (title in listOf(null, "", "… / : 😀")) {
            assertEquals(timeName, recordingName(RecordingNameStyle.SCRIPT_TITLE, start, title))
        }
        assertEquals("2026-11-16_कैसे-pricing-works.mp4",
            recordingName(RecordingNameStyle.SCRIPT_TITLE, start, "कैसे / Pricing Works? More"))
        assertTrue(recordingName(RecordingNameStyle.SCRIPT_TITLE, start, "界".repeat(200)).toByteArray().size < 255)
    }

    @Test fun suffixesPreserveExistingTakes() {
        val name = "2026-11-16_a-title.mp4"
        assertEquals(name, availableRecordingName(name, emptySet()))
        assertEquals("2026-11-16_a-title-3.mp4", availableRecordingName(name, setOf(name, "2026-11-16_a-title-2.mp4")))
    }
}
