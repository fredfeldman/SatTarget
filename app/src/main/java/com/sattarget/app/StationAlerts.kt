package com.sattarget.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateFormat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.net.HttpURLConnection
import java.net.URL
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Keeps the space station's orbit up to date. Nothing about the user is sent. */
object StationOrbit {
    private const val CATALOG = 25544
    private const val SOURCE = "https://celestrak.org/NORAD/elements/gp.php?CATNR=$CATALOG&FORMAT=TLE"
    private const val HOUR = 3600_000L
    /** Predictions drift by minutes once the orbit data is this old. */
    const val MAX_AGE = 14 * 24 * HOUR

    private fun prefs(c: Context) = c.getSharedPreferences("station", Context.MODE_PRIVATE)

    fun load(c: Context): Sgp4? {
        val p = prefs(c)
        val tle = Tle.parse(p.getString("line1", "")!!, p.getString("line2", "")!!) ?: return null
        return if (System.currentTimeMillis() - tle.epochMs > MAX_AGE) null else Sgp4(tle)
    }

    /** Downloads new orbit data if the saved copy is over six hours old. Call off the main thread. */
    fun refresh(c: Context): Boolean {
        val p = prefs(c)
        val now = System.currentTimeMillis()
        if (load(c) != null && now - p.getLong("fetched", 0) in 0 until 6 * HOUR) return true
        return try {
            val http = URL(SOURCE).openConnection() as HttpURLConnection
            http.connectTimeout = 15_000
            http.readTimeout = 15_000
            http.setRequestProperty("User-Agent", "SatTarget")
            val lines = try {
                if (http.responseCode != 200) throw java.io.IOException("HTTP ${http.responseCode}")
                http.inputStream.bufferedReader().useLines { it.take(10).toList() }
            } finally {
                http.disconnect()
            }
            val tle = Tle.parse(
                lines.firstOrNull { it.startsWith("1 ") } ?: "", lines.firstOrNull { it.startsWith("2 ") } ?: ""
            )
            if (tle == null || tle.catalog != CATALOG) throw java.io.IOException("Unexpected orbit data")
            p.edit().putString("line1", tle.line1).putString("line2", tle.line2).putLong("fetched", now).apply()
            true
        } catch (e: Exception) {
            Log.w(StationAlerts.TAG, "Could not update the space station's orbit", e)
            false
        }
    }
}

enum class AlertMode { ALL, VISIBLE, OFF }

/** Schedules and shows the notification before each pass over the last known location. */
object StationAlerts {
    const val TAG = "SatTarget"
    const val EXTRA_STATION = "station"
    private const val CHANNEL = "station"
    private const val LEAD_MIN = 10
    private const val LEAD = LEAD_MIN * 60_000L
    private const val DAY = 86400_000L
    private val worker = Executors.newSingleThreadExecutor()

    private fun prefs(c: Context) = c.getSharedPreferences("station", Context.MODE_PRIVATE)

    fun mode(c: Context) = AlertMode.valueOf(prefs(c).getString("alerts", AlertMode.ALL.name)!!)

    fun setMode(c: Context, m: AlertMode) {
        prefs(c).edit().putString("alerts", m.name).apply()
        scheduleAsync(c)
    }

    fun canNotify(c: Context) = NotificationManagerCompat.from(c).areNotificationsEnabled()

    /** The station seen from the last known location, or null if either is missing. */
    fun station(c: Context): SpaceStation? {
        val p = c.getSharedPreferences("sattarget", Context.MODE_PRIVATE)
        val lat = p.getString("lat", null)?.toDoubleOrNull() ?: return null
        val lon = p.getString("lon", null)?.toDoubleOrNull() ?: return null
        return StationOrbit.load(c)?.let { SpaceStation(it, lat, lon) }
    }

