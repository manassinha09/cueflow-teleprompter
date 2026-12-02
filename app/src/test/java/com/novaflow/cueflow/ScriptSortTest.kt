package com.novaflow.cueflow

import org.junit.Assert.assertEquals
import org.junit.Test

class ScriptSortTest {
    private val first = SavedScript("1", "zebra", "")
    private val second = SavedScript("2", "Alpha", "")
    private val recent = SavedScript("3", "alpha", "", 200L)
    private val earlier = SavedScript("4", "Beta", "", 100L)
    private val scripts = listOf(first, second, recent, earlier)

    @Test
    fun dateSortUsesSavedOrderForScriptsFromOlderVersions() {
        assertEquals(listOf(recent, earlier, second, first), ScriptSort.RECENT_FIRST.sorted(scripts))
        assertEquals(listOf(first, second, earlier, recent), ScriptSort.OLDEST_FIRST.sorted(scripts))
    }

    @Test
    fun nameSortIgnoresCaseAndPreservesTiesInBothDirections() {
        assertEquals(listOf(second, recent, earlier, first), ScriptSort.NAME_ASC.sorted(scripts))
        assertEquals(listOf(first, earlier, second, recent), ScriptSort.NAME_DESC.sorted(scripts))
    }
}
