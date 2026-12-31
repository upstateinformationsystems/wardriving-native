# iOS map render performance — options ladder

**Context.** On an iPhone 12 (A14, iOS 26.3.1) the map screen felt
sluggish: slow pan/zoom and drawer drag. The cause was the coverage grid being
painted as **one hosted SwiftUI overlay primitive per cell** — an `Annotation`
or `MapPolygon` for each of ~1,000–1,400 grid cells. SwiftUI's iOS‑17+ `Map`
keeps a live render host per overlay, so a full grid means 1,000+ view‑graph
nodes that MapKit has to diff on every camera move and every poll tick. That is
CPU‑bound view management, not GPU fill, and it is what an A14 feels as lag.

Baseline facts (measured, not assumed):
- Poll cadence is already web‑adaptive: grid 10 s, nodes 30 s, leaderboard 60 s,
  health 15 s (`SurveyController.swift` ~995–1033). There is a live WebSocket
  feed (`LiveFeed`). So polling is **not** the bottleneck.
- A render‑stability `Equatable ==` on `CoverageMapView` already stops full
  re‑renders when map data is unchanged (shipped 2026‑11‑12, iOS 1.6.6). So the
  residual cost is the **initial overlay build + pan/zoom maintenance** of the
  1,000+ overlays, not redundant polls.
- Grid row is pure value data: `cell_x/cell_y`, optional `sw_lat/sw_lon/cell_size`,
  `status`, `opacity`, `sample_count`, co‑travel/observer fields
  (`ServerClient.GridRow`). Cells are 300 m / ~984 ft squares.

---

## Option 1 — Viewport culling  ✅ SHIPPED (cull-sha 49fbbf6)

What it does: keeps the SwiftUI `Map` and its `MapPolygon`/`Annotation` overlays,
but **only builds a polygon/annotation for items whose coordinate is inside the
current live camera** (SW/NE converted to an `MKMapRect`, +10% margin). A ~1,000
cell feed now materializes only the dozens–hundreds actually on screen. A pan
settles via `onMapCameraChange(frequency:.onEnd)` → `liveCamera` updates → the
`CoverageMapView` `Equatable ==` (which now includes a camera term quantized to
~1 km / 10% zoom) flips → the culled set rebuilds. MapKit diffs by stable
`cellKey`, so it never tears down the whole map.

Why it's fast: MapKit's per‑overlay render host is the cost; building 1/10th of
them per frame cuts the A14's view-graph work proportionally.

Verified on an iPhone 12 (iOS 26.3.1): grid paints (1,363 cells), no
crash, no blank map, pairing hint intact. Real pan/zoom feel is the human check.

Two API pitfalls found the hard way (Xcode 27.2 / iOS 26 SDK) — record so nobody
re-litigates them:
- **`MapProxy` / `ctx.proxy` are NOT exposed** on this SDK (the camera-change
  context gives `.region` but not `.proxy`; `@MapReader` isn't textual either).
  So the pure-Canvas projection approach (original Option 1 idea) will NOT
  compile here. Viewport culling needs no proxy — hence this shipped instead.
- **`guard … else { return }` is illegal inside a `MapContentBuilder`** (a result
  builder can't express "emit nothing" via `return`; it collapses the whole
  `Map{}` to the wrong overload with a confusing "trailing closure to
  `Binding<MapFeature?>`" error). Use `if inView(...) { … }` conditionals instead.
- Also: there is **no `MKMapRect(MKCoordinateRegion)` initializer** — build the
  rect from two `MKMapPoint` corners.

If a later Xcode exposes `MapProxy` reliably, a single-Canvas immediate-mode
grid (the original Option 1) is still the next-cheapest architecture — see the
git history for the `b1d818c`/`ce1bc15` attempts (they compile once `ctx.proxy`
exists and the empty-`Map{}` overload issue is avoided).

## Option 1b — Single Canvas overlay (deferred: blocked on this SDK)
One immediate-mode `GraphicsContext` draw pass for all cells (projected with
`MapProxy.convert`). ~2 orders cheaper than per-cell views. **Blocked today**
because `MapProxy` isn't exposed on Xcode 27.2 (see pitfalls above). Revisit on
a newer Xcode.

---

## Option 2 — MKTileOverlay (MapKit‑native raster layer)  — next escalation

The web client already renders the grid as a **tile layer** (`L.tileLayer`, the
`layer=grid` endpoint → `/tiles/grid/{z}/{x}/{y}.png`‑style). MapKit's native
equivalent is `MKTileOverlay`, which the GPU composites as cached textures:
**zero CPU view work**, tiles load only for the visible region, and textures are
reused across pans/zooms. This is how Apple/Google Maps do every raster overlay.

What it would take:
- Wrap `MKMapView` in a `UIViewRepresentable` (replace the SwiftUI `Map`), so we
  can add an `MKTileOverlay(urlTemplate:)` plus `MKAnnotation`s for nodes/dots.
- Port dot/node/me rendering to `MKAnnotation`/`MKAnnotationView` objects
  (MapKit gives free clustering with `clusteringIdentifier`).
- Auth: the tile endpoint needs our per‑server creds — supply them via
  `MKTileOverlay`'s `canReplaceMapContent`/custom `MKTileOverlayRenderer` or a
  URLSession‑backed `MKTileOverlay` subclass (native tile overlays can't set
  headers, so subclass and fetch with a configured `URLRequest`).
- Effort: ~1–2 hours + device test. Best perf + battery of all options.

Do this if Option 1 is still not smooth on the oldest device, OR if the fleet
starts shipping devices below the A14, OR the grid grows past a few thousand
cells in view.

## Option 3 — Server‑side tile endpoint + native clustering

If the server doesn't already expose the iOS‑usable grid tile endpoint (verify:
`GET /tiles/grid/{z}/{x}/{y}.png` with creds on PROD), add one mirroring the web
tile layer. Then the client does no grid math at all — it just asks MapKit for
tiles. Combine with MapKit `MKAnnotation` clustering so 10k+ nodes/ dots batch
into cluster bubbles at low zoom. This is the endgame for very large feeds and
makes Option 1's O(N) Canvas concern disappear entirely.

## Option 4 — Metal / `MTKView` grid layer (only if 2 + 3 are still short)

For pathological feeds (tens of thousands of live cells), a dedicated
`MTKView`/`CAMetalLayer` grid pass drawn under the Map. Almost certainly never
needed for wardriving's real data volumes; recorded so it exists as a known
last resort.

---

**Recommendation.** Ship Option 1 (done), measure on the iPhone 12. If pan/zoom
and drawer are smooth, stop. If not — or when older/cheaper devices join the
fleet — escalate Option 2 → 3. Option 4 is a theoretical floor.