    /** Starts the twice-daily orbit update. */
    fun startUpdates(c: Context) {
        val work = PeriodicWorkRequest.Builder(OrbitWorker::class.java, 12, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(c).enqueueUniquePeriodicWork("orbit", ExistingPeriodicWorkPolicy.KEEP, work)
    }

    fun scheduleAsync(c: Context, done: () -> Unit = {}) {
        val app = c.applicationContext
        worker.execute {
            try { schedule(app) } finally { done() }
        }
    }

    private fun nextPass(c: Context, m: AlertMode, now: Long): Pass? {
        if (m == AlertMode.OFF) return null
        val last = prefs(c).getLong("notified", 0)
        return station(c)?.passes(now + 60_000, now + 10 * DAY)
            ?.firstOrNull { (m == AlertMode.ALL || it.visible != null) && it.start - last > 20 * 60_000 }
    }

    @Synchronized
    fun schedule(c: Context) {
        val now = System.currentTimeMillis()
        val intent = pending(c, 1, false)
        val alarms = c.getSystemService(AlarmManager::class.java)
        val pass = nextPass(c, mode(c), now)
        if (pass == null) {
            alarms.cancel(intent)
            return
        }
        setAlarm(alarms, maxOf(pass.start - LEAD, now + 1000), intent)
        Log.i(TAG, "Next space station alert ${Date(pass.start - LEAD)}")
    }

    /** Shows an example alert in ten seconds, through the same alarm as real ones. */
    fun test(c: Context) =
        setAlarm(c.getSystemService(AlarmManager::class.java), System.currentTimeMillis() + 10_000, pending(c, 2, true))

    @SuppressLint("MissingPermission")
    private fun setAlarm(alarms: AlarmManager, at: Long, intent: PendingIntent) {
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        }
    }

    private fun pending(c: Context, code: Int, test: Boolean) = PendingIntent.getBroadcast(
        c, code, Intent(c, AlarmReceiver::class.java).putExtra("test", test),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    @Synchronized
    fun onAlarm(c: Context, test: Boolean) {
        val now = System.currentTimeMillis()
        if (test) {
            val pass = station(c)?.passes(now, now + 10 * DAY)?.firstOrNull()
            if (pass != null) notify(c, pass, now, true)
            return
        }
        val pass = nextPass(c, mode(c), now)
        // An updated orbit can move the pass; if it is not due yet, just set the alarm again.
        if (pass != null && pass.start - now < LEAD + 2 * 60_000) {
            notify(c, pass, now, false)
            prefs(c).edit().putLong("notified", pass.start).commit()
        }
        schedule(c)
    }

    private fun notify(c: Context, pass: Pass, now: Long, test: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                c, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = NotificationManagerCompat.from(c)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, c.getString(R.string.station_channel), NotificationManager.IMPORTANCE_HIGH)
        )
        val minutes = ((pass.start - now + 30_000) / 60_000).toInt()
        val title = when {
            test -> c.getString(R.string.station_test_title)
            minutes <= 0 -> c.getString(R.string.station_now)
            else -> c.resources.getQuantityString(R.plurals.station_soon, minutes, minutes)
        }
        val text = describe(c, pass)
        val open = PendingIntent.getActivity(
            c, 3,
            Intent(c, MainActivity::class.java).putExtra(EXTRA_STATION, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_station)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setTimeoutAfter(if (test) 10 * 60_000 else pass.end - now)
            .build()
        manager.notify(if (test) 2 else 1, n)
        Log.i(TAG, "Space station alert shown, test $test")
    }

    /** For example: "Rises 7:42 PM in the SW, highest 54° in the SE at 7:47 PM. Visible…" */
    fun describe(c: Context, p: Pass): String {
        val time = DateFormat.getTimeFormat(c)
        val points = c.resources.getStringArray(R.array.compass_points)
        fun point(d: AzEl) = points[SkyMath.compassPoint(d.az)]
        val sight = p.visible?.let {
            c.getString(R.string.station_visible, time.format(Date(it.first)), time.format(Date(it.last)))
        } ?: c.getString(R.string.station_not_visible)
        return c.getString(
            R.string.station_pass, time.format(Date(p.start)), point(p.startDir),
            Math.round(p.peakDir.el).toInt(), point(p.peakDir), time.format(Date(p.peak))
        ) + " " + sight
    }
}

/** Shows an alert, and sets alarms again after a restart or an app update clears them. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val result = goAsync()
        Thread {
            try {
                if (intent.action == null) StationAlerts.onAlarm(app, intent.getBooleanExtra("test", false))
                else StationAlerts.schedule(app)
            } catch (e: Exception) {
                Log.e(StationAlerts.TAG, "Space station alert failed", e)
            } finally {
                result.finish()
            }
        }.start()
    }
}

class OrbitWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val ok = StationOrbit.refresh(applicationContext)
        StationAlerts.schedule(applicationContext)
        return if (ok) Result.success() else Result.retry()
    }
}
