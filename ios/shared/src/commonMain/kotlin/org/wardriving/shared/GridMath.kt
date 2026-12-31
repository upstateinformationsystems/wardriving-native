// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.shared

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.PI

/**
 * Lat/lon -> integer grid cell — VERBATIM port of core/GridMath.kt (which mirrors
 * the server's `coverage.latlon_to_cell` EXACTLY: EARTH_R 6371000, fixed
 * GRID_REF_LAT 43) so client keys == server keys == Android keys.
 * Only diffs from the JVM original: java.lang.Math -> kotlin.math (KMP common).
 */
object GridMath {
    const val EARTH_R = 6371000.0
    const val GRID_REF_LAT = 43.0
    const val DEFAULT_CELL_SIZE = 300.0

    fun latLonToCell(lat: Double, lon: Double, cellSizeMetres: Double = DEFAULT_CELL_SIZE): Cell {
        val mLat = PI * EARTH_R / 180.0
        val mLon = PI * EARTH_R / 180.0 * cos(GRID_REF_LAT * PI / 180.0)
        val cx = floor(lon * mLon / cellSizeMetres)
        val cy = floor(lat * mLat / cellSizeMetres)
        return Cell(cx.toInt(), cy.toInt())
    }
}

/** An integer grid cell key. */
data class Cell(val x: Int, val y: Int) {
    override fun toString(): String = "$x,$y"
}

/** One loaded grid row's state: green flag + provenance ts + status rank. */
data class GridRow(
    val green: Boolean,
    /** proven_ts epoch-ms; 0 = unknown/never */
    val provenTs: Long,
    val rank: Int,
)

/** A loaded grid index: cell -> row. Keys MUST match GridMath.latLonToCell. */
class GridIndex(private var rows: Map<Cell, GridRow>) {
    fun hasData(): Boolean = !rows.isEmpty()
    fun get(cell: Cell): GridRow? = rows[cell]
    fun size(): Int = rows.size

    /**
     * Incremental replacement (t_95510b1d F2): adopt [next] only when it
     * differs from the current contents; returns the number of cells whose
     * value changed (added, removed, or value-different). Identical input
     * costs one map comparison and no rebuild — a 10 s grid poll that only
     * moved one cell no longer churns the whole index.
     */
    fun apply(next: Map<Cell, GridRow>): Int {
        if (next == rows) return 0
        var changed = 0
        for ((cell, row) in next) if (rows[cell] != row) changed++
        for (cell in rows.keys) if (cell !in next) changed++
        rows = next
        return changed
    }

    /**
     * Delta merge (t_4665d77a): upsert [delta] rows into the current index
     * WITHOUT dropping untouched cells — the `?since=` cursor only reports
     * cells with new dots, so a delta is a partial update, never a replace.
     * Returns the number of cells added or value-changed. Disappeared /
     * decayed cells are NOT handled here: only the periodic full resync
     * (GridSyncState.Mode.FULL) can remove them — see GridSync.
     */
    fun upsert(delta: Map<Cell, GridRow>): Int {
        if (delta.isEmpty()) return 0
        var changed = 0
        val merged = LinkedHashMap<Cell, GridRow>(rows)
        for ((cell, row) in delta) if (merged[cell] != row) { merged[cell] = row; changed++ }
        if (changed > 0) rows = merged
        return changed
    }

    /** Current contents (defensive copy) — for delta→full reconciliation. */
    fun snapshot(): Map<Cell, GridRow> = LinkedHashMap(rows)

    companion object {
        fun of(rows: Map<Cell, GridRow>): GridIndex = GridIndex(rows)
    }
}

/** The cell under us + its 3x3 smart context — VERBATIM port of SmartCells. */
data class CellsContext(
    val hasCells: Boolean,
    val cells: List<CellView>,
    val current: CellView?,
    val gridHasData: Boolean,
)

object SmartCells {
    fun fromGrid(
        lat: Double?,
        lon: Double?,
        cellSize: Double?,
        index: GridIndex?,
        gridHasData: Boolean?,
    ): CellsContext {
        if (lat == null || lon == null || index == null) {
            return CellsContext(false, listOf(), null, gridHasData ?: false)
        }
        val c = GridMath.latLonToCell(lat, lon, cellSize ?: GridMath.DEFAULT_CELL_SIZE)
        val cx = c.x; val cy = c.y
        val cells = mutableListOf<CellView>()
        var has = false
        var current: CellView? = null
        for (dx in -1..1) {
            for (dy in -1..1) {
                val row = index.get(Cell(cx + dx, cy + dy)) ?: continue
                has = true
                val view = CellView(!!row.green, row.provenTs, row.rank)
                cells.add(view)
                if (dx == 0 && dy == 0) current = view
            }
        }
        return CellsContext(has, cells, current, gridHasData ?: false)
    }
}
