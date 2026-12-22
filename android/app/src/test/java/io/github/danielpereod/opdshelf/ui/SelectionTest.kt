package io.github.danielpereod.opdshelf.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionTest {
    @Test
    fun selectAllTurnsIntoDeselectAll() {
        val shown = listOf("a", "b", "c")
        val some = listOf("b")
        assertFalse(allPicked(some, shown))
        val all = toggleAll(some, shown)
        assertEquals(listOf("b", "a", "c"), all)
        assertTrue(allPicked(all, shown))
        // Pressed again: nothing shown stays picked, which ends selecting
        assertEquals(emptyList<String>(), toggleAll(all, shown))
        // Books picked before a search narrowed the list stay picked
        assertEquals(listOf("z"), toggleAll(listOf("z", "a", "b", "c"), shown))
        assertFalse(allPicked(emptyList(), emptyList()))
    }
}
