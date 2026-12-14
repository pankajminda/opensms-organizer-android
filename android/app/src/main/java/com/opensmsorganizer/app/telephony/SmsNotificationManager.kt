package com.opensmsorganizer.app.telephony

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony
import android.widget.RemoteViews
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.opensmsorganizer.app.MainActivity
import com.opensmsorganizer.app.R
import com.opensmsorganizer.app.SiftSmsApplication
import com.opensmsorganizer.app.data.ParsedSmsMetaEntity
import com.opensmsorganizer.app.data.ReminderType
import com.opensmsorganizer.app.data.SmsCategory
import com.opensmsorganizer.app.data.SmsRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

object SmsNotificationManager {

    const val CHANNEL_PERSONAL = "sift_personal"
    const val CHANNEL_TRANSACTIONS = "sift_transactions_otp"
    const val CHANNEL_PROMOTIONS = "sift_promotions"
    const val CHANNEL_REMINDERS = "sift_reminders"
    private const val GROUP_KEY_SMS = "com.opensmsorganizer.app.SMS_NOTIFICATIONS"
    private const val SUMMARY_NOTIFICATION_ID = 900_001

    internal fun shouldApplyLockScreenPrivacy(
        hideSensitiveOnLockScreen: Boolean,
        category: SmsCategory,
        hasOtp: Boolean,
        hasFinancialData: Boolean
    ): Boolean {
        if (!hideSensitiveOnLockScreen) return false
        return hasOtp || hasFinancialData || category == SmsCategory.TRANSACTIONS
    }

    private val indianFormat = object : ThreadLocal<NumberFormat>() {
        override fun initialValue(): NumberFormat =
            NumberFormat.getNumberInstance(Locale("en", "IN")).apply {
                maximumFractionDigits = 2
                minimumFractionDigits = 0
            }
    }

    fun createNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val channels = listOf(
            NotificationChannel(
                CHANNEL_PERSONAL,
                "Personal Messages",
                NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "SMS from personal contacts and family" },
            NotificationChannel(
                CHANNEL_TRANSACTIONS,
                "Transactions & OTPs",
                NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "Bank alerts, UPI updates, and one-time passwords" },
            NotificationChannel(
                CHANNEL_PROMOTIONS,
                "Promotions & Offers",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Quiet notifications for promotional offers" },
            NotificationChannel(
                CHANNEL_REMINDERS,
                "Bill & Travel Reminders",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = "Upcoming bills, flights, trains, and deliveries" }
        )
        nm.createNotificationChannels(channels)
    }

