package com.sattarget.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.os.CancellationSignal
import android.text.format.DateFormat
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.widget.addTextChangedListener
import com.sattarget.app.databinding.ActivityMainBinding
import com.sattarget.app.databinding.DialogLocationBinding
import com.sattarget.app.databinding.DialogSatellitesBinding
import com.sattarget.app.databinding.DialogStationBinding
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {
    private lateinit var ui: ActivityMainBinding
    private lateinit var orientation: OrientationSource
    private lateinit var satellites: List<Satellite>
    private val prefs by lazy { getSharedPreferences("sattarget", Context.MODE_PRIVATE) }

    private var lat: Double? = null
    private var lon: Double? = null
    private var manualLocation = false
    private var declination = 0.0
    private var target: Satellite? = null

    /** True when the space station is the target instead of [target]. */
    private var tracking = false
    private var station: SpaceStation? = null
    private var pass: Pass? = null
    private var nextSearch = 0L

    private var aligning = false
    private var headingCorrection = 0.0
    private var pitchCorrection = 0.0

    private var camera: Camera? = null
    private var preview: Preview? = null
    private var cameraStarting = false
    private var baseFocal = 0.0
    private var locationCancel: CancellationSignal? = null

    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            startCamera()
            requestLocation()
            refresh()
        }

    /** What to do once the user has answered the notification request. */
    private var afterNotifyRequest: (() -> Unit)? = null
    private val notifyPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            afterNotifyRequest?.invoke()
            afterNotifyRequest = null
        }

    private val tick = object : Runnable {
        override fun run() {
            updateSun()
            updateStation()
            ui.root.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        satellites = Satellites.load(this)
        orientation = OrientationSource(this) { updatePose() }
        restore()

        ui.pick.setOnClickListener { pickSatellite() }
        ui.station.setOnClickListener { showStation() }
        ui.info.setOnClickListener { if (!aligning) { if (tracking) showStation() else pickSatellite() } }
        ui.align.setOnClickListener { if (aligning) finishAlign() else startAlign() }
        ui.location.setOnClickListener { if (aligning) resetAlign() else editLocation() }
        ui.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            ui.overlay.insetTop = ui.info.height
            ui.overlay.insetBottom = (ui.pick.parent as View).height
            updateFocal()
        }
        setUpTouch()
        loadStation()
        if (savedInstanceState == null) openedFromAlert(intent)
        refresh()
        StationAlerts.startUpdates(this)

        val needed = listOfNotNull(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null
        ).toTypedArray()
        if (savedInstanceState == null && needed.any { !granted(it) }) permissions.launch(needed)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openedFromAlert(intent)
    }

    private fun openedFromAlert(intent: Intent) {
        if (intent.getBooleanExtra(StationAlerts.EXTRA_STATION, false)) setTracking(true)
    }

    override fun onStart() {
        super.onStart()
        orientation.start()
        startCamera()
        requestLocation()
        tick.run()
        updateOrbit()
        updateStatus()
    }

    override fun onStop() {
        super.onStop()
        ui.root.removeCallbacks(tick)
        locationCancel?.cancel()
        orientation.stop()
        ui.overlay.pose = null
        // Heading alignment is only trustworthy while the gyroscope keeps running.
        headingCorrection = 0.0
        setAligning(false)
    }

    private fun granted(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    // ---- Saved state ----

    private fun restore() {
        if (prefs.contains("lat")) {
            manualLocation = prefs.getBoolean("manual", false)
            setLocation(prefs.getString("lat", "0")!!.toDouble(), prefs.getString("lon", "0")!!.toDouble())
        }
        pitchCorrection = prefs.getFloat("pitch", 0f).toDouble()
        tracking = prefs.getBoolean("tracking", false)
        prefs.getString("targetName", null)?.let {
            val saved = Satellite(prefs.getString("targetLon", "0")!!.toDouble(), it)
            // Picks up a corrected name after an app update.
            target = satellites.find { s -> s.lon == saved.lon } ?: saved
        }
    }

    // ---- Sky ----

    private fun setLocation(newLat: Double, newLon: Double) {
        lat = newLat
        lon = newLon
        declination = GeomagneticField(
            newLat.toFloat(), newLon.toFloat(), 0f, System.currentTimeMillis()
        ).declination.toDouble()
        prefs.edit().putString("lat", newLat.toString()).putString("lon", newLon.toString())
            .putBoolean("manual", manualLocation).apply()
        if (station != null) loadStation()
        StationAlerts.scheduleAsync(this)
    }

    private fun refresh() {
        val la = lat
        val lo = lon
        val t = target
        if (!tracking) ui.title.text = t?.let { "${it.name}  ${it.position}" } ?: getString(R.string.tap_to_choose)
        if (la != null && lo != null) {
            val dirs = satellites.map { OverlayView.Marker(it, SkyMath.lookAngles(la, lo, it.lon)) }
            val belt = (-164..164).map { SkyMath.lookAngles(la, lo, lo + it / 2.0) }.filter { it.el >= 0 }
            ui.overlay.setSky(dirs, belt)
        }
        if (tracking) {
            updateStation()
        } else if (la == null || lo == null || t == null) {
            ui.overlay.target = null
            ui.angles.text = ""
        } else {
            val d = SkyMath.lookAngles(la, lo, t.lon)
            ui.overlay.target = OverlayView.Marker(t, d)
            ui.angles.text = if (d.el <= 0) getString(R.string.below_horizon) else String.format(
                Locale.US,
                "Azimuth %.1f° true (%.1f° magnetic)\nElevation %.1f°   LNB skew %+.1f°",
                d.az, SkyMath.norm360(d.az - declination), d.el, SkyMath.skew(la, lo, t.lon)
            )
        }
        updateSun()
        updateStatus()
    }

    private fun updateSun() {
        val la = lat ?: return
        val lo = lon ?: return
        ui.overlay.sun = SkyMath.sun(la, lo, System.currentTimeMillis())
    }

    private fun updatePose() {
        if (orientation.hasFix && lat != null) {
            moveStation()
            ui.overlay.pose = currentPose()
        }
        updateStatus()
    }

    private fun currentPose() =
        CameraPose(orientation.matrix.copyOf(), declination + headingCorrection, pitchCorrection)

    private fun updateStatus() {
        val located = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
            granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        val s = when {
            !orientation.available -> R.string.no_compass
            lat == null -> if (located) R.string.waiting_location else R.string.no_location
            aligning -> if ((ui.overlay.sun?.el ?: -1.0) > 0) R.string.align_sun else R.string.align_landmark
            !granted(Manifest.permission.CAMERA) -> R.string.no_camera
            orientation.locked -> R.string.heading_locked
            orientation.accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW -> R.string.heading_poor
            headingCorrection != 0.0 -> R.string.heading_offset
            else -> R.string.heading_compass
        }
        val text = getString(s)
        if (ui.status.text.toString() != text) ui.status.text = text
    }

    // ---- Space station ----

    private fun loadStation() {
        station = StationAlerts.station(this)
        pass = null
        nextSearch = 0
    }

    private fun updateOrbit() {
        Thread {
            StationOrbit.refresh(applicationContext)
            StationAlerts.scheduleAsync(this)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                loadStation()
                updateStation()
            }
        }.start()
    }

    private fun setTracking(on: Boolean) {
        tracking = on
        prefs.edit().putBoolean("tracking", on).apply()
        refresh()
    }

    /** Once a second: picks the current or next pass and updates the text. */
    private fun updateStation() {
        val s = station
        val now = System.currentTimeMillis()
        if (s != null && (pass?.end ?: 0) <= now && now >= nextSearch) {
            pass = s.passes(now, now + 10 * 86400_000L).firstOrNull()
            // Where there are no passes, such as near the poles, look again only now and then.
            nextSearch = if (pass == null) now + 3600_000 else 0
        }
        val p = pass
        val near = p != null && p.start - now < 10 * 60_000
        ui.overlay.stationPath = if (s != null && p != null && (tracking || near)) s.path(p) else emptyList()
        moveStation()
        if (!tracking) return

        ui.title.text = getString(R.string.station_name)
        val time = DateFormat.getTimeFormat(this)
        ui.angles.text = when {
            lat == null -> ""
            s == null -> getString(R.string.station_no_orbit)
            p == null -> getString(R.string.station_no_passes)
            now >= p.start -> s.look(now)?.let {
                getString(
                    R.string.station_up, it.dir.az, it.dir.el,
                    String.format(Locale.getDefault(), "%,d", Math.round(it.rangeKm)), time.format(Date(p.end))
                )
            } ?: ""
            else -> getString(
                R.string.station_down, time.format(Date(p.start)),
                resources.getStringArray(R.array.compass_points)[SkyMath.compassPoint(p.startDir.az)],
                countdown(p.start - now), Math.round(p.peakDir.el).toInt(), time.format(Date(p.peak))
            )
        }
    }

    /** Every frame, because the station crosses the picture quickly. */
    private fun moveStation() {
        val now = System.currentTimeMillis()
        val p = pass
        val dir = if (p != null && now in p.start..p.end) station?.look(now)?.dir?.takeIf { it.el >= 0 } else null
        ui.overlay.station = dir?.let { OverlayView.Marker(getString(R.string.station_label), it) }
        if (!tracking) return
        // Before it rises, the target is the place on the horizon where it will appear.
        ui.overlay.target = ui.overlay.station ?: p?.takeIf { now < it.start }?.let {
            val at = DateFormat.getTimeFormat(this).format(Date(it.start))
            OverlayView.Marker(getString(R.string.station_rises_here, at), AzEl(it.startDir.az, 0.0))
        }
    }

    private fun countdown(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    private fun showStation() {
        val d = DialogStationBinding.inflate(layoutInflater)
        val now = System.currentTimeMillis()
        val s = station
        val next = s?.passes(now, now + 10 * 86400_000L)?.take(5)?.toList().orEmpty()
        val day = java.text.SimpleDateFormat("EEE d MMM", Locale.getDefault())
        d.passes.text = when {
            lat == null -> getString(R.string.no_location)
            s == null -> getString(R.string.station_no_orbit)
            next.isEmpty() -> getString(R.string.station_no_passes)
            else -> next.joinToString("\n\n") { "${day.format(Date(it.start))}: ${StationAlerts.describe(this, it)}" }
        }
        d.alerts.check(
            when (StationAlerts.mode(this)) {
                AlertMode.ALL -> R.id.alertAll
                AlertMode.VISIBLE -> R.id.alertVisible
                AlertMode.OFF -> R.id.alertOff
            }
        )
        fun showBlocked() {
            d.blocked.visibility = if (StationAlerts.canNotify(this)) View.GONE else View.VISIBLE
        }
        showBlocked()
        d.blocked.setOnClickListener { openNotificationSettings() }
        if (StationAlerts.mode(this) != AlertMode.OFF) askToNotify { showBlocked() }
        d.alerts.setOnCheckedChangeListener { _, id ->
            val m = when (id) {
                R.id.alertAll -> AlertMode.ALL
                R.id.alertVisible -> AlertMode.VISIBLE
                else -> AlertMode.OFF
            }
            StationAlerts.setMode(this, m)
            if (m != AlertMode.OFF) askToNotify { showBlocked() }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.station_name)
            .setView(d.root)
            .setPositiveButton(R.string.station_track) { _, _ -> setTracking(true) }
            .setNegativeButton(R.string.close, null)
            .setNeutralButton(R.string.station_test) { _, _ -> askToNotify { testAlert() } }
            .show()
    }

    /** Asks for permission to show alerts if that is missing, then runs [then] whatever the answer. */
    private fun askToNotify(then: () -> Unit) {
        if (StationAlerts.canNotify(this) || Build.VERSION.SDK_INT < 33) return then()
        afterNotifyRequest = then
        notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun testAlert() {
        val problem = when {
            !StationAlerts.canNotify(this) -> R.string.alert_blocked_toast
            station == null -> R.string.station_no_orbit
            else -> null
        }
        if (problem == null) StationAlerts.test(this)
        Toast.makeText(this, problem ?: R.string.station_test_sent, Toast.LENGTH_LONG).show()
        // Android stops showing its question after two refusals, so settings is the only way left.
        if (problem == R.string.alert_blocked_toast) openNotificationSettings()
    }

    private fun openNotificationSettings() = startActivity(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
    )

    // ---- Alignment ----

    private fun startAlign() {
        if (lat == null || !orientation.hasFix) return
        // Without a gyroscope this stays on the compass, and the correction still applies.
        orientation.lock()
        setAligning(true)
    }

    private fun finishAlign() {
        Log.i(TAG, String.format(Locale.US, "Aligned: heading %+.2f, pitch %+.2f, gyro %b", headingCorrection, pitchCorrection, orientation.locked))
        prefs.edit().putFloat("pitch", pitchCorrection.toFloat()).apply()
        setAligning(false)
    }

    private fun resetAlign() {
        headingCorrection = 0.0
        pitchCorrection = 0.0
        prefs.edit().remove("pitch").apply()
        orientation.unlock()
        setAligning(false)
    }

    private fun setAligning(on: Boolean) {
        aligning = on
        ui.align.setText(if (on) R.string.done else R.string.align)
        ui.location.setText(if (on) R.string.reset else R.string.location)
        ui.pick.isEnabled = !on
        ui.station.isEnabled = !on
        updateStatus()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setUpTouch() {
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val cam = camera ?: return true
                val z = cam.cameraInfo.zoomState.value ?: return true
                cam.cameraControl.setZoomRatio(
                    (z.zoomRatio * d.scaleFactor).coerceIn(max(1f, z.minZoomRatio), min(8f, z.maxZoomRatio))
                )
                return true
            }
        })
        val drag = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                val f = ui.overlay.focal
                if (!aligning || pinch.isInProgress || e2.pointerCount > 1 || f <= 0) return false
                // dx and dy are previous minus current, so dragging right gives a negative dx.
                val (az, el) = OverlayView.dragDegrees(dx, dy, f, currentPose().centre().el)
                headingCorrection = SkyMath.norm180(headingCorrection + az)
                pitchCorrection = (pitchCorrection - el).coerceIn(-15.0, 15.0)
                updatePose()
                return true
            }
        })
        ui.overlay.setOnTouchListener { _, e ->
            pinch.onTouchEvent(e)
            drag.onTouchEvent(e)
            true
        }
    }

    // ---- Camera ----

    private fun startCamera() {
        if (camera != null || cameraStarting || !granted(Manifest.permission.CAMERA)) return
        cameraStarting = true
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraStarting = false
            if (isDestroyed) return@addListener
            try {
                val provider = future.get()
                val ratio = AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO)
                val p = Preview.Builder()
                    .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
                    .build()
                p.setSurfaceProvider(ui.preview.surfaceProvider)
                provider.unbindAll()
                preview = p
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, p).also {
                    it.cameraInfo.zoomState.observe(this) { updateFocal() }
                }
                ui.preview.previewStreamState.observe(this) { updateFocal() }
            } catch (e: Exception) {
                Log.e(TAG, "Camera failed to start", e)
                Toast.makeText(this, R.string.no_camera, Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** Matches the overlay's scale to the lens, stream crop and zoom. */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun updateFocal() {
        val w = ui.preview.width
        val h = ui.preview.height
        if (w == 0 || h == 0) return
        // Typical main phone camera, used until the real one is known.
        var base = focalPixels(5.4, 7.2, 5.4, 1600, 1200, w, h)
        val cam = camera
        val size = preview?.resolutionInfo?.resolution
        if (cam != null && size != null) {
            val info = Camera2CameraInfo.from(cam.cameraInfo)
            val mm = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val phys = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val all = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val active = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (mm != null && phys != null && mm > 0 && phys.width > 0) {
                val kx = if (all != null && active != null) active.width().toDouble() / all.width else 1.0
                val ky = if (all != null && active != null) active.height().toDouble() / all.height else 1.0
                val a = phys.width * kx
                val b = phys.height * ky
                base = focalPixels(
                    mm.toDouble(), max(a, b), min(a, b),
                    max(size.width, size.height), min(size.width, size.height), w, h
                )
                if (base != baseFocal) Log.i(TAG, "Lens ${mm}mm, sensor ${a}x${b}mm, stream $size, focal $base px")
            }
        }
        baseFocal = base
        ui.overlay.focal = base * (cam?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f)
    }

    // ---- Location ----

    @SuppressLint("MissingPermission")
    private fun requestLocation() {
        if (manualLocation) return
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        if (!fine && !granted(Manifest.permission.ACCESS_COARSE_LOCATION)) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = lm.getProviders(true).filter { fine || it != LocationManager.GPS_PROVIDER }
        locationCancel?.cancel()
        val cancel = CancellationSignal().also { locationCancel = it }
        fun use(l: Location?) {
            if (l == null || manualLocation || cancel.isCanceled) return
            setLocation(l.latitude, l.longitude)
            refresh()
        }
        try {
            use(providers.mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time })
            // A few kilometres matter very little here, so any provider's answer is good.
            for (p in providers.filter { it != LocationManager.PASSIVE_PROVIDER }) {
                LocationManagerCompat.getCurrentLocation(
                    lm, p, cancel, ContextCompat.getMainExecutor(this)
                ) { use(it) }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Location refused", e)
        }
    }

    private fun editLocation() {
        val d = DialogLocationBinding.inflate(layoutInflater)
        lat?.let { d.lat.setText(String.format(Locale.US, "%.4f", it)) }
        lon?.let { d.lon.setText(String.format(Locale.US, "%.4f", it)) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.location)
            .setView(d.root)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.use_gps) { _, _ ->
                manualLocation = false
                prefs.edit().putBoolean("manual", false).apply()
                permissions.launch(
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                )
            }
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val la = d.lat.text.toString().toDoubleOrNull()
            val lo = d.lon.text.toString().toDoubleOrNull()
            if (la == null || lo == null || la !in -90.0..90.0 || lo !in -180.0..180.0) {
                Toast.makeText(this, R.string.bad_location, Toast.LENGTH_LONG).show()
            } else {
                manualLocation = true
                setLocation(la, lo)
                refresh()
                dialog.dismiss()
            }
        }
    }

    // ---- Satellite picker ----

    private fun pickSatellite() {
        val d = DialogSatellitesBinding.inflate(layoutInflater)
        val la = lat
        val lo = lon
        fun elevation(s: Satellite) = if (la == null || lo == null) null else SkyMath.lookAngles(la, lo, s.lon)
        // Satellites that can be received come first, each group running west to east.
        val ordered = satellites.sortedBy { (elevation(it)?.el ?: 1.0) <= 0 }
        var shown = ordered
        val adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(i: Int) = shown[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, old: View?, parent: ViewGroup): View {
                val v = old ?: layoutInflater.inflate(android.R.layout.simple_list_item_2, parent, false)
                val s = shown[i]
                val dir = elevation(s)
                v.findViewById<TextView>(android.R.id.text1).text = "${s.position}   ${s.name}"
                v.findViewById<TextView>(android.R.id.text2).text = when {
                    dir == null -> ""
                    dir.el <= 0 -> getString(R.string.below_horizon)
                    else -> String.format(Locale.US, "Azimuth %.1f°, elevation %.1f°", dir.az, dir.el)
                }
                v.alpha = if (dir != null && dir.el <= 0) 0.5f else 1f
                return v
            }
        }
        d.list.adapter = adapter
        d.search.addTextChangedListener { e ->
            val q = e.toString().trim()
            val custom = Satellites.parsePosition(q)
            shown = if (custom != null) {
                val near = ordered.filter { kotlin.math.abs(SkyMath.norm180(it.lon - custom.lon)) < 1.0 }
                near + custom
            } else {
                ordered.filter { it.name.contains(q, true) || it.position.contains(q, true) }
            }
            adapter.notifyDataSetChanged()
        }
        val dialog = AlertDialog.Builder(this).setView(d.root).create()
        d.list.setOnItemClickListener { _, _, i, _ ->
            val s = shown[i]
            target = s
            setTracking(false)
            prefs.edit().putString("targetName", s.name).putString("targetLon", s.lon.toString()).apply()
            refresh()
            dialog.dismiss()
        }
        dialog.show()
    }

    private companion object {
        const val TAG = "SatTarget"
    }
}
