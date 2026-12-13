package com.opensmsorganizer.app.telephony

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.opensmsorganizer.app.SiftSmsApplication
import com.opensmsorganizer.app.data.BatterySaverPolicy
import com.opensmsorganizer.app.data.SmsCategory
import com.opensmsorganizer.app.engine.SmsIntelligenceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Mandatory BroadcastReceiver for Telephony.SMS_DELIVER when OpenSMS Organizer is the Default SMS App.
 * Persists incoming multipart SMS to the system Telephony provider, classifies on-device,
 * and shows smart notifications (including one-tap Copy OTP).
 */
class SmsDeliverReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        val pendingResult = goAsync()
        val subId = intent.getIntExtra("subscription", -1)

        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Reassemble multi-part SMS PDUs grouped by originating sender
                val grouped = messages.groupBy { it.displayOriginatingAddress ?: "Unknown" }
                val app = context.applicationContext as SiftSmsApplication
                val repo = app.repository
                val rules = repo.getEnabledRules()
                val config = app.cleanupPreferences.getConfig()
                val throttleNonUrgent = BatterySaverPolicy.shouldThrottleNonUrgent(
                    context = context,
                    batterySaverEnabled = config.batterySaverMode
                )

                for ((address, parts) in grouped) {
                    val fullBody = parts.joinToString(separator = "") { it.displayMessageBody.orEmpty() }
                    val timestamp = parts.first().timestampMillis.takeIf { it > 0L }
                        ?: System.currentTimeMillis()

                    // 1. Insert into Android's system SMS ContentProvider (required for default SMS apps)
                    val values = ContentValues().apply {
                        put(Telephony.Sms.ADDRESS, address)
                        put(Telephony.Sms.BODY, fullBody)
                        put(Telephony.Sms.DATE, timestamp)
                        put(Telephony.Sms.READ, 0)
                        put(Telephony.Sms.SEEN, 0)
                        put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
                        if (subId != -1) {
                            put(Telephony.Sms.SUBSCRIPTION_ID, subId)
                        }
                    }

                    val insertedUri = context.contentResolver.insert(
                        Telephony.Sms.Inbox.CONTENT_URI,
                        values
                    )
                    val smsId = insertedUri?.lastPathSegment?.toLongOrNull() ?: timestamp

                    // 2. Run on-device intelligence (skip heavy historical profile scan during low-battery throttling)
                    val contactName = repo.resolveContactName(address)
                    val interaction = if (throttleNonUrgent) null else repo.buildSingleSenderInteractionProfile(address)
                    val parsed = SmsIntelligenceEngine.analyze(
                        smsId = smsId,
                        address = address,
                        senderName = contactName,
                        body = fullBody,
                        timestamp = timestamp,
                        customRules = rules,
                        isSavedContact = !contactName.isNullOrBlank(),
                        interactionProfile = interaction,
                        mlClassifier = app.mlClassifier
                    )

                    // 3. Persist extracted metadata in Room
                    repo.saveParsedMetadata(parsed)

                    // 4. Respect blocked/muted threads, spam, and low-battery deferral for non-urgent Promotions
                    val threadMeta = repo.getThreadMeta(address)
                    val isBlocked = threadMeta?.blocked == true
                    val isMuted = threadMeta?.muted == true
                    val hasVerifiedFinancialEvent = parsed.otp != null ||
                        parsed.metaEntity.txnAmount != null ||
                        parsed.metaEntity.txnBalance != null
                    val effectiveCategory = if (hasVerifiedFinancialEvent && !isBlocked && parsed.category != SmsCategory.SPAM) {
                        SmsCategory.TRANSACTIONS
                    } else {
                        threadMeta?.categoryOverride ?: parsed.category
                    }
                    val deferNotificationForBattery = throttleNonUrgent &&
                        parsed.otp == null &&
                        BatterySaverPolicy.isNonUrgentCategory(effectiveCategory)

                    if (!isBlocked && (!isMuted || parsed.otp != null) && effectiveCategory != SmsCategory.SPAM && !deferNotificationForBattery) {
                        SmsNotificationManager.showIncomingSmsNotification(
                            context = context,
                            smsId = smsId,
                            address = address,
                            displayName = parsed.senderName,
                            body = fullBody,
                            category = effectiveCategory,
                            otpCode = parsed.otp?.code,
                            meta = parsed.metaEntity,
                            subscriptionId = subId,
                            hideSensitiveOnLockScreen = config.hideSensitiveOnLockScreen
                        )
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