    fun showIncomingSmsNotification(
        context: Context,
        smsId: Long,
        address: String,
        displayName: String,
        body: String,
        category: SmsCategory,
        otpCode: String?,
        meta: ParsedSmsMetaEntity? = null,
        subscriptionId: Int = -1,
        hideSensitiveOnLockScreen: Boolean = false
    ) {
        if (category == SmsCategory.SPAM) return

        val notifId = smsId.toInt()
        val openIntent = PendingIntent.getActivity(
            context,
            notifId,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_address", address)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = when {
            // 1. OTP Notification: Large code + "OTP from <sender>" + inline Copy & Delete buttons
            !otpCode.isNullOrBlank() -> buildOtpNotification(
                context = context,
                notifId = notifId,
                smsId = smsId,
                address = address,
                displayName = displayName,
                body = body,
                otpCode = otpCode,
                openIntent = openIntent
            )

            // 2. Bank / Card / UPI / Wallet Transaction or Balance Notification
            meta != null && (meta.txnAmount != null || meta.txnBalance != null) -> buildTransactionNotification(
                context = context,
                notifId = notifId,
                smsId = smsId,
                address = address,
                displayName = displayName,
                body = body,
                meta = meta,
                openIntent = openIntent
            )

            // 3. Reminder Notification (Bill Due, Flight, Train, Delivery / Return Pickup)
            meta != null && meta.reminderType != null -> buildReminderNotification(
                context = context,
                notifId = notifId,
                smsId = smsId,
                address = address,
                displayName = displayName,
                body = body,
                meta = meta,
                openIntent = openIntent
            )

            // 4. Genuine Offer / Deal Notification (only when an actual offer discount or coupon code was extracted)
            meta != null && (!meta.offerDiscount.isNullOrBlank() || !meta.offerCode.isNullOrBlank()) -> buildOfferNotification(
                context = context,
                notifId = notifId,
                smsId = smsId,
                address = address,
                displayName = displayName,
                body = body,
                meta = meta,
                openIntent = openIntent
            )

            // 5. General Promotional Notification (avoids false "OFFER" badge when no offer was detected)
            category == SmsCategory.PROMOTIONS -> buildGenericNotification(
                context = context,
                notifId = notifId,
                smsId = smsId,
                displayName = displayName,
                body = body,
                channelId = CHANNEL_PROMOTIONS,
                priority = NotificationCompat.PRIORITY_LOW,
                openIntent = openIntent
            )

            // 5. Personal Chat Notification with MessagingStyle + Inline Direct Reply
            category == SmsCategory.PERSONAL -> buildPersonalNotification(
                context = context,
                notifId = notifId,
                smsId = smsId,
                address = address,
                displayName = displayName,
                body = body,
                subscriptionId = subscriptionId,
                openIntent = openIntent
            )

            // 6. Standard Service / Transactional Notice Fallback
            else -> buildGenericNotification(
                context = context,
                notifId = notifId,
                smsId = smsId,
                displayName = displayName,
                body = body,
                channelId = CHANNEL_TRANSACTIONS,
                priority = NotificationCompat.PRIORITY_DEFAULT,
                openIntent = openIntent
            )
        }

        val hasFinancial = meta != null && (meta.txnAmount != null || meta.txnBalance != null || meta.reminderAmount != null)
        if (shouldApplyLockScreenPrivacy(
                hideSensitiveOnLockScreen = hideSensitiveOnLockScreen,
                category = category,
                hasOtp = !otpCode.isNullOrBlank(),
                hasFinancialData = hasFinancial
            )
        ) {
            val channelId = when {
                !otpCode.isNullOrBlank() || hasFinancial || category == SmsCategory.TRANSACTIONS -> CHANNEL_TRANSACTIONS
                meta?.reminderType != null -> CHANNEL_REMINDERS
                else -> CHANNEL_PERSONAL
            }
            val publicVersion = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_stat_sms)
            .setColor(0xFF1A73E8.toInt())
                .setContentTitle("OpenSMS Organizer")
                .setContentText("Sensitive message hidden · Unlock to view")
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .build()
            builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
        }

