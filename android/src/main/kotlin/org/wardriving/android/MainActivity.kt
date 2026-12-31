// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
package org.wardriving.android

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.wardriving.core.net.UpdateInfo
import org.wardriving.core.net.VersionCheck
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapView

/**
 * Wardriving — native Android client (feature parity with the web client).
 *
 *  - Radio CHOOSER (scan → tap) = the web client's `navigator.bluetooth.requestDevice()`
 *  - Map: Esri basemap + server grid painted by served status + session dots + live dot
 *  - Survey: Active/Passive, interval, Ping now (unconditional), Smart ping toggle
 *  - Settings: server base, API key, interval, basemap
 *  - Background: the FGS keeps BLE + GPS + survey + grid polling alive off-screen
 *
 * PHASED permissions (device-verified): background location must be requested
 * ALONE, after foreground location — never in the same batch.
 */
class MainActivity : ComponentActivity() {

    private val foregroundPermissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )
    private val backgroundLocationOnly = arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var settings: Settings
    private lateinit var mapController: MapController
    private var mapView: MapView? = null

    private lateinit var statusBar: TextView
    private lateinit var connectBtn: Button
    private lateinit var pingBtn: Button
    private lateinit var modeBtn: Button
    private lateinit var smartBtn: Button
    private lateinit var updateBtn: Button
    private lateinit var followBtn: Button
    private lateinit var fitBtn: Button
    /** Set when the server advertises a newer build; null = up to date / unknown. */
    private var pendingUpdate: UpdateInfo? = null
    private val api: ServerApi by lazy { ServerApi(settings) }

    /** Last-known grid cache (t_456ff4ce): GridDiskStore keeps one verbatim
     *  server-array snapshot per server base, keyed by sha256(serverBase)[0:16]. */
    private val gridDisk: GridDiskStore by lazy { GridDiskStore(filesDir) }

    private companion object {
        const val SHIZUKU_PERM_REQ = 4242
    }

    private val foregroundLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (!result.all { (_, v) -> v }) {
                toast("Missing: ${result.filterValues { !it }.keys.joinToString(", ")}")
            } else {
                backgroundLauncher.launch(backgroundLocationOnly)
            }
        }

    private val backgroundLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            showChooser()
        }

    private val liveListener: () -> Unit = {
        runOnUiThread {
            // status first, so a render failure can never freeze the readout
            updateStatus()
            try {
                mapController.renderAll()
            } catch (t: Throwable) {
                android.util.Log.e("Wardriving", "map render failed", t)
            }
            // NO follow auto-enable — Gregory rule 2026-10-25: the toggle follows
            // ONLY the user's explicit taps. Web's connect-time setFollowMe(true,3)
            // default is deliberately NOT ported (an auto-enable that re-armed on
            // every state change made follow "turn itself back on"; a one-shot
            // edge-trigger was offered and rejected — "follow the toggle, user
            // controls").
            val live = LiveState.livePosition
            // Follow only PRECISE fixes (web: isImpreciseFix → warn, move nothing).
            val precise = LiveState.gpsLocked || (LiveState.gpsAccuracyM ?: 999f) <= 80f
            if (LiveState.followEnabled && live != null && precise) {
                try {
                    mapController.followTick(live.first, live.second)
                } catch (t: Throwable) {
                    android.util.Log.e("Wardriving", "follow tick failed", t)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        settings = Settings(this)
        mapController = MapController(settings)

        try {
            statusBar = TextView(this).apply {
                textSize = 12f
                setTextColor(Color.WHITE)
                setBackgroundColor(0xCC0B0F0D.toInt())
                setPadding(16, 8, 16, 8)
                gravity = Gravity.CENTER_VERTICAL
                text = "Wardriving v0.5 — tap Connect to pick a radio"
            }
            mapView = MapView(this).apply {
                getMapAsync { m ->
                    mapController.attach(m) { text ->
                        // Dot-tap popup (t_fe41818e): honest hops/actor/relay
                        // detail for the tapped session dot.
                        android.app.AlertDialog.Builder(this@MainActivity)
                            .setTitle("Session dot")
                            .setMessage(text)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                    // TEST HOOK (intent extra center_lat/center_lon): frame a
                    // specific coverage cell for adb-driven screenshot validation.
                    // adb am --ef passes FLOAT extras; read as float then widen.
                    val cl = intent?.getFloatExtra("center_lat", Float.NaN)?.toDouble()
                    val co = intent?.getFloatExtra("center_lon", Float.NaN)?.toDouble()
                    if (cl != null && co != null && !cl.isNaN() && !co.isNaN()) {
                        mapController.centerOn(cl, co)
                    }
                }
            }
            // Appears only when the server advertises a newer build.
            updateBtn = ctrlButton("Update") { onUpdateTap() }.apply { visibility = View.GONE }
            startHealthPill()   // P36 pill data feed (15 s /api/health, web cadence)
            connectBtn = ctrlButton("Connect") { onConnectTap() }
            pingBtn = ctrlButton("Ping now") { onPingNow() }
            modeBtn = ctrlButton("Active") { onModeTap() }
            smartBtn = ctrlButton("Smart off") { onSmartTap() }
            val settingsBtn = ctrlButton("Settings") { showSettings() }
            fitBtn = ctrlButton("Fit") { onFitTap() }
            val layersBtn = ctrlButton("Layers") { pickOverlay() }
            val paletteBtn = ctrlButton("Palette") { pickPalette() }
            val legendBtn = ctrlButton("Legend") { showLegend() }
            val journalBtn = ctrlButton("Journal") { showJournal() }
            val noiseBtn = ctrlButton("Noise") { showNoise() }
            // Follow-me: non-persisted toggle mirroring the web client's follow
            // toggle (which also resets off after reload); auto-armed on connect.
            followBtn = ctrlButton("Follow off") { onFollowTap() }

            val row1 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(connectBtn, weight())
                addView(pingBtn, weight())
                addView(followBtn, weight())
                addView(fitBtn, weight())
            }
            val row2 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(modeBtn, weight())
                addView(smartBtn, weight())
                addView(settingsBtn, weight())
            }
            val row3 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(layersBtn, weight())
                addView(paletteBtn, weight())
                addView(legendBtn, weight())
                addView(journalBtn, weight())
                addView(noiseBtn, weight())
            }
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.BLACK)
                fitsSystemWindows = true
                addView(statusBar, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(mapView, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
                addView(updateBtn, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(row1, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(row2, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(row3, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            setContentView(root)
        } catch (t: Throwable) {
            t.printStackTrace()
            setContentView(TextView(this).apply {
                textSize = 12f
                text = "WARD CRASH\n${t}\n${t.stackTraceToString().take(1500)}"
                setTextColor(Color.WHITE)
                setPadding(16, 24, 16, 8)
            })
        }

        Thread.setDefaultUncaughtExceptionHandler { _, t ->
            try { runOnUiThread { toast("CRASH: $t") } } catch (_: Exception) {}
        }

        mapView?.onCreate(savedInstanceState)
        LiveState.addListener(liveListener)
        // Restore the persisted follow preference BEFORE the first status draw
        // (Gregory 2026-11-30, iOS parity): the button text reads followEnabled,
        // so restoring after updateStatus() would leave it stale until the next
        // toggle. Explicit taps only still governs the toggle.
        LiveState.followEnabled = settings.followEnabled()
        updateStatus()

        // First-run gating (contract v1 §8): there is NO hardcoded default
        // server — a user with nothing chosen lands in the region picker
        // (a silent default would onboard strangers onto the founding region).
        if (settings.serverBase.isEmpty()) showServerPicker(firstRun = true)

        // Non-blocking update check: silent when offline or up to date.
        checkForUpdate(announce = false)

        // Shizuku permission result → retry the update automatically.
        runCatching {
            rikka.shizuku.Shizuku.addRequestPermissionResultListener { code, granted ->
                if (code == SHIZUKU_PERM_REQ && granted == PackageManager.PERMISSION_GRANTED) {
                    runOnUiThread {
                        toast("Shizuku granted — installing")
                        if (pendingUpdate != null) onUpdateTap()
                    }
                }
            }
        }

        // Load coverage immediately (the web client refreshes the grid on page load).
        // The service also polls while surveying; this keeps the map useful before
        // (and without) a radio connection.
        // Last-known grid first (t_456ff4ce): paint the disk cache before the
        // first fetch resolves — display only, server truth still drives updates.
        loadCachedGrid()
        scope.launch {
            val api = ServerApi(settings)
            // Launch fetch through the shared ladder-refresh policy (same TTL /
            // last-good semantics as the survey service); never assign directly.
            LadderRefresh.refresh(api, force = true)
            while (true) {
                val res = api.fetchGrid(300)
                // A SUCCESSFUL fetch IS server truth — even when EMPTY. An empty
                // grid means the server genuinely has zero cells (e.g. after an
                // admin wipe), so the map must CLEAR and the disk cache must be
                // overwritten with the empty set. The old isNotEmpty() gate was
                // meant to survive transient fetch failures, but it also froze a
                // STALE grid on screen after the server was cleared — the phone
                // kept painting pre-wipe cells (Gregory 2026-12-08, iOS twin fix
                // in SurveyController.pollGridOnce). Web parity: refreshGrid()
                // always replaces the source with whatever the server returned,
                // empty included. Only a FAILED fetch (res.error != null)
                // retains the last-known grid.
                if (res.error == null) {
                    LiveState.updateGrid(res.cells)
                    // A successful fetch replaces the disk cache with the
                    // VERBATIM server array (never synthesized rows).
                    val raw = res.rawArray
                    if (raw != null) scope.launch(Dispatchers.IO) { gridDisk.save(raw, settings.serverBase) }
                }
                val nodes = api.fetchNodes()
                if (nodes.isNotEmpty()) LiveState.updateNodes(nodes)
                kotlinx.coroutines.delay(20_000L)
            }
        }

        // GPS from app open, radio or not: the web client's map tracks the phone
        // immediately, and the blue dot / follow-me must not wait for a radio
        // pick (user report 2026-10-25). The FGS owns GPS; starting it with no
        // mac either reconnects the LAST radio (persisted, matching START_STICKY
        // restarts) or reports "no radio selected" while GPS keeps running.
        if (hasRuntimePermissions()) SurveyForegroundService.start(this, null)
    }

    private fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun ctrlButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 13f
        // Single line ALWAYS: buttons share one row height. Without it, the
        // widest label ("Journal" in the 5-button row) wraps to two lines and
        // the button grows taller than its siblings → misalignment
        // (user report 2026-10-25).
        isSingleLine = true
        isAllCaps = false
        // Trim default padding so every single-word label fits one line at 13sp
        // in a 1/5-width button on a ~390 dp screen.
        val padH = (8 * resources.displayMetrics.density).toInt()
        setPadding(padH, 0, padH, 0)
        setBackgroundColor(0xFF1F2A24.toInt())
        setTextColor(Color.WHITE)
        setOnClickListener { onClick() }
    }

    // ── MapLibre lifecycle ──────────────────────────────────────────────────

    override fun onStart() { super.onStart(); mapView?.onStart() }
    override fun onResume() { super.onResume(); mapView?.onResume() }
    override fun onPause() { mapView?.onPause(); super.onPause() }
    override fun onStop() { mapView?.onStop(); super.onStop() }
    override fun onLowMemory() { super.onLowMemory(); mapView?.onLowMemory() }
    override fun onDestroy() {
        LiveState.removeListener(liveListener)
        mapView?.onDestroy()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView?.onSaveInstanceState(outState)
    }

    // ── actions ─────────────────────────────────────────────────────────────

    private fun onConnectTap() {
        if (!hasRuntimePermissions()) foregroundLauncher.launch(foregroundPermissions)
        else showChooser()
    }

    /** The radio chooser — the native analog of requestDevice(): the USER picks the node. */
    private fun showChooser() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        // Explain WHY a scan would come back empty instead of pretending no radio
        // is nearby: Android 12+ returns zero results (no error) without the
        // "Nearby devices" permission, and many OEMs also need Location ON.
        if (!RadioFinder.hasScanPermission(this)) {
            AlertDialog.Builder(this)
                .setTitle("Bluetooth permission needed")
                .setMessage(
                    "Wardriving needs the 'Nearby devices' permission to see Meshtastic radios.\n\n" +
                        "Tap Open settings → Permissions → Nearby devices → Allow, then come back.",
                )
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:$packageName"),
                        ),
                    )
                }
                .setNegativeButton("Close", null)
                .show()
            return
        }
        if (!RadioFinder.locationEnabled(this)) {
            AlertDialog.Builder(this)
                .setTitle("Location is off")
                .setMessage(
                    "Android hides Bluetooth scan results while Location is off.\n\n" +
                        "Turn Location on (and allow it for Wardriving), then tap Connect again.",
                )
                .setPositiveButton("Open location settings") { _, _ ->
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
                .setNegativeButton("Close", null)
                .show()
            return
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = "Scanning for Meshtastic radios…"
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, 8)
        }
        list.addView(title)
        val scroll = android.widget.ScrollView(this).apply { addView(list) }
        val dlg = AlertDialog.Builder(this)
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Rescan") { _, _ -> showChooser() }
            .create()
        dlg.show()
        // Solid opaque panel: the default dialog window is translucent, which made
        // light text wash out over the map behind it.
        dlg.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(0xFF14191A.toInt()),
        )

        scope.launch {
            val found = withContext(Dispatchers.IO) { RadioFinder.scanAll(this@MainActivity) }
            if (isFinishing) { dlg.dismiss(); return@launch }
            list.removeAllViews()
            // removeAllViews() drops the header too — put it back so the panel
            // always says what it is (it silently vanished after the scan).
            list.addView(title)
            if (found.isEmpty()) {
                title.text = "No Meshtastic radio found (scanned ${found.size})"
                list.addView(TextView(this@MainActivity).apply {
                    text = "Make sure the radio is on and within a few metres, then tap Rescan."
                    setTextColor(Color.rgb(255, 170, 170))
                })
                return@launch
            }
            title.text = "Choose a radio (${found.size})"
            for (f in found) {
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(0xFF1F2A24.toInt())
                    setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
                    setOnClickListener {
                        SurveyTarget.mac = f.mac
                        settings.lastRadioMac = f.mac
                        toast("Connecting to ${f.name ?: f.mac}…")
                        dlg.dismiss()
                        SurveyForegroundService.start(this@MainActivity, f.mac)
                    }
                }
                row.addView(TextView(this@MainActivity).apply {
                    text = f.name ?: "(unnamed radio)"
                    setTextColor(Color.WHITE)
                    textSize = 15f
                })
                row.addView(TextView(this@MainActivity).apply {
                    text = "${f.mac}   RSSI ${f.rssi} dBm"
                    // High contrast: this used to be dim gray (180,200,190) at 12sp
                    // and was unreadable on the dark panel (user report 2026-10-24).
                    setTextColor(Color.WHITE)
                    textSize = 13.5f
                })
                list.addView(row, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(0, 4, 0, 4)
                })
            }
        }
    }

    /** Manual ping is UNCONDITIONAL in the web client (explicit user intent). */
    private fun onPingNow() {
        SurveyForegroundService.manualPing(this)
        toast("Ping requested")
    }

    private fun onModeTap() {
        settings.surveyMode = if (settings.surveyMode == "active") "passive" else "active"
        SurveyForegroundService.reloadSurveyConfig(this)
        updateStatus()
    }

    private fun onSmartTap() {
        settings.smartEnabled = !settings.smartEnabled
        SurveyForegroundService.reloadSurveyConfig(this)
        updateStatus()
    }

    /** Follow-me toggle (web client's follow toggle; persisted since 2026-11-30). */
    private fun onFollowTap() {
        LiveState.followEnabled = !LiveState.followEnabled
        // Persisted user preference (Gregory 2026-11-30, iOS 'followMe' parity):
        // survives app restarts; restore happens in onCreate. Explicit taps only.
        settings.setFollowEnabled(LiveState.followEnabled)
        if (LiveState.followEnabled) {
            // Tracking the phone overrides an active whole-area Fit (no camera
            // restore — the next follow tick owns the camera anyway).
            if (LiveState.fitEnabled) {
                LiveState.fitEnabled = false
                mapController.cancelFit()
            }
            mapController.armFollow()
        }
        LiveState.log("follow → ${if (LiveState.followEnabled) "on" else "off"}")
        updateStatus()
    }

    /**
     * Fit whole-node-area toggle: ON frames every mesh node (zoom out to see the
     * whole node area); OFF restores the view that was on screen when Fit turned
     * on. Fit and Follow are mutually exclusive — turning Fit on drops Follow so
     * its camera ticks cannot yank the zoomed-out view back to the phone.
     */
    private fun onFitTap() {
        LiveState.fitEnabled = !LiveState.fitEnabled
        if (LiveState.fitEnabled) {
            if (LiveState.followEnabled) {
                LiveState.followEnabled = false
            }
            mapController.fitToCoverage()
        } else {
            mapController.exitFit()
        }
        LiveState.log("fit → ${if (LiveState.fitEnabled) "on" else "off"}")
        updateStatus()
    }

    // ── in-app update ───────────────────────────────────────────────────────

    /**
     * Ask the server what the latest build is and show the update chip when it is
     * newer than this APK. Comparison is by versionCode (monotonic), never by the
     * display name, and a downgrade is never offered — see [VersionCheck].
     */
    private fun checkForUpdate(announce: Boolean) {
        scope.launch {
            val info = api.fetchVersion()
            val offer = VersionCheck.decide(info, BuildConfig.VERSION_CODE)
            pendingUpdate = offer
            if (!::updateBtn.isInitialized) return@launch
            if (offer == null) {
                updateBtn.visibility = View.GONE
                if (announce) {
                    toast(
                        if (info == null) "Couldn't reach the server"
                        else "Up to date — v${BuildConfig.VERSION_NAME}",
                    )
                }
            } else {
                val mandatory = VersionCheck.isMandatory(offer, BuildConfig.VERSION_CODE)
                updateBtn.text = buildString {
                    append(if (mandatory) "Update required: v" else "Update available: v")
                    append(offer.versionName)
                    if (!offer.notes.isNullOrBlank()) append(" — ").append(offer.notes)
                }
                updateBtn.visibility = View.VISIBLE
                if (announce) toast("Update available: v${offer.versionName}")
            }
        }
    }

    /** Escape hatch: open the newest APK in the browser (for installers that refuse). */
    private fun openLatestInBrowser() {
        scope.launch {
            val info = api.fetchVersion()
            val url = info?.url
            if (url.isNullOrBlank()) {
                toast("Couldn't reach the server")
                return@launch
            }
            UpdateManager.openInBrowser(this@MainActivity, url, settings.serverBase)
        }
    }

    /** Download the advertised APK, verify its hash, then hand it to the installer. */
    private fun onUpdateTap() {
        val info = pendingUpdate ?: return
        // Prefer Shizuku: it installs at shell privilege, so the OEM installer
        // gate that refuses app-initiated sideloads on this device is irrelevant.
        if (UpdateManager.shizukuGranted()) {
            toast("Downloading v${info.versionName}… (via Shizuku)")
            scope.launch {
                when (val r = UpdateManager.download(this@MainActivity, info, settings.serverBase)) {
                    is UpdateManager.Result.Ready -> {
                        val ok = withContext(Dispatchers.IO) {
                            UpdateManager.installViaShizuku(this@MainActivity, r.file)
                        }
                        if (!ok) {
                            toast("Shizuku install failed — using the system installer")
                            UpdateManager.install(this@MainActivity, r.file)
                        }
                    }
                    is UpdateManager.Result.Failed -> toast("Update failed: ${r.reason}")
                }
            }
            return
        }
        if (UpdateManager.shizukuRunning()) {
            UpdateManager.requestShizuku(SHIZUKU_PERM_REQ)
            toast("Allow Shizuku, then the update continues")
            return
        }

        // Shizuku is not available: the system installer needs the unknown-sources
        // grant (only this fallback path needs it).
        if (!UpdateManager.canInstall(this)) {
            UpdateManager.requestInstallPermission(this)
            toast("Allow installs for Wardriving, then tap Update again")
            return
        }

        toast("Downloading v${info.versionName}…")
        scope.launch {
            when (val r = UpdateManager.download(this@MainActivity, info, settings.serverBase)) {
                is UpdateManager.Result.Ready -> {
                    // The system installer now takes over with its own confirmation.
                    // Do NOT auto-fallback on a timer: the installer waiting for the
                    // user looks exactly like a refusal, and jumping to the browser
                    // would steal focus from its prompt (observed 2026-10-24).
                    if (!UpdateManager.install(this@MainActivity, r.file)) {
                        toast("No installer available — opening the download")
                        UpdateManager.openInBrowser(this@MainActivity, info.url, settings.serverBase)
                    }
                }
                is UpdateManager.Result.Failed -> toast("Update failed: ${r.reason}")
            }
        }
    }

    private fun showSettings() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        // Server is chosen through the picker only (contract §8): a raw URL
        // edit could save an unvalidated host. This row shows the current
        // base + region code and re-opens the picker.
        var settingsDialog: android.app.AlertDialog? = null
        val serverRow = TextView(this).apply {
            text = if (settings.serverBase.isEmpty()) "No server chosen — pick one"
            else settings.serverBase + if (settings.regionCode.isNotBlank()) "  ·  ${settings.regionCode}" else ""
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(0, 6, 0, 6)
            // Switching dismisses this dialog (its rows are static snapshots —
            // leaving it open behind the picker showed a stale base/region after
            // a switch) and re-opens a fresh one once the new server connects.
            setOnClickListener { settingsDialog?.dismiss(); showServerPicker(firstRun = false, reopenSettings = true) }
        }
        // t_deddae74: chosen server's coverage layer link + direct hand-off into the
        // official Meshtastic app. Its Google flavor registers VIEW/SEND intent filters
        // for application/geo+json (meshtastic/Meshtastic-Android#6136) and imports the
        // handed file as a map overlay; the F-Droid flavor renders no overlays, so the
        // fallback copies the URL for Map → Layers → Add Network Layer.
        val coverageRow = TextView(this).apply {
            text = "Tap for the live link and \"Add to Meshtastic\""
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(0, 6, 0, 6)
            setOnClickListener { showCoverageDialog() }
        }
        // (t_0a7cfcd6) free-text API-key field REMOVED: its text was captured at
        // dialog-build time and re-keyed onto whatever serverBase was CURRENT at
        // Save time — switching servers via the picker behind this still-open
        // dialog paired a stale secret with the new server's clientId (measured
        // on-device 2026-11-07). Per-server creds are machine-managed (register/
        // reuse); manual paste is the immediate long-press on Server access below.
        val intervalIn = EditText(this).apply {
            setText((settings.intervalMs / 1000).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "interval seconds"
        }
        val reportBox = android.widget.CheckBox(this).apply {
            text = "Also report position over internet"
            setTextColor(Color.WHITE)
            isChecked = settings.reportOverInternet()
        }
        val reconBox = android.widget.CheckBox(this).apply {
            text = "Recon: forward foreign pings I hear (src=obs)"
            setTextColor(Color.WHITE)
            isChecked = settings.reconEnabled()
        }
        val hopsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 6, 0, 6)
        }
        val hopsLabel = TextView(this).apply {
            text = "Consumed hops: "
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        val hopsSpinner = android.widget.Spinner(this)
        val hopsAdapter = android.widget.ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            listOf("Any", "0 — direct only", "≤ 1", "≤ 2", "≤ 3", "≤ 5", "≤ 7"),
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        hopsSpinner.adapter = hopsAdapter
        hopsSpinner.setSelection(when (settings.consumedHops()) { null -> 0; 0 -> 1; 1 -> 2; 2 -> 3; 3 -> 4; 5 -> 5; else -> 6 })
        hopsRow.addView(hopsLabel)
        hopsRow.addView(hopsSpinner)
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(label("Server (tap to change)"))
            addView(serverRow)
            addView(label("Coverage layer (GeoJSON)"))
            addView(coverageRow)
            addView(label("Survey interval (seconds)"))
            addView(intervalIn)
            addView(label("Server access"))
            addView(TextView(this@MainActivity).apply {
                fun refresh() {
                    text = if (settings.apiKey.isBlank()) {
                        "No key yet — tap to get one automatically" +
                            " (long-press: paste an existing key)"
                    } else {
                        "Key set${if (settings.clientId.isNotBlank()) " (client ${settings.clientId})" else ""}" +
                            " — managed per server (long-press: replace)"
                    }
                }
                refresh()
                setTextColor(Color.WHITE)
                textSize = 13f
                setPadding(0, 6, 0, 6)
                setOnClickListener {
                    if (settings.apiKey.isNotBlank()) { refresh(); toast("A key is already set for ${settings.serverBase}"); return@setOnClickListener }
                    toast("Requesting a key…")
                    scope.launch {
                        val issued = api.registerClient("wardriving-android")
                        if (issued == null) {
                            toast("Server refused — check the server URL")
                        } else {
                            // t_0a7cfcd6: one atomic write, bound to the live base NOW
                            val base = settings.serverBase
                            if (base.isNotEmpty()) {
                                settings.putCreds(base, issued.first, issued.second, settings.regionCode)
                                LiveState.authError = false
                                refresh()
                                toast("Key issued (client ${issued.first})")
                            }
                        }
                    }
                }
                // Immediate-bind manual key entry (admin path): writes the CURRENT
                // server's entry at click time — no dialog-build snapshot, no
                // Save-time re-keying window (t_0a7cfcd6).
                setOnLongClickListener {
                    val base = settings.serverBase
                    if (base.isEmpty()) { toast("Connect a server first"); return@setOnLongClickListener true }
                    val input = EditText(this@MainActivity).apply {
                        inputType = InputType.TYPE_CLASS_TEXT
                        hint = "existing X-API-Key for $base"
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Paste key")
                        .setMessage(base)
                        .setView(input)
                        .setPositiveButton("Save for this server") { _, _ ->
                            val v = input.text.toString().trim()
                            if (v.isNotEmpty()) {
                                settings.putCreds(base, settings.credsFor(base)?.clientId ?: "", v, settings.regionCode)
                                LiveState.authError = false
                                refresh()
                                toast("Key stored for $base")
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                    true
                }
            })
            addView(TextView(this@MainActivity).apply {
                text = "Provision radio channel (Wardriving, name+PSK verified)"
                setTextColor(Color.WHITE)
                textSize = 13f
                setPadding(0, 10, 0, 6)
                setOnClickListener {
                    SurveyForegroundService.provisionNow()
                    toast("Provisioning…")
                }
            })
            addView(label("Installed version"))
            addView(TextView(this@MainActivity).apply {
                text = "Trouble installing? Open the download in a browser"
                setTextColor(Color.WHITE)
                textSize = 13f
                setPadding(0, 10, 0, 4)
                setOnClickListener { openLatestInBrowser() }
            })
            addView(TextView(this@MainActivity).apply {
                text = "v${BuildConfig.VERSION_NAME}"
                setTextColor(Color.WHITE)
                textSize = 14f
            })
            // Source offer (GPLv3 §6d designated place; Gregory 2026-12-29). Complete
            // corresponding source (incl. the patched meshtastic-sdk fork + build
            // scripts) free at buffalora.org/opensource + the GitHub repos.
            addView(label("Source code (GPL-3.0-or-later)"))
            addView(TextView(this@MainActivity).apply {
                text = "The complete corresponding source — including all dependencies and modifications — is available at no charge to anyone who has this app: https://buffalora.org/opensource/"
                setTextColor(Color.WHITE)
                textSize = 12f
                setPadding(0, 2, 0, 8)
            })
            addView(reportBox)
            addView(reconBox)
            addView(hopsRow)

            // ── Leaderboard (collapsible; fetched when this sheet opens, and on
            // Refresh — never on a hot loop; Noise/Journal idiom) ──
            val lbBody = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            var lbExpanded = true
            val lbHeader = TextView(this@MainActivity).apply {
                text = "▾ Leaderboard"
                setTextColor(Color.WHITE)
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, 14, 0, 4)
                setOnClickListener {
                    lbExpanded = !lbExpanded
                    lbBody.visibility = if (lbExpanded) View.VISIBLE else View.GONE
                    text = if (lbExpanded) "▾ Leaderboard" else "▸ Leaderboard"
                }
            }
            addView(lbHeader)
            addView(lbBody)
            loadLeaderboards(lbBody)
        }
        // Scrollable: the sheet now carries the Leaderboard lists too.
        val lbScroll = android.widget.ScrollView(this).apply { addView(wrap) }
        settingsDialog = AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(lbScroll)
            .setNeutralButton("Check updates") { _, _ -> checkForUpdate(announce = true) }
            .setPositiveButton("Save") { _, _ ->
                // t_0a7cfcd6: NO settings.apiKey write here — a dialog built
                // against one server must never stamp its key onto another.
                LiveState.authError = false
                settings.setReportOverInternet(reportBox.isChecked)
                settings.setReconEnabled(reconBox.isChecked)
                settings.setConsumedHops(
                    when (hopsSpinner.selectedItemPosition) {
                        0 -> null
                        1 -> 0
                        2 -> 1
                        3 -> 2
                        4 -> 3
                        5 -> 5
                        else -> 7
                    }
                )
                intervalIn.text.toString().toLongOrNull()?.let { settings.intervalMs = it * 1000 }
                SurveyForegroundService.reloadSurveyConfig(this)
                updateStatus()
            }
            .setNeutralButton("Basemap") { _, _ -> pickBasemap() }
            .setNegativeButton("Close", null)
            .show()
    }

    // ── multi-region server picker (contract v1 §8) ─────────────────────────
    // First run and Settings both land here: pick from the published directory
    // or enter an https address. Selection always goes through connectToServer,
    // so a server is NEVER saved before it proves itself via /api/hello.

    private fun showServerPicker(firstRun: Boolean, reopenSettings: Boolean = false) {
        val afterConnect: () -> Unit = {
            if (reopenSettings) showSettings()
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val statusTv = TextView(this).apply {
            text = "Loading server directory…"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(0, 0, 0, 8)
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val customList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val customHeader = TextView(this).apply {
            text = "Custom servers"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(0, 8, 0, 4)
        }
        val manualIn = EditText(this).apply {
            hint = "…or enter server address (https://…)"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        val addBtn = Button(this).apply { text = "Add custom server" }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(statusTv)
            addView(customHeader)
            addView(customList)
            addView(list)
            addView(manualIn)
            addView(addBtn)
        }
        var dlg: android.app.AlertDialog? = null
        dlg = android.app.AlertDialog.Builder(this)
            .setTitle(if (firstRun) "Choose your Wardriving server" else "Change server")
            .setView(android.widget.ScrollView(this).apply { addView(body) })
            .setPositiveButton("Connect", null) // rel-wired below so it can refuse to close
            .apply { if (!firstRun) setNegativeButton("Cancel", null) else setNegativeButton("Quit") { _, _ -> finish() } }
            .create()
        dlg.setCancelable(!firstRun)
        dlg.show()
        addBtn.setOnClickListener {
            val u = manualIn.text.toString().trim()
            if (u.isNotEmpty()) addCustomServer(u) { renderCustomServers(customList, dlg) }
        }
        renderCustomServers(customList, dlg)
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val u = manualIn.text.toString().trim()
            if (u.isNotEmpty()) connectToServer(u) { dlg?.dismiss(); afterConnect() }
            else toast("Pick a region above or enter a server address")
        }
        scope.launch {
            // Live directory first; the bundled snapshot is the offline/off-tailnet
            // fallback — the only path back when a region's URL has died.
            var servers = api.fetchDirectory(settings.directoryUrl)
            var src = "directory"
            if (servers.isEmpty()) {
                servers = try {
                    api.parseDirectory(resources.openRawResource(R.raw.servers).bufferedReader().use { it.readText() })
                } catch (t: Throwable) {
                    emptyList()
                }
                src = "bundled snapshot"
            }
            if (servers.isEmpty()) {
                statusTv.text = "Server directory unavailable — enter an address below"
            } else {
                statusTv.text = "${servers.size} region${if (servers.size > 1) "s" else ""} ($src)"
                servers.forEach { s ->
                    list.addView(TextView(this@MainActivity).apply {
                        text = buildString {
                            append(s.iata.ifBlank { "?" })
                            append(" — ")
                            append(s.name)
                            if (s.note.isNotBlank()) append("  ·  ").append(s.note)
                        }
                        setTextColor(Color.WHITE)
                        textSize = 15f
                        setPadding(0, 14, 0, 14)
                        setOnClickListener { connectToServer(s.url) { dlg?.dismiss(); afterConnect() } }
                    })
                }
            }
        }
    }

    /** Rebuild the "Custom servers" rows (user-managed, t_9176b618). Tap a
     *  row's label to connect; ✎ relabels; ✕ removes (entry + credential).
     *  Removing the ACTIVE server is refused — switch away first. */
    private fun renderCustomServers(customList: LinearLayout, dlg: android.app.AlertDialog?) {
        customList.removeAllViews()
        settings.customServers().forEach { c ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply {
                text = "${c.label} — ${c.url}"
                setTextColor(Color.WHITE)
                textSize = 14f
                setPadding(0, 14, 8, 14)
                setOnClickListener { connectToServer(c.url) { dlg?.dismiss() } }
            })
            row.addView(Button(this).apply {
                text = "✎"
                setOnClickListener {
                    val inp = EditText(this@MainActivity).apply { setText(c.label) }
                    android.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle("Rename server")
                        .setView(inp)
                        .setPositiveButton("Save") { d, _ ->
                            val nl = inp.text.toString().trim()
                            if (nl.isNotEmpty()) settings.renameCustomServer(c.url, nl)
                            d.dismiss()
                            renderCustomServers(customList, dlg)
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            })
            row.addView(Button(this).apply {
                text = "✕"
                setOnClickListener {
                    if (c.url == settings.serverBase) {
                        toast("That is the active server — switch away before removing it")
                    } else {
                        settings.removeCustomServer(c.url)
                        renderCustomServers(customList, dlg)
                        toast("Removed custom server")
                    }
                }
            })
            customList.addView(row)
        }
    }

    /** Validate + SAVE a custom server WITHOUT switching (t_9176b618):
     *  https-only, /api/hello ok, grid params match — same gates as
     *  connectToServer, minus credential mint / serverBase switch. */
    private fun addCustomServer(rawUrl: String, onSaved: () -> Unit) {
        val url = rawUrl.trim().trimEnd('/')
        if (!url.startsWith("https://")) { toast("Server address must start with https://"); return }
        scope.launch {
            val hello = api.fetchHello(url)
            if (hello == null) { toast("Not a Wardriving server (no /api/hello) or offline — not saved"); return@launch }
            val gridOk =
                kotlin.math.abs(hello.cellSize - org.wardriving.core.GridMath.DEFAULT_CELL_SIZE) < 1e-6 &&
                    kotlin.math.abs(hello.gridRefLat - org.wardriving.core.GridMath.GRID_REF_LAT) < 1e-6
            if (!gridOk) { toast("Server grid parameters differ from this app — refusing (not saved)"); return@launch }
            val label = hello.regionName.ifBlank { url.substringAfter("://").substringBefore("/") }
            settings.addCustomServer(url, label)
            onSaved()
            toast("Saved custom server")
        }
    }

    /**
     * Validate + adopt a server: https only; the host must answer
     * GET /api/hello with ok=true and the SAME grid params this app renders
     * with (GridMath) — a mismatched grid paints cells kilometres off, so we
     * refuse. Then ensure credentials exist for THAT url (per-server map;
     * mint via /api/register when absent) and only then save serverBase.
     */
    private fun connectToServer(rawUrl: String, onDone: (() -> Unit)? = null) {
        val url = rawUrl.trim().trimEnd('/')
        if (!url.startsWith("https://")) { toast("Server address must start with https://"); return }
        toast("Connecting to $url…")
        scope.launch {
            val hello = api.fetchHello(url)
            if (hello == null) { toast("Not a Wardriving server (no /api/hello) or offline"); return@launch }
            val gridOk =
                kotlin.math.abs(hello.cellSize - org.wardriving.core.GridMath.DEFAULT_CELL_SIZE) < 1e-6 &&
                kotlin.math.abs(hello.gridRefLat - org.wardriving.core.GridMath.GRID_REF_LAT) < 1e-6
            if (!gridOk) { toast("Server grid parameters differ from this app — refusing"); return@launch }
            val existing = settings.credsFor(url)
            if (existing == null || existing.secret.isBlank()) {
                val issued = api.registerAt(url, "wardriving-android")
                if (issued == null) { toast("Server refused registration (invite required?)"); return@launch }
                settings.putCreds(url, issued.first, issued.second, hello.regionCode)
            } else {
                settings.putCreds(url, existing.clientId, existing.secret, hello.regionCode)
            }
            settings.serverBase = url
            LiveState.authError = false
            // Server switch (t_456ff4ce, parity with iOS serverChanged() clear
            // shipped in b905885): drop the previous region's grid/nodes and
            // paint the NEW server's disk cache immediately if one exists.
            LiveState.updateGrid(emptyList())
            LiveState.updateNodes(emptyList())
            loadCachedGrid()
            onDone?.invoke()
            val region = if (hello.regionCode.isNotBlank()) "${hello.regionCode} — ${hello.regionName}" else hello.regionName
            toast(if (region.isNotBlank()) "Connected to $region" else "Connected")
            SurveyForegroundService.reloadSurveyConfig(this@MainActivity)
            updateStatus()
        }
    }

    /**
     * Paint the last-known grid from disk (t_456ff4ce): read the active
     * server's GridDiskStore cache, parse it with the same per-object
     * GridCell.fromMap path as the live fetch, and push it into LiveState so
     * the map renders before (or without) any network response. Runs on IO —
     * onCreate is never blocked beyond coroutine dispatch; missing/corrupt is
     * silently ignored (the 20 s poll supplies truth once the net does).
     */
    private fun loadCachedGrid() {
        val base = settings.serverBase
        if (base.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val cached = gridDisk.load(base) ?: return@launch
            val cells = parseGridRows(cached.first)
            if (cells.isNotEmpty()) withContext(Dispatchers.Main) { LiveState.updateGrid(cells) }
        }
    }

    /** Server rows → cells, mirroring ServerApi.fetchGrid's parse exactly. */
    private fun parseGridRows(rowsJson: String): List<org.wardriving.core.net.GridCell> = try {
        val arr = org.json.JSONArray(rowsJson)
        val cells = ArrayList<org.wardriving.core.net.GridCell>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val map = HashMap<String, Any?>(obj.length())
            for (k in obj.keys()) map[k] = obj.opt(k)
            org.wardriving.core.net.GridCell.fromMap(map)?.let { cells.add(it) }
        }
        cells
    } catch (e: Exception) {
        emptyList()
    }

    // ── Coverage GeoJSON hand-off (t_deddae74) ──────────────────────────────
    // Server is the single source: <base>/grid.geojson (application/geo+json,
    // 300 m cells). Recommended Android route = NETWORK LAYER URL — Meshtastic's
    // Map → Layers → Add Network Layer carries its own refresh button. The direct
    // "Add to Meshtastic" button is the convenience path: the official
    // Google-flavor registers VIEW/SEND filters for application/geo+json
    // (meshtastic/Meshtastic-Android#6136) and imports the file we hand it.

    private fun coverageGeoJsonUrl(): String? {
        val base = settings.serverBase
        if (base.isEmpty()) return null
        return base.trimEnd('/') + "/grid.geojson"
    }

    /** Doubles as the Meshtastic layer display name (upstream names layers from the file). */
    private fun coverageLayerFileName(): String =
        (if (settings.regionCode.isNotBlank()) settings.regionCode.lowercase() else "wardriving") + "-coverage.geojson"

    private fun copyCoverageUrl(url: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("coverage geojson", url))
        toast("GeoJSON URL copied")
    }

    private fun showCoverageDialog() {
        val url = coverageGeoJsonUrl()
        if (url == null) { toast("Pick a server first"); return }
        val steps = url + "\n\n" +
            "1. RECOMMENDED — network layer (auto-refresh):\n" +
            "   Copy URL, then in Meshtastic open Map → Layers →\n" +
            "   Add Network Layer, paste, Add.\n\n" +
            "2. Direct import (official Google Play Meshtastic only):\n" +
            "   press \"Add to Meshtastic\" below — it opens the app's\n" +
            "   map with the coverage layer added.\n\n" +
            "3. Offline copy: Download file → saved to Downloads →\n" +
            "   Meshtastic Map → Layers → Add Layer → pick the file."
        AlertDialog.Builder(this)
            .setTitle("Coverage layer in Meshtastic")
            .setMessage(steps)
            .setPositiveButton("Copy URL") { _, _ -> copyCoverageUrl(url) }
            .setNeutralButton("Add to Meshtastic") { _, _ -> shareLayerToMeshtastic(url) }
            .setNegativeButton("Download file") { _, _ -> downloadCoverageFile(url) }
            .show()
    }

    /** Fetch the layer bytes verbatim, expose via FileProvider, ACTION_VIEW as
     *  application/geo+json — the official Google-flavor imports it (#6136).
     *  F-Droid flavor renders no overlays → no resolver: copy URL + explain. */
    private fun shareLayerToMeshtastic(url: String) {
        toast("Downloading layer…")
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                try {
                    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 60_000
                    val bytes = conn.inputStream.use { it.readBytes() }
                    conn.disconnect()
                    // must actually be the FeatureCollection object, not an error page
                    if (bytes.size < 64 || bytes.first() != '{'.code.toByte()) return@withContext null
                    val dir = java.io.File(cacheDir, "geojson").apply { mkdirs() }
                    val f = java.io.File(dir, coverageLayerFileName())
                    f.writeBytes(bytes)
                    f
                } catch (e: Exception) { null }
            }
            if (file == null) { toast("Layer download failed — check the network"); return@launch }
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this@MainActivity, "$packageName.updates", file)
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/geo+json")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(intent)
                toast("Opened Meshtastic — coverage layer added to its map")
            } catch (e: android.content.ActivityNotFoundException) {
                copyCoverageUrl(url)
                toast("Official Meshtastic (Google Play flavor) can't open the file — " +
                        "URL copied: use Map → Layers → Add Network Layer")
            }
        }
    }

    /** Public Downloads via the system DownloadManager (no storage permission;
     *  survives app uninstall, readable by Meshtastic's own file picker). */
    private fun downloadCoverageFile(url: String) {
        try {
            val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
            val req = android.app.DownloadManager.Request(android.net.Uri.parse(url))
                .setTitle("wardriving coverage")
                .setDescription(coverageLayerFileName())
                .setDestinationInExternalPublicDir(
                    android.os.Environment.DIRECTORY_DOWNLOADS, coverageLayerFileName())
                .setMimeType("application/geo+json")
            dm.enqueue(req)
            toast("Downloading to Downloads/${coverageLayerFileName()}")
        } catch (e: Exception) {
            toast("Download failed: ${e.message}")
        }
    }

    private fun label(t: String) = TextView(this).apply {
        text = t
        // Readable labels (was dim gray 180,200,190 @12sp).
        setTextColor(Color.WHITE)
        textSize = 13f
        setPadding(0, 8, 0, 2)
    }

    /** Grid overlay modes — the web client's Layers control. */
    private fun pickOverlay() {
        val modes = org.wardriving.core.net.OverlayMode.values()
        val names = modes.map { it.name.lowercase() }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Grid layer")
            .setItems(names) { _, which ->
                mapController.setOverlay(modes[which])
                LiveState.setOverlay(modes[which])
            }
            .show()
    }

    private fun pickPalette() {
        val names = org.wardriving.core.net.StatusPalette.PALETTE_NAMES.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Palette")
            .setItems(names) { _, which ->
                mapController.setPalette(names[which])
                LiveState.setPalette(names[which])
            }
            .show()
    }

    /** Status → colour legend, drawn as swatches. */
    private fun showLegend() {
        val palette = org.wardriving.core.net.StatusPalette.palette(LiveState.paletteName)
        // Radio-procedure legend (Gregory 2026-11-07). Orange/TX (2) is NOT
        // listed: status 2 has zero rows in the live DB (legacy ladder rung);
        // its colour mapping stays for any legacy cell that ever paints it.
        // Legend rows follow the DISPLAY axis — rainbow spectrum
        // (StatusPalette.LEGEND_DISPLAY, kanban t_ef511d76) — matching the web
        // legend's row order exactly. The confirmation-ladder RANK order
        // (GET /api/ladder) is a different axis and is NOT used for layout.
        val statuses = org.wardriving.core.net.StatusPalette.LEGEND_DISPLAY
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 8)
        }
        for (st in statuses) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 6, 0, 6)
            }
            val swatch = android.view.View(this).apply {
                setBackgroundColor(android.graphics.Color.parseColor(org.wardriving.core.net.StatusPalette.color(st, palette)))
            }
            row.addView(swatch, LinearLayout.LayoutParams(28, 28).apply { setMargins(0, 0, 12, 0) })
            row.addView(TextView(this).apply {
                text = org.wardriving.core.net.StatusPalette.label(st)
                setTextColor(Color.WHITE)
                textSize = 14f
            })
            box.addView(row)
        }
        // P25 (web legend parity, index.html:447-450): the three SKIP-dot rows —
        // the colour encodes WHY smart declined to TX — plus the served
        // time-opacity note, worded as the web legend words them.
        val skipRows = listOf(
            org.wardriving.core.net.StatusPalette.Dots.BLACK to "Black· skipped: cell already fully green",
            org.wardriving.core.net.StatusPalette.Dots.WHITE to "White· skipped: channel congested",
            org.wardriving.core.net.StatusPalette.Dots.PINK to "Pink· skipped: other reason",
        )
        for ((hex, swText) in skipRows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 6, 0, 6)
            }
            val swatch = android.view.View(this).apply {
                setBackgroundColor(android.graphics.Color.parseColor(hex))
            }
            row.addView(swatch, LinearLayout.LayoutParams(28, 28).apply { setMargins(0, 0, 12, 0) })
            row.addView(TextView(this).apply {
                text = swText
                setTextColor(Color.WHITE)
                textSize = 14f
            })
            box.addView(row)
        }
        box.addView(TextView(this).apply {
            text = "opacity = time: full 30d, fades to 10% (never dropped)"
            setTextColor(Color.rgb(180, 200, 190))
            textSize = 12f
            setPadding(0, 10, 0, 0)
        })
        AlertDialog.Builder(this)
            .setTitle("Coverage legend")
            .setView(box)
            .setPositiveButton("Close", null)
            .show()
    }

    /** Rolling event journal (clientLog analog). */
    private fun showJournal() {
        val tv = TextView(this).apply {
            text = LiveState.journal.lines().joinToString("\n").ifEmpty { "(no events yet)" }
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(16, 12, 16, 12)
            setTextIsSelectable(true)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("Journal")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
    }

    /**
     * Noise-floor reading (F2 parity with the web client's sparkline panel).
     * Shows the server's current ambient baseline + latest reading, plus a
     * coarse text history of the last ~60 samples. Server-side: the ear radio's
     * noise sampler writes /api/noise every 30 s; the app is a reader, no radio
     * involvement needed (and none of the FGS polling hammers the endpoint —
     * only open on demand, like Journal).
     */
    private fun showNoise() {
        val tv = TextView(this).apply {
            text = "Fetching noise floor…"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(24, 16, 24, 16)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Noise floor")
            .setView(tv)
            .setPositiveButton("Close", null)
            .show()
        scope.launch {
            val info = api.fetchNoise()
            if (isFinishing) { dlg.dismiss(); return@launch }
            if (info == null) {
                tv.text = "Couldn't reach the server.\nCheck the server URL in Settings."
                return@launch
            }
            val base = info.baselineDbm?.let { "%.0f dBm".format(it) } ?: "—"
            val latest = info.latestDbm?.let { "%.0f dBm".format(it) } ?: "—"
            val spark = sparkline(info.recent.takeLast(60))
            tv.text = buildString {
                append("Baseline: ").append(base).append('\n')
                append("Latest:   ").append(latest).append('\n')
                append("Samples:  ").append(info.count).append('\n')
                if (info.recent.isNotEmpty()) {
                    append('\n').append("Last ${info.recent.size} readings, oldest → newest:").append('\n')
                    append(spark).append('\n')
                    val min = info.recent.min(); val max = info.recent.max()
                    append("range %.0f … %.0f dBm".format(min, max))
                }
            }
        }
    }

    /** Coarse unicode sparkline — no canvas dependency, readable at 12sp. */
    private fun sparkline(values: List<Double>): String {
        if (values.isEmpty()) return ""
        val min = values.min(); val max = values.max()
        val span = Math.max(1e-9, max - min)
        val bars = "▁▂▃▄▅▆▇█"
        val sb = StringBuilder(values.size)
        for (v in values) {
            val t = ((v - min) / span)
            sb.append(bars[Math.min(bars.length - 1, (t * bars.length).toInt())])
        }
        return sb.toString()
    }

    /**
     * Leaderboard sheet content (GET /api/leaderboards): three ranked lists
     * (Explored / Confirmed cells, Recon forwarded) + Refresh. Rows render
     * EXACTLY as the server ordered them (top-5, or top-4 + trailing You —
     * the display rule lives server-side); a failure shows one honest line,
     * never fake numbers. `me=` prefers the paired node number (LiveState),
     * then the server-issued client_id, and omits it when neither is known.
     */
    private fun loadLeaderboards(container: LinearLayout) {
        container.removeAllViews()
        val loading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8, 0, 8)
        }
        val spinPx = (20 * resources.displayMetrics.density).toInt()
        loading.addView(
            android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleSmall),
            LinearLayout.LayoutParams(spinPx, spinPx).apply { setMargins(0, 0, 10, 0) },
        )
        loading.addView(TextView(this).apply {
            text = "Loading leaderboards…"
            setTextColor(Color.WHITE)
            textSize = 13f
        })
        container.addView(loading)
        val me = LiveState.selfNodeNum?.toString()
            ?: settings.clientId.trim().takeIf { it.isNotEmpty() }
        scope.launch {
            val res = api.fetchLeaderboards(me)
            if (isFinishing) return@launch
            container.removeAllViews()
            if (res.error != null || res.boards.isEmpty()) {
                container.addView(TextView(this@MainActivity).apply {
                    text = "Leaderboard unavailable"
                    setTextColor(Color.rgb(255, 170, 170))
                    textSize = 13f
                    setPadding(0, 6, 0, 6)
                })
            } else {
                for (b in res.boards) {
                    container.addView(boardSection(b), LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { setMargins(0, 4, 0, 4) })
                }
            }
            container.addView(TextView(this@MainActivity).apply {
                text = "Refresh"
                setTextColor(Color.rgb(120, 220, 160))
                textSize = 13f
                setPadding(0, 8, 0, 4)
                setOnClickListener { loadLeaderboards(container) }
            })
        }
    }

    /** One board: title + "of N participants" + rows in server order. */
    private fun boardSection(b: ServerApi.LeaderBoard): LinearLayout {
        val sec = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF1F2A24.toInt())
            setPadding(12, 8, 12, 8)
        }
        sec.addView(TextView(this).apply {
            text = b.title
            setTextColor(Color.WHITE)
            textSize = 13.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        sec.addView(TextView(this).apply {
            text = "of ${b.totalParticipants} participants"
            // Dim is fine here (11.5sp secondary), matching the label idiom.
            setTextColor(Color.rgb(180, 200, 190))
            textSize = 11.5f
            setPadding(0, 0, 0, 4)
        })
        for (r in b.rows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 2, 0, 2)
            }
            val rowColor = if (r.you) Color.rgb(140, 255, 170) else Color.WHITE
            val left = TextView(this).apply {
                textSize = 13f
                setTextColor(rowColor)
                if (r.you) setTypeface(typeface, android.graphics.Typeface.BOLD)
                text = when {
                    r.rank == null -> "You — unranked"
                    r.you -> "${r.rank}. You"
                    else -> "${r.rank}. ${r.name}"
                }
            }
            row.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // Value right-aligned with its unit — render only what the server sent.
            row.addView(TextView(this).apply {
                text = "${r.value} ${b.unit}".trim()
                textSize = 13f
                setTextColor(rowColor)
                if (r.you) setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            sec.addView(row)
        }
        return sec
    }

    private fun pickBasemap() {
        val names = arrayOf("dark", "light", "satellite")
        AlertDialog.Builder(this)
            .setTitle("Basemap")
            .setItems(names) { _, which ->
                settings.basemap = names[which]
                mapController.setBasemap(names[which])
            }
            .show()
    }

    // ── status ──────────────────────────────────────────────────────────────

    /// P36: 15 s /api/health poll feeding the pill above (web parity cadence).
    /// Blocking OkHttp runs on IO; LiveState is @Volatile so Main reads are safe.
    private fun startHealthPill() {
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        scope.launch {
            while (isActive) {
                var ok = false
                var ver: String? = null
                runCatching {
                    val base = settings.serverBase.trimEnd('/')
                    if (base.isNotEmpty()) withContext(Dispatchers.IO) {
                        val req = okhttp3.Request.Builder().url("$base/api/health").build()
                        client.newCall(req).execute().use { r ->
                            if (r.isSuccessful) {
                                val j = org.json.JSONObject(r.body?.string() ?: "{}")
                                ok = j.has("version") || j.optBoolean("ok")
                                ver = j.optString("version").ifBlank { null }
                            }
                        }
                    }
                }
                LiveState.serverOk = ok
                LiveState.serverVersion = ver
                updateStatus()
                delay(15_000)   // web app.js health interval parity
            }
        }
    }

    private fun updateStatus() {
        if (!::statusBar.isInitialized) return
        val gps = when {
            // P27 (US units, iOS parity): accuracy DISPLAYED in feet
            // (m × 3.28084); the internal gate stays 80 m.
            LiveState.gpsLocked -> "GPS ✓ ${"%.0f ft".format((LiveState.gpsAccuracyM ?: 0f) * 3.28084f)}"
            LiveState.livePosition != null -> "GPS ~"
            else -> "GPS — (${LiveState.gpsNote.ifBlank { "waiting" }})"
        }
        var q = if (LiveState.queueCount > 0) " · ⏳${LiveState.queueCount}" else ""
        // Dot-sync (D5 parity): a syncing backlog is NORMAL, silent state; the
        // chip calls out only on the exception band (>~10 zero-ack cycles,
        // Gregory 2026-11-27) — iOS bannerInfo parity.
        if (LiveState.dotsStallMin > 0) q += " · ⚠${LiveState.pendingDotCount} stuck ~${LiveState.dotsStallMin} min"
        else if (LiveState.pendingDotCount > 0) q += " · 📡${LiveState.pendingDotCount}"
        if (LiveState.authError) q += " · ⚠ set API key"
        // P36 server health/version pill — web polls /api/health every 15 s and
        // shows server identity + reachability; same cadence here, US-neutral
        // chip: filled dot = reachable, version string from the server.
        q += " · ${if (LiveState.serverOk) "●" else "○"} srv ${LiveState.serverVersion ?: "?"}"
        statusBar.text = buildString {
            append(LiveState.connection)
            append(" · slot ").append(LiveState.channelSlot)
            append(" · ").append(gps)
            append(" · ").append(LiveState.gridCells.size).append(" cells")
            append(" · ").append(LiveState.dots.size).append(" dots")
            append(q)
            // Read-only LoRa-equivalence alignment warning (web radioSettingsCheck
            // parity): shown only when connected AND a verified mismatch exists.
            if (LiveState.connection.startsWith("connected") && !LiveState.radioAligned) {
                append(" · ⚠ radio mismatch")
            }
            if (LiveState.lastDecision.isNotEmpty()) append(" · ").append(LiveState.lastDecision)
        }
        // TX-not-attempted error (Gregory 2026-12-13: "if the app couldn't transmit
        // we need to throw some on-screen error"). DISTINCT from a red Drop dot:
        // red = "ping sent, no relay", txError = "ping could NOT be sent at all"
        // (no radio / no verified channel). Must be VISIBLE — prefix the status bar
        // with a warning and tint it red so it can't be missed. Auto-clears ~10s
        // (SurveyForegroundService). Web parity: app.js setRadioStatus "⛔ ...".
        val txErr = LiveState.txError
        if (!txErr.isNullOrEmpty()) {
            statusBar.text = "⛔ $txErr"
            statusBar.setBackgroundColor(0xDDB3261E.toInt())   // red-tinted bar
        } else {
            statusBar.setBackgroundColor(0xCC0B0F0D.toInt())   // normal dark bar
        }
        connectBtn.text = if (LiveState.connection.startsWith("connected")) "Radio" else "Connect"
        modeBtn.text = settings.surveyMode.replaceFirstChar { it.uppercase() }
        smartBtn.text = if (settings.smartEnabled) "Smart on" else "Smart off"
        followBtn.text = if (LiveState.followEnabled) "Follow on" else "Follow off"
        fitBtn.text = if (LiveState.fitEnabled) "Fit on" else "Fit off"
        modeBtn.setBackgroundColor(
            if (settings.surveyMode == "active") 0xFF166534.toInt() else 0xFF3A3F45.toInt()
        )
        smartBtn.setBackgroundColor(
            if (settings.smartEnabled) 0xFF166534.toInt() else 0xFF3A3F45.toInt()
        )
        followBtn.setBackgroundColor(
            if (LiveState.followEnabled) 0xFF166534.toInt() else 0xFF3A3F45.toInt()
        )
        fitBtn.setBackgroundColor(
            if (LiveState.fitEnabled) 0xFF166534.toInt() else 0xFF3A3F45.toInt()
        )
    }

    private fun hasRuntimePermissions(): Boolean = listOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.ACCESS_FINE_LOCATION,
    ).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}

/** Survives FGS START_STICKY restarts (the original intent extras are gone). */
object SurveyTarget {
    @Volatile var mac: String? = null
}