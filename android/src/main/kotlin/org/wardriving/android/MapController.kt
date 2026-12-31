// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.wardriving.core.net.GridCell
import org.wardriving.core.net.FollowGate
import org.wardriving.core.net.MeshNode
import org.wardriving.core.net.Overlay
import org.wardriving.core.net.OverlayMode
import org.wardriving.core.net.RoutePath
import org.wardriving.core.net.SessionDot
import org.wardriving.core.net.StatusPalette

/**
 * MapLibre map — the native sibling of the web client's MapLibre GL JS map:
 *
 *  - Basemap: Esri keyless raster (dark / light / satellite), the same tiles.
 *  - Grid: one Polygon per server cell, filled by the SERVED status through the
 *    chosen overlay mode (status / effective / signal / pingage) and palette.
 *    Presentation only — the app never recolours a status locally.
 *  - Route: dashed blue LineString through the session's own dots (HEARD dots
 *    excluded — the web client's erroneous-line fix).
 *  - Dots: session breadcrumbs (pending/acked/heard/drop/skip).
 *  - Nodes: mesh node badges (label + online/offline colour).
 *  - Live: phone position; follow-me framing ~3 cells wide (v110 zoom math).
 */
class MapController(
    private val settings: Settings,
) {
    private var map: MapLibreMap? = null

    fun attach(m: MapLibreMap, onDotTap: (String) -> Unit = {}) {
        map = m
        m.setStyle(Style.Builder().fromJson(styleJson(settings.basemap))) { style ->
            invalidateRenderMemo()   // fresh empty sources: the memo is stale
            ensureSourcesAndLayers(style)
            renderAll()
        }
        m.uiSettings.isCompassEnabled = true
        m.uiSettings.isRotateGesturesEnabled = false
        // Dot-tap popup (t_fe41818e): query the session-dot layer at the tap
        // point and hand the feature's properties to the platform for display.
        m.addOnMapClickListener { latLng ->
            val screen = m.projection.toScreenLocation(latLng)
            val feats = m.queryRenderedFeatures(screen, "dots")
            val f = feats.firstOrNull() ?: return@addOnMapClickListener false
            val props = f.properties() ?: return@addOnMapClickListener false
            val kind = props.getAsJsonPrimitive("kind")?.asString ?: "dot"
            val hops = if (props.has("obsHops")) props.getAsJsonPrimitive("obsHops").asString else "unknown"
            val actor = if (props.has("obsActor")) "!%08x".format(props.getAsJsonPrimitive("obsActor").asLong) else null
            val relay = if (props.has("obsRelay")) "!%08x".format(props.getAsJsonPrimitive("obsRelay").asLong) else null
            onDotTap(buildString {
                append("Dot · ").append(kind)
                append("\nhops: ").append(hops)
                if (actor != null) append("\nobserved: ").append(actor)
                if (relay != null) append("\nrelayed via: ").append(relay)
            })
            true
        }
    }

    // ── style / layers ──────────────────────────────────────────────────────

    /** A small filled SQUARE (16×16) drawn white-on-transparent — an SDF
     *  template so MapLibre's icon-color tints it to each node's golden-angle
     *  hue. Distinct from the session observation circles (user 2026-10-25). */
    private fun squareBadgeBitmap(): android.graphics.Bitmap {
        val size = 16
        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
        }
        val pad = 1
        canvas.drawRect(pad.toFloat(), pad.toFloat(), (size - pad).toFloat(), (size - pad).toFloat(), paint)
        return bmp
    }

    private fun tileUrl(basemap: String): String = when (basemap) {
        "light" -> "https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/{z}/{y}/{x}"
        "satellite" -> "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"
        else -> "https://server.arcgisonline.com/ArcGIS/rest/services/Canvas/World_Dark_Gray_Base/MapServer/tile/{z}/{y}/{x}"
    }

    private fun styleJson(basemap: String): String {
        val root = JSONObject()
        root.put("version", 8)
        // Glyphs power the node badge labels. The web client's openfreemap glyph
        // host returns 403 (measured 2026-10-25) and the web client never needs it
        // (its badges are HTML pills); the native SymbolLayer labels DO need a
        // reachable host, so use MapLibre's demo font host (verified 200) and pin
        // textFont to the same stack in the layer.
        root.put("glyphs", "https://demotiles.maplibre.org/font/{fontstack}/{range}.pbf")
        val sources = JSONObject()
        sources.put("basemap", JSONObject()
            .put("type", "raster")
            .put("tiles", JSONArray().put(tileUrl(basemap)))
            .put("tileSize", 256)
            .put("attribution", "Esri"))
        root.put("sources", sources)
        val layers = JSONArray()
        layers.put(JSONObject().put("id", "bg").put("type", "background")
            .put("paint", JSONObject().put("background-color", "#0b0f0d")))
        layers.put(JSONObject().put("id", "basemap").put("type", "raster")
            .put("source", "basemap"))
        root.put("layers", layers)
        return root.toString()
    }

    private fun ensureSourcesAndLayers(style: Style) {
        if (style.getSource("grid") != null) return
        style.addSource(GeoJsonSource("grid", emptyFeatureCollection()))
        style.addSource(GeoJsonSource("client-path", emptyFeatureCollection()))
        style.addSource(GeoJsonSource("dots", emptyFeatureCollection()))
        style.addSource(GeoJsonSource("nodes", emptyFeatureCollection()))
        style.addSource(GeoJsonSource("live", emptyFeatureCollection()))

        // Node badge icon: a small SQUARE (SDF template so icon-color tints per
        // node). A circle was too easily confused with session observation dots
        // (user 2026-10-25); the square + golden-angle hue keeps nodes distinct.
        style.addImage("node-badge", squareBadgeBitmap(), true)

        // grid fill — colour + opacity come from the feature properties
        style.addLayer(
            FillLayer("grid-fill", "grid").withProperties(
                PropertyFactory.fillColor(Expression.get("color")),
                PropertyFactory.fillOpacity(Expression.get("opacity")),
            )
        )
        style.addLayer(
            LineLayer("grid-outline", "grid").withProperties(
                PropertyFactory.lineColor("#0f172a"),
                PropertyFactory.lineWidth(0.6f),
                PropertyFactory.lineOpacity(0.35f),
            )
        )
        // dashed session route — web blue #3b82f6 (app.js:654 "line-color"; the
        // legend's route ring is the same blue). The LIVE dot keeps #4169e1
        // (StatusPalette.Dots.LIVE): route and live marker must not collide.
        style.addLayer(
            LineLayer("client-path", "client-path").withProperties(
                PropertyFactory.lineColor("#3b82f6"),
                PropertyFactory.lineWidth(2.0f),
                PropertyFactory.lineOpacity(0.9f),
                PropertyFactory.lineDasharray(arrayOf(2.0f, 2.0f)),
            )
        )
        // live position FIRST (under the dots): a session dot is placed at our own
        // position, so drawing the blue live marker on top hid it entirely.
        style.addLayer(
            CircleLayer("live", "live").withProperties(
                PropertyFactory.circleColor(StatusPalette.Dots.LIVE),
                PropertyFactory.circleRadius(7f),
                PropertyFactory.circleStrokeWidth(2f),
                PropertyFactory.circleStrokeColor("#ffffff"),
            )
        )
        // session dots
        style.addLayer(
            CircleLayer("dots", "dots").withProperties(
                PropertyFactory.circleColor(Expression.get("color")),
                PropertyFactory.circleRadius(5.5f),
                PropertyFactory.circleStrokeWidth(1.2f),
                PropertyFactory.circleStrokeColor("#0b0f0d"),
            )
        )
        // mesh node badges: SQUARE dot (per-node hue via SDF tint) + label
        style.addLayer(
            SymbolLayer("nodes", "nodes").withProperties(
                // SDF square tinted to this node's golden-angle hue (web parity).
                PropertyFactory.iconImage("node-badge"),
                PropertyFactory.iconColor(Expression.get("color")),
                PropertyFactory.iconOpacity(Expression.get("opacity")),
                PropertyFactory.iconSize(1.0f),
                PropertyFactory.iconAllowOverlap(true),
            )
        )
        style.addLayer(
            SymbolLayer("nodes-label", "nodes").withProperties(
                PropertyFactory.textField(Expression.get("label")),
                // textFont is REQUIRED for the label to fetch glyphs — without it
                // MapLibre has no stack to request and the badge text never renders.
                PropertyFactory.textFont(arrayOf("Noto Sans Regular")),
                PropertyFactory.textSize(10f),
                PropertyFactory.textColor("#e2e8f0"),
                PropertyFactory.textHaloColor("#0b0f0d"),
                PropertyFactory.textHaloWidth(1.5f),
                PropertyFactory.textOffset(arrayOf(0f, 1.1f)),
                PropertyFactory.textAllowOverlap(true),
            )
        )

    }

    // ── data ────────────────────────────────────────────────────────────────

    /** Repaint everything from the shared state. */
    /** One automatic frame-to-coverage after the first data load (see render()). */
    private var didAutoFit = false
    /** Fit-toggle restore: the view to return to when Fit turns off. Armed ONLY by
     *  the user's Fit tap — the initial auto-frame must never clobber it. */
    private var savedCamera: CameraPosition? = null
    private var savedCameraArmed = false

    /**
     * PERF t_81acbbea (2026-11-13): last content rendered per source. A data
     * event that touches only the dots still rebuilt (and re-tessellated) all
     * five GeoJSON sources every tick. When a source's input list is
     * structurally equal to what is already on the map, setting it again is a
     * pixel no-op, so it is skipped. Presentation changes (basemap style
     * rebuild, overlay mode, palette) clear the memo — their color output can
     * change with identical inputs.
     */
    private val lastRendered = HashMap<String, List<Any>>()

    private fun setIfChanged(id: String, inputs: List<Any>, build: () -> String) {
        val src = map?.style?.getSourceAs<GeoJsonSource>(id) ?: return
        if (lastRendered[id] == inputs) return
        src.setGeoJson(build())
        lastRendered[id] = inputs
    }

    /** Forget the render memo (style was rebuilt or presentation changed). */
    private fun invalidateRenderMemo() = lastRendered.clear()

    fun renderAll() = render(
        LiveState.gridCells, LiveState.dots, LiveState.nodes, LiveState.livePosition,
    )

    fun render(
        cells: List<GridCell>,
        dots: List<SessionDot>,
        nodes: List<MeshNode> = LiveState.nodes,
        live: Pair<Double, Double>? = LiveState.livePosition,
    ) {
        val style = map?.style ?: return
        setIfChanged("grid", cells) { gridFeatureCollection(cells) }
        setIfChanged("client-path", dots) { routeFeatureCollection(dots) }
        setIfChanged("dots", dots) { dotFeatureCollection(dots) }
        setIfChanged("nodes", nodes) { nodeFeatureCollection(nodes) }
        setIfChanged("live", listOfNotNull(live)) {
            if (live == null) emptyFeatureCollection() else liveFeatureCollection(live)
        }

        // Frame the data once. Without this the map opens on the whole world and the
        // coverage is a sub-pixel speck, which reads to the user as "nothing is shown".
        if (!didAutoFit && cells.isNotEmpty()) {
            didAutoFit = true
            runCatching { autoFit() }   // renderAll() already runs on the UI thread
        }
    }

    /** Rebuild the style when the user switches basemap. */
    fun setBasemap(name: String) {
        val m = map ?: return
        m.setStyle(Style.Builder().fromJson(styleJson(name))) { style ->
            invalidateRenderMemo()   // fresh empty sources: the memo is stale
            ensureSourcesAndLayers(style)
            renderAll()
        }
    }

    /** Overlay mode / palette are presentation-only; just repaint. */
    fun setOverlay(mode: OverlayMode) {
        LiveState.overlayMode = mode
        invalidateRenderMemo()   // same inputs, different colors (see render memo)
        renderAll()
    }

    /**
     * Follow-me camera tick, called on every GPS fix while
     * [LiveState.followEnabled]. Arms on the first call after enabling (the
     * [armFollow] flag from MainActivity's toggle / radio connect), then only
     * re-centres when the fix actually moved (FollowGate jitter rule, web v149).
     */
    private var followArmed = false

    fun armFollow() {
        followArmed = true
    }

    fun followTick(lat: Double, lon: Double) {
        val m = map ?: return
        val cam = m.cameraPosition?.target
        val camLat = cam?.latitude
        val camLon = cam?.longitude
        if (FollowGate.shouldEaseToMap(camLat, camLon, lat, lon, followArmed)) {
            followArmed = false
            follow(lat, lon)   // 3 cells wide, web-parity framing
        }
    }

    fun setPalette(name: String) {
        LiveState.paletteName = name
        invalidateRenderMemo()   // same inputs, different colors (see render memo)
        renderAll()
    }

    /**
     * Fill opacity is the SERVED time-opacity — the value the server ships per
     * cell (`cell.opacity`, app.js:1140), painted exactly like both other
     * clients: web `["min", 0.8, ["coalesce", ["get","opacity"], 0.10]]`
     * (app.js:605) and iOS `min(0.8, max(0.10, r.opacity))`
     * (ContentView.swift:75). Full 30 days ago, fading to 10 % — never
     * dropped. The old local `sample_count + 5*quality` heat sampler (the one
     * P19 deletes) was a SECOND source of truth for a presentation value the
     * server already computes; presentation stays presentation — the app
     * still never recolours a status locally.
     */
    private fun gridFeatureCollection(cells: List<GridCell>): String {
        val mode = LiveState.overlayMode
        val palette = StatusPalette.palette(LiveState.paletteName)
        val now = System.currentTimeMillis()
        val feats = JSONArray()
        for (c in cells) {
            // Co-travel-only "cells" carry zero measured coverage: drawing a fill
            // would paint a pink block over the map for evidence that is a dot.
            if (c.isCoTravelOnly) continue
            val coords = JSONArray()
            for ((lon, lat) in c.polygonRing()) coords.put(JSONArray().put(lon).put(lat))
            val fill = Overlay.fill(c, mode, palette, nowMs = now)
            val props = JSONObject()
                .put("status", c.status)
                .put("n", c.sampleCount)
                .put("q", c.quality)
                .put("color", fill.color)
                // P19: served time-opacity, clamped exactly like iOS
                // (min 0.10 / max 0.8) so a cell can never vanish or fully
                // occlude the basemap.
                .put("opacity", c.opacity.coerceIn(0.10, 0.80))
                .put("cell_x", c.cellX)
                .put("cell_y", c.cellY)
                .put("green", c.isGreen(LiveState.ladder))
            val geom = JSONObject().put("type", "Polygon").put("coordinates", JSONArray().put(coords))
            feats.put(JSONObject().put("type", "Feature").put("geometry", geom).put("properties", props))
        }
        return JSONObject().put("type", "FeatureCollection").put("features", feats).toString()
    }

    /** Dashed session route — HEARD dots excluded (RoutePath rule). */
    private fun routeFeatureCollection(dots: List<SessionDot>): String {
        val pts = RoutePath.coordinates(dots) ?: return emptyFeatureCollection()
        val coords = JSONArray()
        for ((lat, lon) in pts) coords.put(JSONArray().put(lon).put(lat))
        val geom = JSONObject().put("type", "LineString").put("coordinates", coords)
        return JSONObject().put("type", "FeatureCollection")
            .put("features", JSONArray().put(
                JSONObject().put("type", "Feature").put("geometry", geom).put("properties", JSONObject())
            )).toString()
    }

    /**
     * Co-travel is NOT drawn here (user rule 2026-10-25): the pink markers are
     * the SESSION's own dots, promoted to pink in place (DotKind.COTRAVEL) when
     * the server reports their packet in a cell's `co_travel_pkts`. There are
     * NO synthetic cell-centre dots — a prior session's co-travel leaves no
     * trace on a fresh map.
     */

    private fun dotFeatureCollection(dots: List<SessionDot>): String {
        val feats = JSONArray()
        for (d in dots) {
            val geom = JSONObject().put("type", "Point")
                .put("coordinates", JSONArray().put(d.lon).put(d.lat))
            val props = JSONObject().put("color", d.kind.color).put("kind", d.kind.name)
            // Observer-tier popup detail (user 2026-10-28): WHO was observed and
            // WHICH node relayed the ping into the recon radio, as the recon
            // saw it — carried on the feature so a tap popup can render it.
            d.obsActor?.let { props.put("obsActor", it) }
            d.obsRelay?.let { props.put("obsRelay", it) }
            d.obsHops?.let { props.put("obsHops", it) }
            feats.put(JSONObject().put("type", "Feature").put("geometry", geom).put("properties", props))
        }
        return JSONObject().put("type", "FeatureCollection").put("features", feats).toString()
    }

    private fun nodeFeatureCollection(nodes: List<MeshNode>): String {
        val feats = JSONArray()
        for (n in nodes) {
            val lat = n.lat ?: continue
            val lon = n.lon ?: continue
            val geom = JSONObject().put("type", "Point")
                .put("coordinates", JSONArray().put(lon).put(lat))
            val props = JSONObject()
                .put("color", n.color())
                .put("opacity", n.opacity())
                .put("label", n.label())
            feats.put(JSONObject().put("type", "Feature").put("geometry", geom).put("properties", props))
        }
        return JSONObject().put("type", "FeatureCollection").put("features", feats).toString()
    }

    private fun liveFeatureCollection(live: Pair<Double, Double>): String {
        val geom = JSONObject().put("type", "Point")
            .put("coordinates", JSONArray().put(live.second).put(live.first))
        return JSONObject().put("type", "FeatureCollection")
            .put("features", JSONArray().put(
                JSONObject().put("type", "Feature").put("geometry", geom).put("properties", JSONObject())
            )).toString()
    }

    private fun emptyFeatureCollection(): String =
        JSONObject().put("type", "FeatureCollection").put("features", JSONArray()).toString()

    // ── camera ──────────────────────────────────────────────────────────────

    /**
     * Centre on the phone. Retain the user's zoom level during follow
     * (Gregory 2026-12-07, iOS parity 0c138ae): re-centre on the fix but
     * keep whatever zoom the camera currently has — a pinch-zoomed view stays
     * zoomed while following. Fallback (3 cells wide) only when no camera yet.
     */
    fun follow(lat: Double, lon: Double, cellsWide: Double = 3.0, cellSizeM: Double = 300.0) {
        val m = map ?: return
        val currentZoom = m.cameraPosition?.zoom
            ?: zoomForCellsWide(lat, cellsWide, cellSizeM)  // fallback only
        m.animateCamera(
            CameraUpdateFactory.newLatLngZoom(LatLng(lat, lon), currentZoom),
            700,
        )
    }

    /**
     * zoom = log2(156543.03392 · cos(lat) / metresPerPixel), where
     * metresPerPixel = cellsWide · cellSize / viewportPx — the web client's formula.
     */
    fun zoomForCellsWide(lat: Double, cellsWide: Double, cellSizeM: Double, viewportPx: Double = 1080.0): Double {
        val mpp = (cellsWide * cellSizeM) / viewportPx
        val denom = Math.max(0.05, mpp)
        return Math.log(156543.03392 * Math.cos(Math.toRadians(lat)) / denom) / Math.log(2.0)
    }

    /**
     * Initial framing once data first loads. Frames the whole node area WITHOUT
     * arming the Fit-toggle restore — the toggle OFF must return to the view the
     * USER had, never the pre-load world view.
     */
    fun autoFit() {
        frameToEnvelope(map ?: return)
    }

    /**
     * Fit toggle ON: remember the current view so OFF can restore it, then zoom
     * out to frame the WHOLE NODE AREA — every mesh node with a position, plus
     * the phone (so it is never left off-frame). Coverage cells frame the area
     * only when no node positions exist yet.
     *
     * This deliberately REPLACES the old session-centric fit (phone + dots +
     * nearby cells, tight 11..17 clamp) — that framed a walk, not the mesh, and
     * left far-flung nodes off-screen. User request 2026-10-25: "fit should zoom
     * out to show the whole node area".
     */
    fun fitToCoverage() {
        val m = map ?: return
        if (!savedCameraArmed) {
            savedCamera = m.cameraPosition
            savedCameraArmed = true
        }
        frameToEnvelope(m)
    }

    /** TEST HOOK (intent extra center_lat/center_lon): ease the camera to a
     *  specific coordinate so an adb-driven validation can frame a coverage
     *  cell for screenshot. Zoom 16 (cell-scale). Does not touch Fit state. */
    fun centerOn(lat: Double, lon: Double) {
        val m = map ?: return
        m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(lat, lon), 16.0), 800)
    }

    /** Fit toggle OFF: restore the view that was on screen when Fit was turned on. */
    fun exitFit() {
        val m = map ?: return
        val cam = savedCamera
        savedCamera = null
        savedCameraArmed = false
        if (cam != null) {
            m.animateCamera(CameraUpdateFactory.newCameraPosition(cam), 800)
        }
    }

    /** Follow took over: drop the saved fit-restore without moving the camera. */
    fun cancelFit() {
        savedCamera = null
        savedCameraArmed = false
    }

    /** Frame the union of mesh nodes + the phone (cells as a no-node fallback),
     *  trimming positions farther than [FIT_MAX_DIST_KM] from the anchor. A node
     *  coordinate hundreds/thousands of km away is a stale/foreign position on
     *  the public mesh — framing it drags the camera off the user's location
     *  (user report 2026-10-25: a node badge in Puerto Rico zoomed Fit ~3,000 km
     *  away). The anchor is the phone's fix, else the robust (median) centre of
     *  the node positions, so the fit always stays on the user's area. */
    private fun frameToEnvelope(m: MapLibreMap) {
        val lats = ArrayList<Double>()
        val lons = ArrayList<Double>()

        val fix = LiveState.livePosition
        val nodePts = LiveState.nodes.mapNotNull { n ->
            val lat = n.lat ?: return@mapNotNull null
            val lon = n.lon ?: return@mapNotNull null
            lat to lon
        }
        var anchorLat = fix?.first
        var anchorLon = fix?.second
        if (anchorLat == null && nodePts.isNotEmpty()) {
            // Median is robust to the far outliers dragging a mean.
            val sl = nodePts.map { it.first }.sorted()
            val so = nodePts.map { it.second }.sorted()
            anchorLat = sl[sl.size / 2]
            anchorLon = so[so.size / 2]
        }
        fun nearAnchor(lat: Double, lon: Double): Boolean {
            val a = anchorLat ?: return true
            val b = anchorLon ?: return true
            return haversineKm(a, b, lat, lon) <= FIT_MAX_DIST_KM
        }

        for ((lat, lon) in nodePts) {
            if (nearAnchor(lat, lon)) { lats.add(lat); lons.add(lon) }
        }
        if (nodePts.isEmpty()) {
            for (c in LiveState.gridCells) {
                val (lat, lon) = c.center()
                if (nearAnchor(lat, lon)) { lats.add(lat); lons.add(lon) }
            }
        }
        fix?.let { (lat, lon) -> lats.add(lat); lons.add(lon) }
        if (lats.isEmpty()) return   // nothing to frame yet

        // CENTER ON THE ANCHOR (the user), never on the envelope midpoint: the
        // served node set spans all of WNY/PA, so a midpoint frame landed ~140 km
        // away in the Erie PA area (report 2026-10-25: "fit on takes me to Erie
        // pa area"). Measure the span as 2x the farthest kept position from the
        // anchor so every kept position fits AROUND the user; without an anchor
        // (no fix, no nodes) fall back to the envelope's own midpoint.
        var centerLat = (lats.min()!! + lats.max()!!) / 2.0
        var centerLon = (lons.min()!! + lons.max()!!) / 2.0
        var spanLon = lons.max()!! - lons.min()!!
        var spanLat = lats.max()!! - lats.min()!!
        if (anchorLat != null && anchorLon != null) {
            centerLat = anchorLat
            centerLon = anchorLon
            spanLon = 2.0 * lons.maxOf { Math.abs(it - anchorLon) }
            spanLat = 2.0 * lats.maxOf { Math.abs(it - anchorLat) }
        }
        // Pad 25 % (with a floor) so nothing sits glued to the screen edge.
        val padLon = Math.max(spanLon * 0.25, 6e-4)
        val padLat = Math.max(spanLat * 0.25, 6e-4)
        val viewportPx = m.width.takeIf { it > 0 } ?: 1080
        val zoomLon = Math.log((viewportPx.toDouble() * 360.0) / (256.0 * Math.max(spanLon + 2 * padLon, 1e-5))) / Math.log(2.0)
        val zoomLat = Math.log((viewportPx.toDouble() * 360.0) / (256.0 * Math.max(spanLat + 2 * padLat, 1e-5))) / Math.log(2.0)
        // Whole-node-area fit is county/regional-scale: 9..16 (not the tight 11..17 session clamp).
        val zoom = Math.min(zoomLon, zoomLat).coerceIn(FIT_MIN_ZOOM, FIT_MAX_ZOOM)
        m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(centerLat, centerLon), zoom), 800)
    }

    /** Great-circle distance in km (spherical law of haversine). */
    private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
            Math.sin(dLon / 2) * Math.sin(dLon / 2)
        return 2 * r * Math.asin(Math.sqrt(a))
    }

    private companion object {
        const val FIT_MIN_ZOOM = 9.0
        const val FIT_MAX_ZOOM = 16.0
        /** Positions farther than this from the anchor are not the user's node
         *  area (the local Batavia+Buffalo+Rochester mesh sits within ~120 km
         *  of the ear) — excluded from the fit so they can't drag or enlarge
         *  the frame. */
        const val FIT_MAX_DIST_KM = 200.0
    }
}