// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.core

/**
 * Lat/lon -> integer grid cell + the 3x3 smart context — pure Kotlin port of the
 * web client's `latLonToCell` / `smartCellsFromGrid` (app.js lines 320-371).
 *
 * Mirrors `coverage.latlon_to_cell` EXACTLY (EARTH_R 6371000, fixed GRID_REF_LAT
 * 43) so client keys == server keys:
 *   key = (floor(lon*mLon/sz), floor(lat*mLat/sz))
 * with mLat = PI*R/180, mLon = PI*R/180*cos(lat0).
 *
 * An injectable position + loaded grid index produces the [CellsContext] the
 * decision consumes. Pure geometry over plain data — no SDK involvement.
 */
object GridMath {
    const val EARTH_R = 6371000.0
    const val GRID_REF_LAT = 43.0
    const val DEFAULT_CELL_SIZE = 300.0

    /** app.js latLonToCell — integer cell for a lat/lon at a given cell size. */
    fun latLonToCell(lat: Double, lon: Double, cellSizeMetres: Double = DEFAULT_CELL_SIZE): Cell {
        val mLat = java.lang.Math.PI * EARTH_R / 180.0
        val mLon = java.lang.Math.PI * EARTH_R / 180.0 * java.lang.Math.cos(GRID_REF_LAT * java.lang.Math.PI / 180.0)
        val cx = java.lang.Math.floor(lon * mLon / cellSizeMetres)
        val cy = java.lang.Math.floor(lat * mLat / cellSizeMetres)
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

/** The cell under us + its 8 neighbours (3x3) as smart context. */
data class CellsContext(
    val hasCells: Boolean,
    val cells: List<CellView>,
    val current: CellView?,
    /** gridHasData: did we load ANY grid? No data -> fall back to fixed interval. */
    val gridHasData: Boolean,
)

object SmartCells {
    /**
     * app.js smartCellsFromGrid — the 3x3 around lat/lon (spec O3). Known cells
     * contribute green+freshness; no known cell at all -> unknown -> discovery
     * floor. gridHasData is passed through (the fallback decision differs by it).
     */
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
        val cells = java.util.ArrayList<CellView>()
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