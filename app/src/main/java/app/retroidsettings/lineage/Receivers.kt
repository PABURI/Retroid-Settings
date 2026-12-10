package app.retroidsettings.lineage

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Prefs(context).startOnBoot) {
            try { ControlService.start(context, setup = true) } catch (_: Exception) {}
        }
    }
}

/**
 * Receives a pairing code either from the notification's inline reply, or from
 *   adb shell am broadcast -a app.retroidsettings.lineage.PAIR -n app.retroidsettings.lineage/.PairReceiver --es code 123456 --ei port 37000
 */
class PairReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_OPEN) { Setup.openWirelessDebugging(context); return }
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE)?.toString()
            ?: intent.getStringExtra("code") ?: return
        val port = intent.getIntExtra("port", 0)
        val pending = goAsync()
        Thread {
            val result = RootShell.pair(context.applicationContext, port, code)
            Status.note = result
            val paired = result.startsWith(tr(R.string.rs_paired))
            // Android may refuse a service start from the background: then tapping the notification
            // opens the app, which finishes connecting.
            val started = paired && ControlService.start(context.applicationContext, setup = true)
            showResult(context, result, finishInApp = paired && !started)
            pending.finish()
        }.start()
    }

    companion object {
        const val KEY_CODE = "code"
        const val ACTION_OPEN = "app.retroidsettings.lineage.PAIR_OPEN"
        const val NOTIF_PAIR = 2

        /**
         * Shows a notification with an inline reply box for the 6-digit code. [lost]: the app was paired
         * before and the approval was revoked, so it says so. Tapping it opens Wireless debugging.
         */
        fun showPairPrompt(ctx: Context, lost: Boolean = false) {
            val reply = RemoteInput.Builder(KEY_CODE).setLabel(tr(R.string.pair_notif_label)).build()
            val pi = PendingIntent.getBroadcast(
                ctx, 0, Intent(ctx, PairReceiver::class.java).setAction("app.retroidsettings.lineage.PAIR"),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val open = PendingIntent.getBroadcast(
                ctx, 1, Intent(ctx, PairReceiver::class.java).setAction(ACTION_OPEN),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val action = Notification.Action.Builder(null, tr(R.string.pair_notif_action), pi).addRemoteInput(reply).build()
            val text = tr(if (lost) R.string.pair_notif_lost else R.string.pair_notif_text)
            val n = Notification.Builder(ctx, App.CH_PAIR)
                .setSmallIcon(R.drawable.ic_stat_fan)
                .setContentTitle(tr(R.string.pair_notif_title))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .addAction(action)
                .addAction(Notification.Action.Builder(null, tr(R.string.pair_notif_open), open).build())
                .setAutoCancel(false)
                .build()
            ctx.getSystemService(NotificationManager::class.java).notify(NOTIF_PAIR, n)
        }

        fun showResult(ctx: Context, text: String, finishInApp: Boolean = false) {
            val app = PendingIntent.getActivity(ctx, 2, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val n = Notification.Builder(ctx, App.CH_PAIR)
                .setSmallIcon(R.drawable.ic_stat_fan)
                .setContentTitle(tr(R.string.pair_notif_title))
                .setContentText(when {
                    finishInApp -> tr(R.string.pair_notif_finish)
                    text.startsWith(tr(R.string.rs_paired)) -> tr(R.string.rs_paired)
                    else -> tr(R.string.pair_notif_failed)
                })
                .setContentIntent(app)
                .setAutoCancel(true)
                .build()
            ctx.getSystemService(NotificationManager::class.java).notify(NOTIF_PAIR, n)
        }
    }
}