        try {
            val nm = NotificationManagerCompat.from(context)
            nm.notify(notifId, builder.build())
            postGroupSummary(context, nm)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS permission not yet granted on Android 13+
        }
    }

    /**
     * Posts a proactive reminder notification ahead of a bill due date, flight, train, or delivery.
     */
    fun showUpcomingReminderAlert(
        context: Context,
        msg: SmsRecord,
        hideSensitiveOnLockScreen: Boolean = false
    ) {
        val remType = msg.meta.reminderType ?: return
        val notifId = (700_000 + (msg.id % 100_000L)).toInt()
        val openIntent = PendingIntent.getActivity(
            context,
            notifId,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_address", msg.address)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val currency = msg.meta.txnCurrency ?: "₹"
        val title = when (remType) {
            ReminderType.BILL -> {
                val amtPart = msg.meta.reminderAmount?.let { " · $currency${formatAmount(it)}" }.orEmpty()
                "Upcoming Bill$amtPart"
            }
            ReminderType.FLIGHT -> "Upcoming ${msg.meta.reminderTitle ?: "Flight"}"
            ReminderType.TRAIN -> "Upcoming ${msg.meta.reminderTitle ?: "Train"}"
            ReminderType.DELIVERY -> msg.meta.reminderTitle ?: "Delivery Today"
            ReminderType.APPOINTMENT -> msg.meta.reminderTitle ?: "Upcoming Appointment"
        }
        val subtitle = buildString {
            append(msg.meta.reminderTitle ?: msg.senderName)
            msg.meta.reminderDueDate?.takeIf { it.isNotBlank() }?.let {
                append(" · ")
                append(it)
            }
            msg.meta.reminderRefCode?.takeIf { it.isNotBlank() }?.let {
                append(" · ")
                append(it)
            }
        }

        val markDoneIntent = createActionIntent(
            context, notifId + 4000, NotificationActionReceiver.ACTION_COMPLETE_REMINDER, notifId, msg.id
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_REMINDERS)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setColor(0xFF1A73E8.toInt())
            .setContentTitle(title)
            .setContentText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(subtitle))
            .addAction(0, "Mark Done", markDoneIntent)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY_SMS)
            .setContentIntent(openIntent)

        if (hideSensitiveOnLockScreen && remType == ReminderType.BILL && msg.meta.reminderAmount != null) {
            val publicVersion = NotificationCompat.Builder(context, CHANNEL_REMINDERS)
                .setSmallIcon(R.drawable.ic_stat_sms)
            .setColor(0xFF1A73E8.toInt())
                .setContentTitle("Upcoming bill reminder")
                .setContentText("Unlock to view bill details")
                .build()
            builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
        }

        try {
            val nm = NotificationManagerCompat.from(context)
            nm.notify(notifId, builder.build())
            postGroupSummary(context, nm)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS permission not yet granted
        }
    }

    private fun postGroupSummary(context: Context, nm: NotificationManagerCompat) {
        val openInbox = PendingIntent.getActivity(
            context,
            SUMMARY_NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val summary = NotificationCompat.Builder(context, CHANNEL_PERSONAL)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setColor(0xFF1A73E8.toInt())
            .setContentTitle("OpenSMS Organizer")
            .setContentText("New messages")
            .setStyle(
                NotificationCompat.InboxStyle()
                    .setSummaryText("OpenSMS Organizer")
            )
            .setGroup(GROUP_KEY_SMS)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setAutoCancel(true)
            .setContentIntent(openInbox)
            .build()
        nm.notify(SUMMARY_NOTIFICATION_ID, summary)
    }

    private fun buildOtpNotification(
        context: Context,
        notifId: Int,
        smsId: Long,
        address: String,
        displayName: String,
        body: String,
        otpCode: String,
        openIntent: PendingIntent
    ): NotificationCompat.Builder {
        val senderLabel = if (displayName.equals(address, ignoreCase = true) || address.any { it.isLetter() }) {
            "OTP from $address"
        } else {
            "OTP from $displayName"
        }

        val copyIntent = createActionIntent(
            context = context,
            requestCode = notifId + 1000,
            action = NotificationActionReceiver.ACTION_COPY_CODE,
            notifId = notifId,
            smsId = smsId
        ) {
            putExtra(NotificationActionReceiver.EXTRA_CODE, otpCode)
            putExtra(NotificationActionReceiver.EXTRA_CODE_LABEL, "OTP")
        }

        val deleteIntent = createActionIntent(
            context = context,
            requestCode = notifId + 2000,
            action = NotificationActionReceiver.ACTION_DELETE_SMS,
            notifId = notifId,
            smsId = smsId
        )

        val collapsed = RemoteViews(context.packageName, R.layout.notification_otp_collapsed).apply {
            setTextViewText(R.id.notif_otp_code, otpCode)
            setTextViewText(R.id.notif_otp_sender, senderLabel)
            setOnClickPendingIntent(R.id.notif_btn_copy, copyIntent)
            setOnClickPendingIntent(R.id.notif_btn_delete, deleteIntent)
        }

        val expanded = RemoteViews(context.packageName, R.layout.notification_otp_expanded).apply {
            setTextViewText(R.id.notif_otp_code, otpCode)
            setTextViewText(R.id.notif_otp_sender, senderLabel)
            setTextViewText(R.id.notif_otp_body, body.trim())
            setOnClickPendingIntent(R.id.notif_btn_copy, copyIntent)
            setOnClickPendingIntent(R.id.notif_btn_delete, deleteIntent)
        }

        return NotificationCompat.Builder(context, CHANNEL_TRANSACTIONS)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setColor(0xFF1A73E8.toInt())
            .setContentTitle(otpCode)
            .setContentText(senderLabel)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .setCustomHeadsUpContentView(collapsed)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY_SMS)
            .setContentIntent(openIntent)
    }

    private fun buildTransactionNotification(
        context: Context,
        notifId: Int,
        smsId: Long,
        address: String,
        displayName: String,
        body: String,
        meta: ParsedSmsMetaEntity,
        openIntent: PendingIntent
    ): NotificationCompat.Builder {
        val currency = meta.txnCurrency ?: "₹"
        val isCredit = meta.txnType.equals("CREDIT", ignoreCase = true)
        val isDebit = meta.txnType.equals("DEBIT", ignoreCase = true)

        val amountText: String
        val amountColorRes: Int
        when {
            meta.txnAmount != null && isDebit -> {
                amountText = "- $currency ${formatAmount(meta.txnAmount)}"
                amountColorRes = R.color.notif_debit_red
            }
            meta.txnAmount != null && isCredit -> {
                amountText = "+ $currency ${formatAmount(meta.txnAmount)}"
                amountColorRes = R.color.notif_credit_green
            }
            meta.txnBalance != null -> {
                amountText = "Bal $currency ${formatAmount(meta.txnBalance)}"
                amountColorRes = R.color.notif_balance_blue
            }
            else -> {
                amountText = displayName
                amountColorRes = R.color.notif_balance_blue
            }
        }

        val bankShort = shortBankLabel(meta.txnBankName ?: displayName)
        val maskFormatted = formatAccountMask(meta.txnAccountMask)
        val merchantText = meta.txnMerchant
            ?.takeIf { it.isNotBlank() && !it.equals(meta.txnBankName, ignoreCase = true) }
            ?: if (meta.txnAmount == null && meta.txnBalance != null) bankShort else displayName

        val accountLine = buildString {
            when {
                isCredit -> append("To ")
                isDebit -> append("From ")
            }
            append(bankShort)
            if (maskFormatted.isNotBlank()) {
                append(' ')
                append(maskFormatted)
            }
            if (meta.txnAmount != null && meta.txnBalance != null) {
                append(" · Bal ")
                append(currency)
                append(formatAmount(meta.txnBalance))
            }
        }

        val iconRes = when (meta.txnMethod) {
            "Card" -> R.drawable.ic_notif_card
            "Wallet" -> R.drawable.ic_notif_wallet
            else -> R.drawable.ic_notif_bank
        }
        val amountColor = ContextCompat.getColor(context, amountColorRes)

        val collapsed = RemoteViews(context.packageName, R.layout.notification_txn_collapsed).apply {
            setTextViewText(R.id.notif_txn_amount, amountText)
            setTextColor(R.id.notif_txn_amount, amountColor)
            setTextViewText(R.id.notif_txn_merchant, merchantText)
            setTextViewText(R.id.notif_txn_account, accountLine)
            setImageViewResource(R.id.notif_txn_icon, iconRes)
        }

        val expanded = RemoteViews(context.packageName, R.layout.notification_txn_expanded).apply {
            setTextViewText(R.id.notif_txn_amount, amountText)
            setTextColor(R.id.notif_txn_amount, amountColor)
            setTextViewText(R.id.notif_txn_merchant, merchantText)
            setTextViewText(R.id.notif_txn_account, accountLine)
            setImageViewResource(R.id.notif_txn_icon, iconRes)
            setTextViewText(R.id.notif_txn_body, body.trim())
        }

        val markReadIntent = createActionIntent(
            context, notifId + 3000, NotificationActionReceiver.ACTION_MARK_READ, notifId, smsId
        )
        val deleteIntent = createActionIntent(
            context, notifId + 2000, NotificationActionReceiver.ACTION_DELETE_SMS, notifId, smsId
        )

        return NotificationCompat.Builder(context, CHANNEL_TRANSACTIONS)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setColor(0xFF1A73E8.toInt())
            .setContentTitle("$amountText $merchantText")
            .setContentText(accountLine)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .setCustomHeadsUpContentView(collapsed)
            .addAction(0, "Mark as Read", markReadIntent)
            .addAction(0, "Delete", deleteIntent)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY_SMS)
            .setContentIntent(openIntent)
    }

    private fun buildReminderNotification(
        context: Context,
        notifId: Int,
        smsId: Long,
        address: String,
        displayName: String,
        body: String,
        meta: ParsedSmsMetaEntity,
        openIntent: PendingIntent
    ): NotificationCompat.Builder {
        val remType = meta.reminderType ?: ReminderType.BILL
        val currency = meta.txnCurrency ?: "₹"

        val highlightText: String
        val titleText: String
        val iconRes: Int
        val highlightColorRes: Int

        when (remType) {
            ReminderType.BILL -> {
                highlightText = if (meta.reminderAmount != null) {
                    "$currency ${formatAmount(meta.reminderAmount)}"
                } else {
                    "Bill Due"
                }
                titleText = meta.reminderTitle?.removeSuffix(" Payment Due")
                    ?.let { if (meta.reminderAmount != null) "$it Bill Due" else it }
                    ?: "$displayName Bill"
                iconRes = R.drawable.ic_notif_reminder
                highlightColorRes = R.color.notif_reminder_amber
            }
            ReminderType.DELIVERY -> {
                highlightText = meta.reminderDueDate ?: "In transit"
                titleText = meta.reminderTitle ?: "$displayName Delivery"
                iconRes = R.drawable.ic_notif_delivery
                highlightColorRes = R.color.notif_action_blue
            }
            ReminderType.FLIGHT, ReminderType.TRAIN -> {
                highlightText = meta.reminderDueDate ?: "Upcoming"
                titleText = meta.reminderTitle ?: "$displayName Travel"
                iconRes = R.drawable.ic_notif_reminder
                highlightColorRes = R.color.notif_action_blue
            }
            ReminderType.APPOINTMENT -> {
                highlightText = meta.reminderDueDate ?: "Upcoming"
                titleText = meta.reminderTitle ?: "$displayName Reminder"
                iconRes = R.drawable.ic_notif_reminder
                highlightColorRes = R.color.notif_action_blue
            }
        }

        val subtitleText = buildString {
            if (remType == ReminderType.BILL && !meta.reminderDueDate.isNullOrBlank()) {
                if (!meta.reminderDueDate.startsWith("Due", ignoreCase = true)) {
                    append("Due ")
                }
                append(meta.reminderDueDate)
                append(" · ")
            }
            if (!meta.reminderRefCode.isNullOrBlank()) {
                append(meta.reminderRefCode)
                append(" · ")
            }
            append(address)
        }

        val highlightColor = ContextCompat.getColor(context, highlightColorRes)
        val collapsed = RemoteViews(context.packageName, R.layout.notification_smart_card_collapsed).apply {
            setTextViewText(R.id.notif_card_highlight, highlightText)
            setTextColor(R.id.notif_card_highlight, highlightColor)
            setTextViewText(R.id.notif_card_title, titleText)
            setTextViewText(R.id.notif_card_subtitle, subtitleText)
            setImageViewResource(R.id.notif_card_icon, iconRes)
        }
        val expanded = RemoteViews(context.packageName, R.layout.notification_smart_card_expanded).apply {
            setTextViewText(R.id.notif_card_highlight, highlightText)
            setTextColor(R.id.notif_card_highlight, highlightColor)
            setTextViewText(R.id.notif_card_title, titleText)
            setTextViewText(R.id.notif_card_subtitle, subtitleText)
            setImageViewResource(R.id.notif_card_icon, iconRes)
            setTextViewText(R.id.notif_card_body, body.trim())
        }

        val markDoneIntent = createActionIntent(
            context, notifId + 4000, NotificationActionReceiver.ACTION_COMPLETE_REMINDER, notifId, smsId
        )
        val markReadIntent = createActionIntent(
            context, notifId + 3000, NotificationActionReceiver.ACTION_MARK_READ, notifId, smsId
        )

        return NotificationCompat.Builder(context, CHANNEL_REMINDERS)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setColor(0xFF1A73E8.toInt())
            .setContentTitle("$highlightText · $titleText")
            .setContentText(subtitleText)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .addAction(0, "Mark Done", markDoneIntent)
            .addAction(0, "Mark as Read", markReadIntent)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY_SMS)
            .setContentIntent(openIntent)
    }

    private fun buildOfferNotification(
        context: Context,
        notifId: Int,
        smsId: Long,
        address: String,
        displayName: String,
        body: String,
        meta: ParsedSmsMetaEntity?,
        openIntent: PendingIntent
    ): NotificationCompat.Builder {
        val discount = meta?.offerDiscount?.takeIf { it.isNotBlank() } ?: "OFFER"
        val brand = meta?.offerBrand?.takeIf { it.isNotBlank() } ?: displayName
        val promoCode = meta?.offerCode?.takeIf { it.isNotBlank() }
        val subtitleText = buildString {
            append("From ")
            append(address)
            if (promoCode != null) {
                append(" · Code ")
                append(promoCode)
            } else if (!meta?.offerExpires.isNullOrBlank()) {
                append(" · ")
                append(meta?.offerExpires)
            }
        }

        val offerColor = ContextCompat.getColor(context, R.color.notif_offer_emerald)
        val collapsed = RemoteViews(context.packageName, R.layout.notification_smart_card_collapsed).apply {
            setTextViewText(R.id.notif_card_highlight, discount)
            setTextColor(R.id.notif_card_highlight, offerColor)
            setTextViewText(R.id.notif_card_title, brand)
            setTextViewText(R.id.notif_card_subtitle, subtitleText)
            setImageViewResource(R.id.notif_card_icon, R.drawable.ic_notif_offer)
        }
        val expanded = RemoteViews(context.packageName, R.layout.notification_smart_card_expanded).apply {
            setTextViewText(R.id.notif_card_highlight, discount)
            setTextColor(R.id.notif_card_highlight, offerColor)
            setTextViewText(R.id.notif_card_title, brand)
            setTextViewText(R.id.notif_card_subtitle, subtitleText)
            setImageViewResource(R.id.notif_card_icon, R.drawable.ic_notif_offer)
            setTextViewText(R.id.notif_card_body, body.trim())
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_PROMOTIONS)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setColor(0xFF1A73E8.toInt())
            .setContentTitle("$discount · $brand")
            .setContentText(subtitleText)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .setCategory(NotificationCompat.CATEGORY_PROMO)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY_SMS)
            .setContentIntent(openIntent)

        if (promoCode != null) {
            val copyCodeIntent = createActionIntent(
                context, notifId + 1500, NotificationActionReceiver.ACTION_COPY_CODE, notifId, smsId
            ) {
                putExtra(NotificationActionReceiver.EXTRA_CODE, promoCode)
                putExtra(NotificationActionReceiver.EXTRA_CODE_LABEL, "Promo code")
            }
            builder.addAction(0, "Copy $promoCode", copyCodeIntent)
        } else {
            val markReadIntent = createActionIntent(
                context, notifId + 3000, NotificationActionReceiver.ACTION_MARK_READ, notifId, smsId
            )
            builder.addAction(0, "Mark as Read", markReadIntent)
        }

        val deleteIntent = createActionIntent(
            context, notifId + 2000, NotificationActionReceiver.ACTION_DELETE_SMS, notifId, smsId
        )
        builder.addAction(0, "Delete", deleteIntent)
        return builder
    }

    private fun buildPersonalNotification(
        context: Context,
        notifId: Int,
        smsId: Long,
        address: String,
        displayName: String,
        body: String,
        subscriptionId: Int,
        openIntent: PendingIntent
    ): NotificationCompat.Builder {
        val senderPerson = Person.Builder()
            .setName(displayName)
            .setKey(address)
            .build()
        val mePerson = Person.Builder()
            .setName("Me")
            .build()

        val messagingStyle = NotificationCompat.MessagingStyle(mePerson)
            .addMessage(body, System.currentTimeMillis(), senderPerson)

        val remoteInput = RemoteInput.Builder(NotificationActionReceiver.KEY_TEXT_REPLY)
            .setLabel("Reply to $displayName")
            .build()

        val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val replyPendingIntent = PendingIntent.getBroadcast(
            context,
            notifId + 5000,
            Intent(context, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_DIRECT_REPLY
                putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, notifId)
                putExtra(NotificationActionReceiver.EXTRA_SMS_ID, smsId)
                putExtra(NotificationActionReceiver.EXTRA_ADDRESS, address)
                putExtra(NotificationActionReceiver.EXTRA_SUB_ID, subscriptionId)
            },
            replyFlags
        )
        val replyAction = NotificationCompat.Action.Builder(0, "Reply", replyPendingIntent)
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(true)
            .build()

        val markReadIntent = createActionIntent(
            context, notifId + 3000, NotificationActionReceiver.ACTION_MARK_READ, notifId, smsId
        )

        return NotificationCompat.Builder(context, CHANNEL_PERSONAL)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setColor(0xFF1A73E8.toInt())
            .setContentTitle(displayName)
            .setContentText(body)
            .setStyle(messagingStyle)
            .addAction(replyAction)
            .addAction(0, "Mark as Read", markReadIntent)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY_SMS)
            .setContentIntent(openIntent)
    }

    private fun buildGenericNotification(
        context: Context,
        notifId: Int,
        smsId: Long,
        displayName: String,
        body: String,
        channelId: String,
        priority: Int,
        openIntent: PendingIntent
    ): NotificationCompat.Builder {
        val markReadIntent = createActionIntent(
            context, notifId + 3000, NotificationActionReceiver.ACTION_MARK_READ, notifId, smsId
        )
        val deleteIntent = createActionIntent(
            context, notifId + 2000, NotificationActionReceiver.ACTION_DELETE_SMS, notifId, smsId
        )
        return NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setColor(0xFF1A73E8.toInt())
            .setContentTitle(displayName)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .addAction(0, "Mark as Read", markReadIntent)
            .addAction(0, "Delete", deleteIntent)
            .setPriority(priority)
            .setAutoCancel(true)
            .setGroup(GROUP_KEY_SMS)
            .setContentIntent(openIntent)
    }

    private fun createActionIntent(
        context: Context,
        requestCode: Int,
        action: String,
        notifId: Int,
        smsId: Long,
        extras: Intent.() -> Unit = {}
    ): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java).apply {
            this.action = action
            putExtra(NotificationActionReceiver.EXTRA_NOTIF_ID, notifId)
            putExtra(NotificationActionReceiver.EXTRA_SMS_ID, smsId)
            extras()
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun formatAmount(value: Double): String {
        val isWhole = value % 1.0 == 0.0
        val fmt = indianFormat.get()!!
        fmt.minimumFractionDigits = if (isWhole) 0 else 2
        return fmt.format(value)
    }

    private fun shortBankLabel(bankName: String): String {
        return bankName
            .replace(" Bank", "", ignoreCase = true)
            .replace("State of India", "SBI", ignoreCase = true)
            .replace("First", "", ignoreCase = true)
            .trim()
            .ifBlank { bankName }
    }

    private fun formatAccountMask(mask: String?): String {
        if (mask.isNullOrBlank() || mask == "••0000") return ""
        val digits = mask.filter { it.isDigit() }
        return if (digits.length == 4) "XX$digits" else mask
    }
}

class NotificationActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_COPY_OTP = "com.opensmsorganizer.app.ACTION_COPY_OTP"
        const val ACTION_COPY_CODE = "com.opensmsorganizer.app.ACTION_COPY_CODE"
        const val ACTION_MARK_READ = "com.opensmsorganizer.app.ACTION_MARK_READ"
        const val ACTION_DELETE_SMS = "com.opensmsorganizer.app.ACTION_DELETE_SMS"
        const val ACTION_COMPLETE_REMINDER = "com.opensmsorganizer.app.ACTION_COMPLETE_REMINDER"
        const val ACTION_DIRECT_REPLY = "com.opensmsorganizer.app.ACTION_DIRECT_REPLY"

        const val KEY_TEXT_REPLY = "key_text_reply"
        const val EXTRA_OTP_CODE = "extra_otp_code"
        const val EXTRA_CODE = "extra_code"
        const val EXTRA_CODE_LABEL = "extra_code_label"
        const val EXTRA_NOTIF_ID = "extra_notif_id"
        const val EXTRA_SMS_ID = "extra_sms_id"
        const val EXTRA_ADDRESS = "extra_address"
        const val EXTRA_SUB_ID = "extra_sub_id"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)
        val smsId = intent.getLongExtra(EXTRA_SMS_ID, -1L)

        when (intent.action) {
            ACTION_COPY_OTP, ACTION_COPY_CODE -> {
                val code = intent.getStringExtra(EXTRA_CODE) ?: intent.getStringExtra(EXTRA_OTP_CODE) ?: return
                val label = intent.getStringExtra(EXTRA_CODE_LABEL) ?: "OTP"
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(ClipData.newPlainText(label, code))
                Toast.makeText(context, "Copied $label $code", Toast.LENGTH_SHORT).show()
                markMessageRead(context, smsId)
            }
            ACTION_MARK_READ -> {
                markMessageRead(context, smsId)
            }
            ACTION_DELETE_SMS -> {
                if (smsId > 0L) {
                    val uri = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, smsId)
                    runCatching { context.contentResolver.delete(uri, null, null) }
                    val app = context.applicationContext as? SiftSmsApplication
                    if (app != null) {
                        CoroutineScope(Dispatchers.IO).launch {
                            runCatching { app.database.parsedSmsMetaDao().deleteByIds(listOf(smsId)) }
                        }
                    }
                    Toast.makeText(context, "SMS deleted", Toast.LENGTH_SHORT).show()
                }
            }
            ACTION_COMPLETE_REMINDER -> {
                markMessageRead(context, smsId)
                val app = context.applicationContext as? SiftSmsApplication
                if (app != null && smsId > 0L) {
                    CoroutineScope(Dispatchers.IO).launch {
                        runCatching { app.database.parsedSmsMetaDao().setReminderCompleted(smsId, true) }
                    }
                }
                Toast.makeText(context, "Reminder marked done", Toast.LENGTH_SHORT).show()
            }
            ACTION_DIRECT_REPLY -> {
                val remoteInput = RemoteInput.getResultsFromIntent(intent)
                val replyText = remoteInput?.getCharSequence(KEY_TEXT_REPLY)?.toString()?.trim()
                val address = intent.getStringExtra(EXTRA_ADDRESS)
                val subId = intent.getIntExtra(EXTRA_SUB_ID, -1)
                if (!replyText.isNullOrBlank() && !address.isNullOrBlank()) {
                    runCatching { SmsSenderManager.sendSms(context, address, replyText, subId) }
                    markMessageRead(context, smsId)
                    Toast.makeText(context, "Reply sent", Toast.LENGTH_SHORT).show()
                }
            }
        }

        if (notifId != -1) {
            NotificationManagerCompat.from(context).cancel(notifId)
        }
    }

    private fun markMessageRead(context: Context, smsId: Long) {
        if (smsId <= 0L) return
        val uri = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, smsId)
        val values = ContentValues().apply {
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.SEEN, 1)
        }
        runCatching { context.contentResolver.update(uri, values, null, null) }
    }
}
