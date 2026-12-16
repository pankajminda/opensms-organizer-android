package com.opensmsorganizer.app.data

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.opensmsorganizer.app.engine.AnalyzedSmsResult
import com.opensmsorganizer.app.engine.SenderInteractionProfile
import com.opensmsorganizer.app.engine.SenderKind
import com.opensmsorganizer.app.engine.SmsIntelligenceEngine
import com.opensmsorganizer.app.engine.SmsMlClassifier
import com.opensmsorganizer.app.workers.MlClassificationWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

data class SmsLoadProgress(
    val messages: List<SmsRecord>,
    val isComplete: Boolean,
    val hasReadPermission: Boolean,
    val error: String? = null
)

data class ContactEntry(
    val name: String,
    val phoneNumber: String,
    val photoUri: String? = null
)

private data class RawSmsRow(
    val id: Long,
    val threadId: Long,
    val address: String,
    val normalizedAddress: String,
    val body: String,
    val timestamp: Long,
    val isOutgoing: Boolean,
    val read: Boolean,
    val subId: Int
)

internal fun resolveSmsDeliveryStatus(type: Int, status: Int): SmsDeliveryStatus {
    return when (type) {
        Telephony.Sms.MESSAGE_TYPE_FAILED -> SmsDeliveryStatus.FAILED
        Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_QUEUED -> SmsDeliveryStatus.SENDING
        Telephony.Sms.MESSAGE_TYPE_SENT -> {
            if (status == Telephony.Sms.STATUS_COMPLETE) SmsDeliveryStatus.DELIVERED
            else SmsDeliveryStatus.SENT
        }
        else -> SmsDeliveryStatus.NONE
    }
}

/**
 * Bridges Android's native Telephony.Sms ContentProvider with Room overlay tables
 * and the on-device ML classification service.
 */
