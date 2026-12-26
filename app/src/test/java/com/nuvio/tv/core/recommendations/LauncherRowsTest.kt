package com.nuvio.tv.core.recommendations

import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherRowsTest {

    private val resolver: ContentResolver = mockk()
    private val table: Uri = mockk()

    @Test
    fun `only rows that hold every value are left alone`() {
        stored(
            mapOf("_id" to 1L, "title" to "A", "weight" to 5, "poster" to null),
            mapOf("_id" to 2L, "title" to "A", "weight" to 6, "poster" to null),
            mapOf("_id" to 3L, "title" to "A", "weight" to 5, "poster" to "stale"),
            mapOf("_id" to 4L, "title" to null, "weight" to 5, "poster" to null)
        )
        val wanted = values("title" to "A", "weight" to 5, "poster" to null)

        assertEquals(setOf(1L), resolver.rowsAlreadyHolding(table, (1L..5L).associateWith { wanted }))
    }

    @Test
    fun `a column the provider lacks means write unless it is the optional one`() {
        val wanted = mapOf(1L to values("title" to "A", "engagement" to 7L))

        stored(mapOf("_id" to 1L, "title" to "A"))
        assertEquals(emptySet<Long>(), resolver.rowsAlreadyHolding(table, wanted))
        assertEquals(setOf(1L), resolver.rowsAlreadyHolding(table, wanted, optionalColumn = "engagement"))

        stored(mapOf("_id" to 1L, "title" to "A", "engagement" to 6L))
        assertEquals(emptySet<Long>(), resolver.rowsAlreadyHolding(table, wanted, optionalColumn = "engagement"))
    }

    @Test
    fun `a query that fails means write`() {
        val wanted = mapOf(1L to values("title" to "A"))

        every { resolver.query(table, null, null, null, null) } returns null
        assertEquals(emptySet<Long>(), resolver.rowsAlreadyHolding(table, wanted))
        every { resolver.query(table, null, null, null, null) } throws SecurityException()
        assertEquals(emptySet<Long>(), resolver.rowsAlreadyHolding(table, wanted))
    }

    private fun values(vararg pairs: Pair<String, Any?>) = mockk<ContentValues> {
        every { valueSet() } returns mutableMapOf(*pairs).entries
    }

    private fun stored(vararg rows: Map<String, Any?>) {
        val names = rows.first().keys.toTypedArray()
        every { resolver.query(table, null, null, null, null) } answers {
            var idx = -1
            mockk<Cursor>(relaxed = true) {
                every { columnNames } returns names
                every { moveToNext() } answers { ++idx < rows.size }
                every { getLong(any()) } answers { rows[idx][names[firstArg()]] as Long }
                every { getString(any()) } answers { rows[idx][names[firstArg()]]?.toString() }
            }
        }
    }
}
