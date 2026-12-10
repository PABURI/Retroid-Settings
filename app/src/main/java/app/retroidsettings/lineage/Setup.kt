package app.retroidsettings.lineage

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings

/**
 * First connection in a few taps. The app can't flip developer switches itself before it has root, so
 * each step opens the right Settings screen with the switch highlighted, watches for it to change and
 * then posts a notification that leads to the next step. Pairing ends with the 6-digit code typed
 * into the notification; everything after that is automatic.
 */
object Setup {
    enum class Step { DEV, WIRELESS, PAIR, ROOT, DONE }

    private const val KEY_BUILD = "build_number"
    private const val KEY_WIRELESS = "toggle_adb_wireless"
    private const val KEY_ROOT = "enable_adb_root"

    fun step(ctx: Context): Step {
        val cr = ctx.contentResolver
        return when {
            RootShell.isRoot -> Step.DONE
            !devOptionsOn(ctx) -> Step.DEV
            Settings.Global.getInt(cr, "adb_wifi_enabled", 0) != 1 -> Step.WIRELESS
            RootShell.rootDenied -> Step.ROOT
            else -> Step.PAIR
        }
    }

    /**
     * Android hides "developer options on" from apps here (it reads 0), so it also counts as on when
     * USB or wireless debugging is on (both live in developer options) or the user went through step 1.
     */
    private fun devOptionsOn(ctx: Context): Boolean {
        val cr = ctx.contentResolver
        return Settings.Global.getInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1 ||
            Settings.Global.getInt(cr, Settings.Global.ADB_ENABLED, 0) == 1 ||
            Settings.Global.getInt(cr, "adb_wifi_enabled", 0) == 1 ||
            Prefs(ctx).setupDevDone
    }

    /** Step 1 is done (or was already): show step 2. */
    fun skipDev(ctx: Context) { Prefs(ctx).setupDevDone = true }

    /** True when the user has to do something: never connected, approval lost, or a switch is off. */
    fun needed(ctx: Context, prefs: Prefs): Boolean {
        val s = step(ctx)
        if (s == Step.DONE) return false
        if (!prefs.pairedOnce || RootShell.needsPairing || s == Step.ROOT || s == Step.DEV) return true
        // Wireless debugging off: the app turns it back on by itself once it holds WRITE_SECURE_SETTINGS.
        return s == Step.WIRELESS &&
            ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED
    }

    /** Opens the screen for [step] and follows the user through the remaining steps. */
    fun open(ctx: Context, step: Step) {
        val app = ctx.applicationContext
        when (step) {
            Step.DEV -> {
                // Can't be detected, so the guide moves on to step 2 when the user comes back.
                skipDev(app)
                app.startActivity(settings(Settings.ACTION_DEVICE_INFO_SETTINGS, KEY_BUILD))
            }
            Step.WIRELESS -> app.startActivity(settings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, KEY_WIRELESS))
            Step.ROOT -> app.startActivity(settings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, KEY_ROOT))
            Step.PAIR -> {
                PairReceiver.showPairPrompt(app, lost = Prefs(app).pairedOnce && RootShell.needsPairing)
                openWirelessDebugging(app)
            }
            Step.DONE -> return
        }
        watch(app)
    }

    /**
     * The Wireless debugging page itself, one screen closer to "Pair device with pairing code". Settings
     * opens it for a long press on its quick settings tile; falls back to Developer options.
     */
    fun openWirelessDebugging(ctx: Context) {
        val s = "com.android.settings"
        val page = Intent("android.service.quicksettings.action.QS_TILE_PREFERENCES")
            .setComponent(ComponentName(s, "$s.qstile.QSTileLongPressGatewayActivity"))
            .putExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName(s, "$s.development.qstile.AdbWirelessDebuggingDevelopmentTile"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { ctx.startActivity(page) } catch (_: Exception) {
            try { ctx.startActivity(settings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, KEY_WIRELESS)) } catch (_: Exception) {}
        }
    }

    /** A Settings screen scrolled to [key], with the switch highlighted. */
    fun settings(action: String, key: String): Intent =
        Intent(action).putExtra(":settings:fragment_args_key", key).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    @Volatile private var watching = false

    private fun watch(ctx: Context) {
        if (watching) return
        watching = true
        Thread {
            try {
                var last = step(ctx)
                val end = SystemClock.elapsedRealtime() + 15 * 60_000L
                var n = 0
                while (SystemClock.elapsedRealtime() < end) {
                    Thread.sleep(1500); n++
                    // Switches are on: keep trying to connect (the screen does this itself while it's open).
                    // Pairing comes from the notification; after it needsPairing is false again.
                    if (last >= Step.PAIR && !RootShell.needsPairing && !MainActivity.visible && n % 3 == 0) RootShell.ensure(ctx)
                    val s = step(ctx)
                    if (s != last) {
                        when (s) {
                            Step.PAIR -> if (last < Step.PAIR) PairReceiver.showPairPrompt(ctx)
                            Step.ROOT -> notify(ctx, R.string.setup_n_root, settings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, KEY_ROOT))
                            Step.DONE -> {
                                if (MainActivity.visible) cancel(ctx)
                                else notify(ctx, R.string.setup_n_done, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                ControlService.start(ctx, setup = true)
                            }
                            Step.DEV, Step.WIRELESS -> {}
                        }
                        last = s
                    }
                    if (s == Step.DONE) break
                }
            } catch (_: Exception) {
            } finally { watching = false }
        }.start()
    }

    private fun notify(ctx: Context, text: Int, target: Intent) {
        val pi = PendingIntent.getActivity(ctx, 3, target, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val msg = tr(text)
        val n = Notification.Builder(ctx, App.CH_PAIR)
            .setSmallIcon(R.drawable.ic_stat_fan)
            .setContentTitle(tr(R.string.setup_title))
            .setContentText(msg)
            .setStyle(Notification.BigTextStyle().bigText(msg))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(PairReceiver.NOTIF_PAIR, n)
    }

    private fun cancel(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).cancel(PairReceiver.NOTIF_PAIR)
}