class SmsRepository(
    private val context: Context,
    private val db: SiftDatabase,
    val mlClassifier: SmsMlClassifier
) {
    private val contactMapByLast10 = mutableMapOf<String, String>()
    private val contactPhotoByLast10 = mutableMapOf<String, String>()
    private val contactEntries = mutableListOf<ContactEntry>()
    private var contactsPreloaded = false
    private val parserPrefs by lazy {
        context.getSharedPreferences("sift_parser_meta", Context.MODE_PRIVATE)
    }

    fun observeThreadMeta(): Flow<List<ThreadMetaEntity>> = db.threadMetaDao().observeAll()
    fun observeRules(): Flow<List<CustomRuleEntity>> = db.customRuleDao().observeRules()
    fun observeScheduledSms(): Flow<List<ScheduledSmsEntity>> = db.scheduledSmsDao().observeAll()

    suspend fun getEnabledRules(): List<CustomRuleEntity> = db.customRuleDao().getEnabledRules()

    fun hasReadSmsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED
    }

    suspend fun getThreadMeta(address: String): ThreadMetaEntity? {
        val norm = SmsIntelligenceEngine.normalizeAddress(address)
        return db.threadMetaDao().getByAddress(norm)
    }

    suspend fun saveParsedMetadata(result: AnalyzedSmsResult) {
        db.parsedSmsMetaDao().upsert(result.metaEntity)
        val existing = db.threadMetaDao().getByAddress(result.normalizedAddress)
        if (existing == null) {
            db.threadMetaDao().upsert(
                ThreadMetaEntity(
                    normalizedAddress = result.normalizedAddress,
                    rawAddress = result.normalizedAddress,
                    displayName = result.senderName
                )
            )
        }
    }

    /**
     * Online learning feedback hook: immediately trains the on-device Naive Bayes model
     * when the user manually reclassifies or blocks a sender.
     */
    fun recordUserFeedback(
        normalizedAddress: String,
        sampleBodies: List<String>,
        targetCategory: SmsCategory,
        weight: Double = 3.0
    ) {
        val samples = sampleBodies.takeLast(6)
        if (samples.isEmpty()) {
            mlClassifier.trainOnExample(normalizedAddress, "", targetCategory, weight, persist = true)
            return
        }
        samples.forEachIndexed { idx, body ->
            mlClassifier.trainOnExample(
                normalizedAddress = normalizedAddress,
                body = body,
                targetCategory = targetCategory,
                weight = weight,
                persist = idx == samples.lastIndex
            )
        }
    }

    suspend fun buildSingleSenderInteractionProfile(address: String): SenderInteractionProfile =
        withContext(Dispatchers.IO) {
            val norm = SmsIntelligenceEngine.normalizeAddress(address)
            val threadMeta = runCatching { db.threadMetaDao().getByAddress(norm) }.getOrNull()
            var incoming = 0
            var outgoing = 0
            var readIncoming = 0

            if (hasReadSmsPermission()) {
                runCatching {
                    context.contentResolver.query(
                        Telephony.Sms.CONTENT_URI,
                        arrayOf(Telephony.Sms.TYPE, Telephony.Sms.READ),
                        "${Telephony.Sms.ADDRESS} = ?",
                        arrayOf(address),
                        null
                    )?.use { c ->
                        val typeIdx = c.getColumnIndex(Telephony.Sms.TYPE)
                        val readIdx = c.getColumnIndex(Telephony.Sms.READ)
                        while (c.moveToNext()) {
                            val type = if (typeIdx >= 0) c.getInt(typeIdx) else Telephony.Sms.MESSAGE_TYPE_INBOX
                            val isOut = type == Telephony.Sms.MESSAGE_TYPE_SENT ||
                                type == Telephony.Sms.MESSAGE_TYPE_OUTBOX ||
                                type == Telephony.Sms.MESSAGE_TYPE_QUEUED ||
                                type == Telephony.Sms.MESSAGE_TYPE_FAILED
                            val isRead = if (readIdx >= 0) c.getInt(readIdx) == 1 else true
                            if (isOut) outgoing++ else {
                                incoming++
                                if (isRead) readIncoming++
                            }
                        }
                    }
                }
            }

            SenderInteractionProfile(
                normalizedAddress = norm,
                incomingCount = incoming,
                outgoingReplyCount = outgoing,
                readIncomingCount = readIncoming,
                pinned = threadMeta?.pinned == true,
                muted = threadMeta?.muted == true,
                blocked = threadMeta?.blocked == true,
                userCategoryOverride = threadMeta?.categoryOverride
            )
        }

    /**
     * Executed asynchronously by MlClassificationWorker (and on-demand retrain).
     * 1. Builds full historical SenderInteractionProfiles across the inbox (replies, read ratios, stars, pins, blocks, overrides).
     * 2. Trains the on-device Multinomial Naive Bayes model from user interactions & corrections.
     * 3. Re-scores all SMS messages with the fresh model and persists updates to Room.
     */
    suspend fun runBackgroundMlTrainingAndClassification(skipNonUrgent: Boolean = false): Int = withContext(Dispatchers.IO) {
        if (!hasReadSmsPermission()) return@withContext 0
        preloadContactsIfNeeded()

        val rules = runCatching { db.customRuleDao().getEnabledRules() }.getOrDefault(emptyList())
        val cachedMap = runCatching { db.parsedSmsMetaDao().getAll().associateBy { it.smsId } }.getOrDefault(emptyMap())
        val threadMetaMap = runCatching { db.threadMetaDao().getAll().associateBy { it.normalizedAddress } }.getOrDefault(emptyMap())

        val rawRows = readRawSmsRows(maxLoad = 3000)
        if (rawRows.isEmpty()) return@withContext 0

        // 1. Build per-sender historical interaction profiles
        val profiles = buildInteractionProfiles(rawRows, cachedMap, threadMetaMap)

        // 2. Collect supervised training examples from user behavior & explicit feedback
        val trainingExamples = mutableListOf<Triple<String, String, Pair<SmsCategory, Double>>>()
        val rowsBySender = rawRows.groupBy { it.normalizedAddress }

        for ((normAddr, senderRows) in rowsBySender) {
            val profile = profiles[normAddr] ?: continue
            val incomingBodies = senderRows.filter { !it.isOutgoing }.take(8)
            if (incomingBodies.isEmpty()) continue

            when {
                profile.blocked -> {
                    incomingBodies.forEach { row ->
                        trainingExamples.add(Triple(normAddr, row.body, SmsCategory.SPAM to 3.5))
                    }
                }
                profile.userCategoryOverride != null -> {
                    incomingBodies.forEach { row ->
                        trainingExamples.add(Triple(normAddr, row.body, profile.userCategoryOverride to 3.0))
                    }
                }
                profile.hasTwoWayConversation -> {
                    val sampleAddr = incomingBodies.first().address
                    val isHuman = SmsIntelligenceEngine.classifySenderKind(sampleAddr) == SenderKind.PERSONAL_NUMBER ||
                        resolveContactName(sampleAddr) != null
                    if (isHuman) {
                        incomingBodies
                            .filterNot { SmsIntelligenceEngine.isAutomatedVerificationPayload(it.body) }
                            .take(4)
                            .forEach { row ->
                                trainingExamples.add(Triple(normAddr, row.body, SmsCategory.PERSONAL to 1.4))
                            }
                    }
                }
                profile.dismissedOfferCount > 0 -> {
                    incomingBodies.take(4).forEach { row ->
                        trainingExamples.add(Triple(normAddr, row.body, SmsCategory.PROMOTIONS to 1.6))
                    }
                }
            }

            // Starred messages reinforce non-spam/high-value categories
            for (row in incomingBodies) {
                val cached = cachedMap[row.id]
                if (cached?.starred == true && cached.detectedCategory != SmsCategory.SPAM) {
                    trainingExamples.add(Triple(normAddr, row.body, cached.detectedCategory to 1.5))
                }
            }
        }

        if (trainingExamples.isNotEmpty()) {
            mlClassifier.replaceOnlineModel(trainingExamples)
        }

        // 3. Re-score all SMS messages using updated ML model + full historical interaction profiles
        val updatedMeta = mutableListOf<ParsedSmsMetaEntity>()
        var changedCount = 0

        for (row in rawRows) {
            val existingCached = cachedMap[row.id]
            if (skipNonUrgent && existingCached != null &&
                BatterySaverPolicy.isNonUrgentCategory(existingCached.detectedCategory)
            ) {
                continue
            }
            val contactName = resolveContactName(row.address)
            val fresh = SmsIntelligenceEngine.analyze(
                smsId = row.id,
                address = row.address,
                senderName = contactName,
                body = row.body,
                timestamp = row.timestamp,
                customRules = rules,
                isOutgoing = row.isOutgoing,
                isSavedContact = !contactName.isNullOrBlank(),
                interactionProfile = profiles[row.normalizedAddress],
                mlClassifier = mlClassifier
            ).metaEntity

            val merged = if (existingCached != null) {
                fresh.copy(
                    starred = existingCached.starred,
                    reminderCompleted = existingCached.reminderCompleted,
                    offerDismissed = existingCached.offerDismissed
                )
            } else fresh

            if (existingCached == null || existingCached.detectedCategory != merged.detectedCategory ||
                existingCached.otpCode != merged.otpCode || existingCached.txnAmount != merged.txnAmount
            ) {
                changedCount++
                updatedMeta.add(merged)
            }
        }

        if (updatedMeta.isNotEmpty()) {
            updatedMeta.chunked(400).forEach { chunk ->
                runCatching { db.parsedSmsMetaDao().upsertAll(chunk) }
            }
        }

        parserPrefs.edit().putInt("parser_version", SmsIntelligenceEngine.PARSER_VERSION).apply()
        changedCount
    }

    private fun buildInteractionProfiles(
        rows: List<RawSmsRow>,
        cachedMap: Map<Long, ParsedSmsMetaEntity>,
        threadMetaMap: Map<String, ThreadMetaEntity>
    ): Map<String, SenderInteractionProfile> {
        val grouped = rows.groupBy { it.normalizedAddress }
        val result = HashMap<String, SenderInteractionProfile>(grouped.size)
        for ((normAddr, list) in grouped) {
            var incoming = 0
            var outgoing = 0
            var readIncoming = 0
            var starred = 0
            var dismissedOffers = 0
            for (r in list) {
                if (r.isOutgoing) {
                    outgoing++
                } else {
                    incoming++
                    if (r.read) readIncoming++
                }
                val meta = cachedMap[r.id]
                if (meta != null) {
                    if (meta.starred) starred++
                    if (meta.offerDismissed) dismissedOffers++
                }
            }
            val tm = threadMetaMap[normAddr]
            result[normAddr] = SenderInteractionProfile(
                normalizedAddress = normAddr,
                incomingCount = incoming,
                outgoingReplyCount = outgoing,
                readIncomingCount = readIncoming,
                starredCount = starred,
                dismissedOfferCount = dismissedOffers,
                pinned = tm?.pinned == true,
                muted = tm?.muted == true,
                blocked = tm?.blocked == true,
                userCategoryOverride = tm?.categoryOverride
            )
        }
        return result
    }

    private fun readRawSmsRows(maxLoad: Int): List<RawSmsRow> {
        val rows = ArrayList<RawSmsRow>()
        val cursor = openSmsCursor() ?: return rows
        val normCache = HashMap<String, String>(256)
        cursor.use { c ->
            val idIdx = c.getColumnIndex(Telephony.Sms._ID)
            val threadIdx = c.getColumnIndex(Telephony.Sms.THREAD_ID)
            val addrIdx = c.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIdx = c.getColumnIndex(Telephony.Sms.BODY)
            val dateIdx = c.getColumnIndex(Telephony.Sms.DATE)
            val typeIdx = c.getColumnIndex(Telephony.Sms.TYPE)
            val readIdx = c.getColumnIndex(Telephony.Sms.READ)
            val subIdx = c.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)

            var count = 0
            while (c.moveToNext() && count < maxLoad) {
                val id = if (idIdx >= 0) c.getLong(idIdx) else count.toLong()
                val threadId = if (threadIdx >= 0) c.getLong(threadIdx) else 0L
                val address = if (addrIdx >= 0) c.getString(addrIdx).orEmpty().ifBlank { "Unknown" } else "Unknown"
                val body = if (bodyIdx >= 0) c.getString(bodyIdx).orEmpty() else ""
                val date = if (dateIdx >= 0) c.getLong(dateIdx) else System.currentTimeMillis()
                val type = if (typeIdx >= 0) c.getInt(typeIdx) else Telephony.Sms.MESSAGE_TYPE_INBOX
                val isOutgoing = type == Telephony.Sms.MESSAGE_TYPE_SENT ||
                    type == Telephony.Sms.MESSAGE_TYPE_OUTBOX ||
                    type == Telephony.Sms.MESSAGE_TYPE_QUEUED ||
                    type == Telephony.Sms.MESSAGE_TYPE_FAILED
                val read = if (readIdx >= 0) c.getInt(readIdx) == 1 else true
                val subId = if (subIdx >= 0) c.getInt(subIdx) else -1
                val normalized = normCache.getOrPut(address) {
                    SmsIntelligenceEngine.normalizeAddress(address)
                }
                rows.add(
                    RawSmsRow(
                        id = id,
                        threadId = threadId,
                        address = address,
                        normalizedAddress = normalized,
                        body = body,
                        timestamp = date,
                        isOutgoing = isOutgoing,
                        read = read,
                        subId = subId
                    )
                )
                count++
            }
        }
        return rows
    }

    private fun preloadContactsIfNeeded() {
        if (contactsPreloaded) return
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return

        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val photoIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)
                if (numIdx >= 0 && nameIdx >= 0) {
                    val seenKeys = HashSet<String>()
                    val entries = mutableListOf<ContactEntry>()
                    while (cursor.moveToNext()) {
                        val number = cursor.getString(numIdx).orEmpty().trim()
                        val name = cursor.getString(nameIdx).orEmpty().trim()
                        val photoUri = if (photoIdx >= 0) {
                            cursor.getString(photoIdx)?.trim()?.takeIf { it.isNotEmpty() }
                        } else null
                        val digits = number.filter { it.isDigit() }
                        if (digits.length >= 7 && name.isNotBlank()) {
                            val key = if (digits.length > 10) digits.takeLast(10) else digits
                            contactMapByLast10.putIfAbsent(key, name)
                            if (photoUri != null) {
                                contactPhotoByLast10.putIfAbsent(key, photoUri)
                            }
                            if (seenKeys.add("$name|$key")) {
                                entries.add(
                                    ContactEntry(
                                        name = name,
                                        phoneNumber = number,
                                        photoUri = photoUri
                                    )
                                )
                            }
                        }
                    }
                    contactEntries.clear()
                    contactEntries.addAll(entries.sortedBy { it.name.lowercase() })
                }
            }
            contactsPreloaded = true
        } catch (_: Exception) {
            // Optional
        }
    }

    suspend fun getContacts(): List<ContactEntry> = withContext(Dispatchers.IO) {
        preloadContactsIfNeeded()
        contactEntries.toList()
    }

    fun resolveContactName(phoneNumber: String): String? {
        if (!contactsPreloaded) preloadContactsIfNeeded()
        if (!contactsPreloaded) return null
        val digits = phoneNumber.filter { it.isDigit() }
        if (digits.length < 7) return null
        val key = if (digits.length > 10) digits.takeLast(10) else digits
        return contactMapByLast10[key]
    }

    fun resolveContactPhotoUri(phoneNumber: String): String? {
        if (!contactsPreloaded) preloadContactsIfNeeded()
        if (!contactsPreloaded) return null
        val digits = phoneNumber.filter { it.isDigit() }
        if (digits.length < 7) return null
        val key = if (digits.length > 10) digits.takeLast(10) else digits
        return contactPhotoByLast10[key]
    }

    private fun openSmsCursor(): Cursor? {
        val safeProjection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.THREAD_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.STATUS
        )
        return try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                safeProjection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )
        } catch (_: Exception) {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                null,
                null,
                null,
                "date DESC"
            )
        }
    }

    /**
     * Ultra-fast progressive SMS loader:
     * 1. Immediately reads & emits the first 60 SMS (<100ms) using cached ML classifications or instant ML inference.
     * 2. Emits batches at 350 and completion (up to 3,000 SMS).
     * 3. Automatically re-scores cached rows when PARSER_VERSION upgrades.
     */
    suspend fun syncAndLoadAllSmsProgressive(
        onProgress: suspend (SmsLoadProgress) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (!hasReadSmsPermission()) {
            onProgress(
                SmsLoadProgress(
                    messages = emptyList(),
                    isComplete = true,
                    hasReadPermission = false,
                    error = "READ_SMS permission is not granted."
                )
            )
            return@withContext
        }

        val lastParserVer = parserPrefs.getInt("parser_version", 1)
        val forceReparse = lastParserVer < SmsIntelligenceEngine.PARSER_VERSION

        val rules = runCatching { db.customRuleDao().getEnabledRules() }.getOrDefault(emptyList())
        val results = mutableListOf<SmsRecord>()
        val newlyParsed = mutableListOf<ParsedSmsMetaEntity>()

        try {
            // Single bulk Contacts query (~15ms) so Personal vs Business classification is accurate immediately
            preloadContactsIfNeeded()

            val cachedMap = runCatching { db.parsedSmsMetaDao().getAll().associateBy { it.smsId } }.getOrDefault(emptyMap())
            val threadMetaMap = runCatching { db.threadMetaDao().getAll().associateBy { it.normalizedAddress } }.getOrDefault(emptyMap())

            val cursor = openSmsCursor()
            if (cursor == null) {
                onProgress(
                    SmsLoadProgress(
                        messages = emptyList(),
                        isComplete = true,
                        hasReadPermission = true,
                        error = "Android SMS provider returned no cursor. Verify OpenSMS Organizer is set as Default SMS App."
                    )
                )
                return@withContext
            }

            // Per-sync sender resolution cache cuts address normalization & contact lookup by ~90%
            val senderInfoCache = HashMap<String, Triple<String?, String, String>>(256)
            // Running per-sender reply/read tallies for immediate interaction-aware scoring
            val incomingCounts = HashMap<String, Int>(256)
            val outgoingCounts = HashMap<String, Int>(256)
            val readCounts = HashMap<String, Int>(256)
            var deferredReparseNeeded = false

            cursor.use { c ->
                val idIdx = c.getColumnIndex(Telephony.Sms._ID)
                val threadIdx = c.getColumnIndex(Telephony.Sms.THREAD_ID)
                val addrIdx = c.getColumnIndex(Telephony.Sms.ADDRESS)
                val bodyIdx = c.getColumnIndex(Telephony.Sms.BODY)
                val dateIdx = c.getColumnIndex(Telephony.Sms.DATE)
                val typeIdx = c.getColumnIndex(Telephony.Sms.TYPE)
                val readIdx = c.getColumnIndex(Telephony.Sms.READ)
                val statusIdx = c.getColumnIndex(Telephony.Sms.STATUS)
                val subIdx = c.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)

                var count = 0
                val maxLoad = 3000

                while (c.moveToNext() && count < maxLoad) {
                    val id = if (idIdx >= 0) c.getLong(idIdx) else count.toLong()
                    val threadId = if (threadIdx >= 0) c.getLong(threadIdx) else 0L
                    val address = if (addrIdx >= 0) c.getString(addrIdx).orEmpty().ifBlank { "Unknown" } else "Unknown"
                    val body = if (bodyIdx >= 0) c.getString(bodyIdx).orEmpty() else ""
                    val date = if (dateIdx >= 0) c.getLong(dateIdx) else System.currentTimeMillis()
                    val type = if (typeIdx >= 0) c.getInt(typeIdx) else Telephony.Sms.MESSAGE_TYPE_INBOX
                    val isOutgoing = type == Telephony.Sms.MESSAGE_TYPE_SENT ||
                        type == Telephony.Sms.MESSAGE_TYPE_OUTBOX ||
                        type == Telephony.Sms.MESSAGE_TYPE_QUEUED ||
                        type == Telephony.Sms.MESSAGE_TYPE_FAILED
                    val read = if (readIdx >= 0) c.getInt(readIdx) == 1 else true
                    val status = if (statusIdx >= 0) c.getInt(statusIdx) else Telephony.Sms.STATUS_NONE
                    val deliveryStatus = resolveSmsDeliveryStatus(type, status)
                    val subId = if (subIdx >= 0) c.getInt(subIdx) else -1

                    val (contactName, normalized, displayName) = senderInfoCache.getOrPut(address) {
                        val cn = resolveContactName(address)
                        val norm = SmsIntelligenceEngine.normalizeAddress(address)
                        val dn = SmsIntelligenceEngine.inferDisplayName(address, cn)
                        Triple(cn, norm, dn)
                    }

                    if (isOutgoing) {
                        outgoingCounts[normalized] = (outgoingCounts[normalized] ?: 0) + 1
                    } else {
                        incomingCounts[normalized] = (incomingCounts[normalized] ?: 0) + 1
                        if (read) readCounts[normalized] = (readCounts[normalized] ?: 0) + 1
                    }

                    val existingCached = cachedMap[id]
                    // On parser version upgrades, re-parse the newest 200 SMS plus any cached PERSONAL, PROMOTIONS, OTP, or transaction rows
                    // inline for instant accuracy on launch, deferring remaining older rows to background worker.
                    val shouldUseCached = existingCached != null &&
                        (!forceReparse || (count >= 200 &&
                            existingCached.otpCode == null &&
                            existingCached.txnAmount == null &&
                            existingCached.detectedCategory != SmsCategory.PERSONAL &&
                            existingCached.detectedCategory != SmsCategory.PROMOTIONS))
                    if (existingCached != null && forceReparse && shouldUseCached) {
                        deferredReparseNeeded = true
                    }

                    val meta = if (shouldUseCached) {
                        existingCached!!
                    } else {
                        val tm = threadMetaMap[normalized]
                        val interaction = SenderInteractionProfile(
                            normalizedAddress = normalized,
                            incomingCount = incomingCounts[normalized] ?: 0,
                            outgoingReplyCount = outgoingCounts[normalized] ?: 0,
                            readIncomingCount = readCounts[normalized] ?: 0,
                            pinned = tm?.pinned == true,
                            muted = tm?.muted == true,
                            blocked = tm?.blocked == true,
                            userCategoryOverride = tm?.categoryOverride
                        )
                        val fresh = SmsIntelligenceEngine.analyze(
                            smsId = id,
                            address = address,
                            senderName = contactName,
                            body = body,
                            timestamp = date,
                            customRules = rules,
                            isOutgoing = isOutgoing,
                            isSavedContact = !contactName.isNullOrBlank(),
                            interactionProfile = interaction,
                            mlClassifier = mlClassifier
                        ).metaEntity
                        val merged = if (existingCached != null) {
                            fresh.copy(
                                starred = existingCached.starred,
                                reminderCompleted = existingCached.reminderCompleted,
                                offerDismissed = existingCached.offerDismissed
                            )
                        } else fresh
                        newlyParsed.add(merged)
                        merged
                    }

                    results.add(
                        SmsRecord(
                            id = id,
                            threadId = threadId,
                            address = address,
                            normalizedAddress = normalized,
                            senderName = displayName,
                            body = body,
                            timestamp = date,
                            isOutgoing = isOutgoing,
                            read = read,
                            subscriptionId = subId,
                            meta = meta,
                            deliveryStatus = deliveryStatus
                        )
                    )

                    count++

                    if (count == 35) {
                        onProgress(
                            SmsLoadProgress(
                                messages = results.toList(),
                                isComplete = false,
                                hasReadPermission = true
                            )
                        )
                    } else if (count == 250) {
                        onProgress(
                            SmsLoadProgress(
                                messages = results.toList(),
                                isComplete = false,
                                hasReadPermission = true
                            )
                        )
                    }
                }
            }

            onProgress(
                SmsLoadProgress(
                    messages = results.toList(),
                    isComplete = true,
                    hasReadPermission = true
                )
            )

            if (newlyParsed.isNotEmpty()) {
                newlyParsed.chunked(400).forEach { chunk ->
                    runCatching { db.parsedSmsMetaDao().upsertAll(chunk) }
                }
            }

            if (forceReparse) {
                if (deferredReparseNeeded) {
                    // Older cached rows will be upgraded silently in the background
                    MlClassificationWorker.enqueueNow(context)
                } else {
                    parserPrefs.edit().putInt("parser_version", SmsIntelligenceEngine.PARSER_VERSION).apply()
                }
            }
        } catch (e: SecurityException) {
            onProgress(
                SmsLoadProgress(
                    messages = emptyList(),
                    isComplete = true,
                    hasReadPermission = false,
                    error = "SMS access denied by system (${e.message ?: "SecurityException"}). Unlock Restricted Settings and grant SMS permission."
                )
            )
        } catch (e: Exception) {
            onProgress(
                SmsLoadProgress(
                    messages = results.toList(),
                    isComplete = true,
                    hasReadPermission = true,
                    error = "Could not load SMS: ${e.message ?: e.javaClass.simpleName}"
                )
            )
        }
    }

    suspend fun syncAndLoadAllSms(): List<SmsRecord> {
        var latest = emptyList<SmsRecord>()
        syncAndLoadAllSmsProgressive { progress ->
            latest = progress.messages
        }
        return latest
    }

    suspend fun markThreadRead(address: String) = withContext(Dispatchers.IO) {
        try {
            val values = ContentValues().apply {
                put(Telephony.Sms.READ, 1)
                put(Telephony.Sms.SEEN, 1)
            }
            context.contentResolver.update(
                Telephony.Sms.Inbox.CONTENT_URI,
                values,
                "${Telephony.Sms.ADDRESS} = ? AND ${Telephony.Sms.READ} = 0",
                arrayOf(address)
            )
        } catch (_: Exception) {
            // Safe ignore
        }
    }

    suspend fun markThreadUnread(address: String) = withContext(Dispatchers.IO) {
        try {
            // Find newest incoming SMS id for this address and mark it unread
            var latestId: Long? = null
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms._ID),
                "${Telephony.Sms.ADDRESS} = ?",
                arrayOf(address),
                "${Telephony.Sms.DATE} DESC"
            )?.use { c ->
                if (c.moveToFirst()) {
                    latestId = c.getLong(0)
                }
            }
            latestId?.let { id ->
                val values = ContentValues().apply {
                    put(Telephony.Sms.READ, 0)
                    put(Telephony.Sms.SEEN, 0)
                }
                context.contentResolver.update(
                    ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id),
                    values,
                    null,
                    null
                )
            }
        } catch (_: Exception) {
            // Safe ignore
        }
    }

    suspend fun deleteSmsByIds(ids: List<Long>): Int = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext 0
        var deleted = 0
        ids.chunked(100).forEach { chunk ->
            val batchDeleted = try {
                val idList = chunk.joinToString(",")
                context.contentResolver.delete(
                    Telephony.Sms.CONTENT_URI,
                    "${Telephony.Sms._ID} IN ($idList)",
                    null
                )
            } catch (_: Exception) {
                -1
            }
            if (batchDeleted >= 0) {
                deleted += batchDeleted
            } else {
                // OEM fallback: delete individually if batch IN clause is rejected
                for (id in chunk) {
                    val uri = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id)
                    deleted += try {
                        context.contentResolver.delete(uri, null, null)
                    } catch (_: Exception) {
                        0
                    }
                }
            }
        }
        ids.chunked(400).forEach { chunk ->
            db.parsedSmsMetaDao().deleteByIds(chunk)
        }
        deleted
    }

    suspend fun setMessageStarred(smsId: Long, starred: Boolean) {
        db.parsedSmsMetaDao().setStarred(smsId, starred)
    }

    suspend fun setReminderCompleted(smsId: Long, completed: Boolean) {
        db.parsedSmsMetaDao().setReminderCompleted(smsId, completed)
    }

    suspend fun dismissOffer(smsId: Long) {
        db.parsedSmsMetaDao().dismissOffer(smsId)
    }

    suspend fun upsertThreadMeta(meta: ThreadMetaEntity) {
        db.threadMetaDao().upsert(meta)
    }

    suspend fun saveThreadDraft(
        normalizedAddress: String,
        rawAddress: String,
        displayName: String,
        draftText: String
    ) {
        val updated = db.threadMetaDao().updateDraft(normalizedAddress, draftText)
        if (updated == 0) {
            db.threadMetaDao().upsert(
                ThreadMetaEntity(
                    normalizedAddress = normalizedAddress,
                    rawAddress = rawAddress,
                    displayName = displayName,
                    draftText = draftText
                )
            )
        }
    }

    suspend fun saveThreadPreferredSim(
        normalizedAddress: String,
        rawAddress: String,
        displayName: String,
        preferredSimId: Int
    ) {
        val updated = db.threadMetaDao().updatePreferredSim(normalizedAddress, preferredSimId)
        if (updated == 0) {
            db.threadMetaDao().upsert(
                ThreadMetaEntity(
                    normalizedAddress = normalizedAddress,
                    rawAddress = rawAddress,
                    displayName = displayName,
                    preferredSimId = preferredSimId
                )
            )
        }
    }

    suspend fun addRule(rule: CustomRuleEntity) {
        db.customRuleDao().insert(rule)
    }

    suspend fun toggleRule(id: Long, enabled: Boolean) {
        db.customRuleDao().setEnabled(id, enabled)
    }

    suspend fun deleteRule(id: Long) {
        db.customRuleDao().delete(id)
    }

    suspend fun insertScheduledSms(item: ScheduledSmsEntity): Long =
        db.scheduledSmsDao().insert(item)

    suspend fun getScheduledSms(id: Long): ScheduledSmsEntity? =
        db.scheduledSmsDao().getById(id)

    suspend fun deleteScheduledSms(id: Long) =
        db.scheduledSmsDao().delete(id)
}
