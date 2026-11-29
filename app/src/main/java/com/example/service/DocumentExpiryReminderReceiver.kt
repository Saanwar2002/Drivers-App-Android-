package com.example.service

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.data.model.DocumentIssueKind
import com.example.data.model.DriverProfile
import com.example.data.model.REQUIRED_DRIVER_DOCUMENTS
import com.example.data.model.evaluateDocumentCompliance
import com.example.data.model.parseDocumentExpiryMillis
import com.example.data.repository.DriverPreferencesStore
import java.util.Calendar

class DocumentExpiryReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val docType = intent.getStringExtra(EXTRA_DOC_TYPE) ?: return
        val docLabel = intent.getStringExtra(EXTRA_DOC_LABEL) ?: "Driver Document"
        val daysBefore = intent.getIntExtra(EXTRA_DAYS_BEFORE, 7)
        val expiryDate = intent.getStringExtra(EXTRA_EXPIRY_DATE)

        DocumentExpiryReminderScheduler.ensureChannel(context)

        val title = when {
            daysBefore <= 0 -> "$docLabel Expires Today"
            daysBefore == 1 -> "$docLabel Expires Tomorrow"
            else -> "$docLabel Expires in $daysBefore Days"
        }
        val dateSuffix = expiryDate?.takeIf { it.isNotBlank() }?.let { " (exp. $it)" } ?: ""
        val body = "Upload a renewed $docLabel$dateSuffix in Documents & Compliance to avoid any dispatch interruption."

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_DOCUMENTS, true)
        }
        val notifId = ("doc_exp_${docType}_$daysBefore".hashCode() and 0x7FFFFFFF)
        val pi = PendingIntent.getActivity(
            context,
            notifId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_COMPLIANCE_ALERTS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { mgr.notify(notifId, notification) }
            .onFailure { Log.w(TAG, "Unable to show document expiry reminder", it) }
    }

    companion object {
        private const val TAG = "DocExpiryReminder"
        const val CHANNEL_COMPLIANCE_ALERTS = "driver_compliance_reminders"
        const val EXTRA_OPEN_DOCUMENTS = "extra_open_documents"
        const val EXTRA_DOC_TYPE = "extra_doc_type"
        const val EXTRA_DOC_LABEL = "extra_doc_label"
        const val EXTRA_DAYS_BEFORE = "extra_days_before"
        const val EXTRA_EXPIRY_DATE = "extra_expiry_date"
    }
}

object DocumentExpiryReminderScheduler {

    private const val TAG = "DocExpiryScheduler"
    private const val DAY_MS = 24L * 3600L * 1000L
    private val MILESTONE_DAYS = listOf(28, 14, 7, 1, 0)

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            DocumentExpiryReminderReceiver.CHANNEL_COMPLIANCE_ALERTS,
            "Document & Compliance Reminders",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Reminders when UK PHV driving documents are expiring, rejected, or missing."
        }
        mgr.createNotificationChannel(channel)
    }

    /**
     * Schedules Play-Policy compliant inexact local alarms (no SCHEDULE_EXACT_ALARM required)
     * at 28, 14, 7, 1, and 0 days before each required document's expiry date (at 09:00 local time).
     */
    fun syncExpiryReminders(context: Context, profile: DriverProfile) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        ensureChannel(context)
        val byType = profile.verificationDocs.associateBy { it.type }
        val nowMs = System.currentTimeMillis()

        for ((typeKey, label) in REQUIRED_DRIVER_DOCUMENTS) {
            val doc = byType[typeKey]
            val expiryMs = parseDocumentExpiryMillis(doc?.expiryDate)
            for (daysBefore in MILESTONE_DAYS) {
                val reqCode = ("doc_alarm_${typeKey}_$daysBefore".hashCode() and 0x7FFFFFFF)
                val intent = Intent(context, DocumentExpiryReminderReceiver::class.java).apply {
                    putExtra(DocumentExpiryReminderReceiver.EXTRA_DOC_TYPE, typeKey)
                    putExtra(DocumentExpiryReminderReceiver.EXTRA_DOC_LABEL, label)
                    putExtra(DocumentExpiryReminderReceiver.EXTRA_DAYS_BEFORE, daysBefore)
                    putExtra(DocumentExpiryReminderReceiver.EXTRA_EXPIRY_DATE, doc?.expiryDate ?: "")
                }
                val pending = PendingIntent.getBroadcast(
                    context,
                    reqCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                if (expiryMs == null) {
                    alarmManager.cancel(pending)
                    continue
                }
                val triggerAtMs = Calendar.getInstance().apply {
                    timeInMillis = expiryMs
                    add(Calendar.DAY_OF_YEAR, -daysBefore)
                    set(Calendar.HOUR_OF_DAY, 9)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis

                if (triggerAtMs <= nowMs + 60_000L) {
                    alarmManager.cancel(pending)
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pending)
                    } else {
                        alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pending)
                    }
                }
            }
        }
    }

    /**
     * Posts a local compliance reminder notification at most once every 24 hours
     * if any required document is expired, rejected, missing, or expiring within 7 days.
     */
    suspend fun maybePostDailyComplianceNotification(
        context: Context,
        prefsStore: DriverPreferencesStore,
        profile: DriverProfile
    ) {
        val summary = profile.evaluateDocumentCompliance()
        val urgentItems = summary.items.filter {
            it.kind == DocumentIssueKind.EXPIRED ||
                it.kind == DocumentIssueKind.REJECTED ||
                it.kind == DocumentIssueKind.MISSING ||
                (it.kind == DocumentIssueKind.EXPIRING_SOON && (it.daysRemaining ?: 99) <= 7)
        }
        if (urgentItems.isEmpty()) return

        val nowMs = System.currentTimeMillis()
        val lastNotifiedMs = prefsStore.getLastDocReminderNotifiedAtMs()
        if (lastNotifiedMs > 0L && (nowMs - lastNotifiedMs) < DAY_MS) return

        ensureChannel(context)
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(DocumentExpiryReminderReceiver.EXTRA_OPEN_DOCUMENTS, true)
        }
        val notifId = 0x444F4353 // "DOCS"
        val pi = PendingIntent.getActivity(
            context,
            notifId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, DocumentExpiryReminderReceiver.CHANNEL_COMPLIANCE_ALERTS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(summary.primaryHeadline)
            .setContentText(summary.detailSummary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary.detailSummary))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            mgr.notify(notifId, notification)
            prefsStore.setLastDocReminderNotifiedAtMs(nowMs)
        }.onFailure {
            Log.w(TAG, "Unable to post daily document compliance notification", it)
        }
    }
}
