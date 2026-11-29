package com.example.sol.core

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.ContactsContract
import com.example.R
import com.example.sol.SolApp
import org.json.JSONArray
import org.json.JSONObject

/** Thin wrappers over system apps: Sol delegates alarms/timers/calls/SMS instead of re-implementing them. */
class Phone(private val context: Context) {

    data class Contact(val name: String, val number: String)

    private fun launch(intent: Intent): Boolean = runCatching {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess

    fun setTimer(seconds: Int): Boolean = launch(
        Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "Sol")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
    )

    fun setAlarm(hour: Int, minute: Int): Boolean = launch(
        Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "Sol")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
    )

    /** Direct call when CALL_PHONE is granted, otherwise opens the dialer with the number filled in. */
    fun call(number: String, direct: Boolean): Boolean =
        launch(Intent(if (direct) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:$number")))

    /** Opens the messaging app with recipient and text filled in; the user taps send (no SEND_SMS needed). */
    fun sms(number: String, body: String): Boolean =
        launch(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).putExtra("sms_body", body))

    fun batteryPercent(): Pair<Int, Boolean> {
        val bm = context.getSystemService(BatteryManager::class.java)
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) to bm.isCharging
    }

    /** Best contact for a spoken name: exact > starts-with > contains. Requires READ_CONTACTS. */
    fun findContact(spoken: String): Contact? {
        val query = PersianText.normalize(spoken)
        val all = ArrayList<Contact>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                val number = c.getString(1) ?: continue
                all += Contact(PersianText.normalize(name), number)
            }
        }
        return all.firstOrNull { it.name == query }
            ?: all.firstOrNull { it.name.startsWith(query) }
            ?: all.firstOrNull { it.name.contains(query) }
            ?: all.firstOrNull { query.contains(it.name) && it.name.length >= 2 }
    }
}

/**
 * Own reminders (the clock app has no "remind me with text" intent): AlarmManager + notification,
 * persisted in prefs and restored after reboot.
 */
class Reminders(private val context: Context, private val prefs: Prefs) {
    private val am = context.getSystemService(AlarmManager::class.java)

    val canBeExact: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()

    fun add(atMillis: Long, text: String) {
        val id = (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
        val list = JSONArray(prefs.remindersJson)
        list.put(JSONObject().put("id", id).put("at", atMillis).put("text", text))
        prefs.remindersJson = list.toString()
        schedule(id, atMillis, text)
    }

    fun restoreAll() {
        val now = System.currentTimeMillis()
        val list = JSONArray(prefs.remindersJson)
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            schedule(o.getInt("id"), maxOf(o.getLong("at"), now + 5_000), o.getString("text"))
        }
    }

    fun remove(id: Int) {
        val src = JSONArray(prefs.remindersJson)
        val out = JSONArray()
        for (i in 0 until src.length()) src.getJSONObject(i).takeIf { it.getInt("id") != id }?.let { out.put(it) }
        prefs.remindersJson = out.toString()
    }

    private fun schedule(id: Int, at: Long, text: String) {
        val pi = PendingIntent.getBroadcast(
            context, id,
            Intent(context, ReminderReceiver::class.java).putExtra("id", id).putExtra("text", text),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (canBeExact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
    }

    companion object {
        const val CHANNEL = "sol_reminders"

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "یادآورهای Sol", NotificationManager.IMPORTANCE_HIGH),
                )
            }
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra("id", 0)
        val text = intent.getStringExtra("text") ?: "یادآوری"
        Reminders.ensureChannel(context)
        val open = PendingIntent.getActivity(
            context, 0,
            context.packageManager.getLaunchIntentForPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = android.app.Notification.Builder(context, Reminders.CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("یادآوری Sol")
            .setContentText(text)
            .setStyle(android.app.Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { context.getSystemService(NotificationManager::class.java).notify(id, n) }
        (context.applicationContext as SolApp).graph.reminders.remove(id)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            (context.applicationContext as SolApp).graph.reminders.restoreAll()
        }
    }
}
