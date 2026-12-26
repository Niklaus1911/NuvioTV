package com.nuvio.tv.core.recommendations

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri

/**
 * The row ids in [desired] whose stored row already holds every value an update would write, so that
 * the update would only wake the launcher. Any doubt leaves a row out: a failed query, or a column the
 * provider does not return, unless it is the [optionalColumn].
 */
internal fun ContentResolver.rowsAlreadyHolding(
    table: Uri,
    desired: Map<Long, ContentValues>,
    optionalColumn: String? = null
): Set<Long> {
    if (desired.isEmpty()) return emptySet()
    return try {
        // No projection: naming a column that a vendor's provider lacks can fail the whole query.
        // No selection either: Fire OS rejects it.
        query(table, null, null, null, null)?.use { c ->
            val columns = c.columnNames.withIndex().associate { (index, name) -> name to index }
            val idColumn = columns.getValue("_id")
            val result = mutableSetOf<Long>()
            while (c.moveToNext()) {
                val rowId = c.getLong(idColumn)
                val values = desired[rowId] ?: continue
                val same = values.valueSet().all { (name, value) ->
                    val column = columns[name]
                    if (column == null) name == optionalColumn else c.getString(column) == value?.toString()
                }
                if (same) result.add(rowId)
            }
            result
        }.orEmpty()
    } catch (_: Exception) {
        emptySet()
    }
}
