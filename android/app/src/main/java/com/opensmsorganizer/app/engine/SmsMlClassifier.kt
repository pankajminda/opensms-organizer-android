package com.opensmsorganizer.app.engine

import android.content.Context
import com.opensmsorganizer.app.data.SmsCategory
import org.json.JSONObject
import java.io.File
import kotlin.math.exp
import kotlin.math.ln

/**
 * Aggregated per-sender historical interaction signals computed from the user's SMS history
 * and Room thread metadata.
 */
data class SenderInteractionProfile(
    val normalizedAddress: String,
    val incomingCount: Int = 0,
    val outgoingReplyCount: Int = 0,
    val readIncomingCount: Int = 0,
    val starredCount: Int = 0,
    val dismissedOfferCount: Int = 0,
    val pinned: Boolean = false,
    val muted: Boolean = false,
    val blocked: Boolean = false,
    val userCategoryOverride: SmsCategory? = null
) {
    val readRatio: Double
        get() = if (incomingCount <= 0) 0.5 else readIncomingCount.toDouble() / incomingCount.toDouble()

    val hasTwoWayConversation: Boolean
        get() = outgoingReplyCount > 0 && incomingCount > 0
}

/**
 * Structured feature context passed from SmsIntelligenceEngine into the ML classifier.
 */
data class MlFeatureInput(
    val address: String,
    val normalizedAddress: String,
    val body: String,
    val senderKind: SenderKind,
    val isSavedContact: Boolean,
    val isKnownBank: Boolean,
    val isOutgoing: Boolean,
    val hasOtp: Boolean,
    val hasTransaction: Boolean,
    val hasReminder: Boolean,
    val interaction: SenderInteractionProfile? = null
)

data class MlPrediction(
    val category: SmsCategory,
    val confidence: Double,
    val scores: Map<SmsCategory, Double>
)

data class MlModelSummary(
    val trainedExamples: Int,
    val vocabularySize: Int,
    val trackedSenders: Int,
    val lastTrainedAtMillis: Long
)

/**
 * 100% On-Device Machine Learning Classification Engine.
 *
 * Combines three feature pillars using log-linear scoring + Laplace-smoothed online Multinomial Naive Bayes:
 *  1. Sender identity features (saved contact, TRAI DLT header type, shortcode vs real mobile, known banks, learned sender priors).
 *  2. Weighted unigram/bigram keyword & structural features (URLs, shorteners, currency/percent density, caps/exclamation ratio, OTP/txn structure) — replacing brittle binary word-matching.
 *  3. Historical interaction features (two-way replies, open/read ratio, broadcast volume, stars, dismissed offers, pins/mutes/blocks, and online learning from user reclassifications).
 */
class SmsMlClassifier(private val context: Context? = null) {

    private val lock = Any()

    // Online-learned Naive Bayes token counts: category -> (token -> weightedCount)
    private val tokenCounts: MutableMap<SmsCategory, MutableMap<String, Double>> =
        SmsCategory.entries.associateWith { mutableMapOf<String, Double>() }.toMutableMap()

    // Online-learned total tokens per class
    private val classTokenTotals: MutableMap<SmsCategory, Double> =
        SmsCategory.entries.associateWith { 0.0 }.toMutableMap()

    // Online-learned per-sender category affinity: normalizedAddress -> (category -> count)
    private val senderHistoryWeights: MutableMap<String, MutableMap<SmsCategory, Double>> = mutableMapOf()

    private var trainedExamplesCount: Int = 0
    private var lastTrainedAtMillis: Long = 0L
    private var cachedVocabSize: Int = 0
    @Volatile
    private var isLoaded: Boolean = false

    /**
     * Loads the persisted online Naive Bayes model from disk at most once.
     * Safe to pre-warm on Dispatchers.IO from Application.onCreate().
     */
    fun ensureLoaded() {
        if (isLoaded) return
        synchronized(lock) {
            if (!isLoaded) {
                loadFromDiskLocked()
                isLoaded = true
            }
        }
    }

    fun getSummary(): MlModelSummary {
        ensureLoaded()
        return synchronized(lock) {
            MlModelSummary(
                trainedExamples = trainedExamplesCount,
                vocabularySize = cachedVocabSize,
                trackedSenders = senderHistoryWeights.size,
                lastTrainedAtMillis = lastTrainedAtMillis
            )
        }
    }

    fun classify(input: MlFeatureInput): MlPrediction {
        // Hard guardrails for explicit user blocks or outgoing messages
        if (input.interaction?.blocked == true) {
            return MlPrediction(
                category = SmsCategory.SPAM,
                confidence = 0.99,
                scores = mapOf(
                    SmsCategory.PERSONAL to 0.0,
                    SmsCategory.TRANSACTIONS to 0.0,
                    SmsCategory.PROMOTIONS to 0.01,
                    SmsCategory.SPAM to 0.99
                )
            )
        }
        // Hard carrier spam guardrail (e.g. "Airtel Warning: SPAM | ...", "Suspected Spam : ...")
        // Prevents scam bodies containing fake "credited Rs..." text from escaping into Transactions.
        if (!input.isOutgoing && !input.isSavedContact &&
            input.interaction?.userCategoryOverride == null &&
            (EXPLICIT_SPAM_TAG_REGEX.containsMatchIn(input.body) || SPAM_SENDER_REGEX.containsMatchIn(input.address))
        ) {
            return MlPrediction(
                category = SmsCategory.SPAM,
                confidence = 0.99,
                scores = mapOf(
                    SmsCategory.PERSONAL to 0.0,
                    SmsCategory.TRANSACTIONS to 0.0,
                    SmsCategory.PROMOTIONS to 0.01,
                    SmsCategory.SPAM to 0.99
                )
            )
        }
        val isAutoVerification = SmsIntelligenceEngine.isAutomatedVerificationPayload(input.body)
        if (isAutoVerification && input.interaction?.userCategoryOverride != SmsCategory.PERSONAL) {
            return MlPrediction(
                category = SmsCategory.TRANSACTIONS,
                confidence = 0.98,
                scores = SmsCategory.entries.associateWith {
                    if (it == SmsCategory.TRANSACTIONS) 0.98 else 0.006
                }
            )
        }
        if (input.isOutgoing) {
            val digitsOnly = input.address.filter { it.isDigit() }
            val isHumanTarget = input.senderKind == SenderKind.PERSONAL_NUMBER ||
                (input.isSavedContact && digitsOnly.length >= 10 && !input.address.any { it.isLetter() } &&
                    !digitsOnly.endsWith("140") && !digitsOnly.startsWith("1800") && !digitsOnly.startsWith("1860"))
            val cat = if (isHumanTarget && !isAutoVerification) {
                SmsCategory.PERSONAL
            } else {
                SmsCategory.TRANSACTIONS
            }
            return MlPrediction(
                category = cat,
                confidence = 0.98,
                scores = SmsCategory.entries.associateWith { if (it == cat) 0.98 else 0.006 }
            )
        }

        // Start with balanced class priors
        val logits = mutableMapOf(
            SmsCategory.PERSONAL to -0.25,
            SmsCategory.TRANSACTIONS to 0.0,
            SmsCategory.PROMOTIONS to 0.0,
            SmsCategory.SPAM to -0.65
        )

        // 1. Pillar 1: Sender Identity Feature Scoring
        scoreSenderIdentity(input, logits)

        // 2. Pillar 2: Weighted Keyword, Bigram, & Structural Feature Scoring
        val uniqueTokens = tokenize(input.body).distinct()
        scoreKeywordsAndStructure(input, uniqueTokens, logits)

        // 3. Pillar 3: Historical Interaction Signals
        input.interaction?.let { scoreInteractions(input, it, logits) }

        // 4. Online-Learned Naive Bayes & Learned Sender Priors
        scoreOnlineModel(input.normalizedAddress, uniqueTokens, logits)

        // Strict business-sender constraint: shortcodes/TRAI/alphanumeric headers cannot win PERSONAL
        // even if saved in Contacts, unless the user explicitly overrode the thread to PERSONAL
        val digitsOnly = input.address.filter { it.isDigit() }
        val isHumanSender = input.senderKind == SenderKind.PERSONAL_NUMBER ||
            (input.isSavedContact && digitsOnly.length >= 10 && !input.address.any { it.isLetter() })
        if (!isHumanSender && input.interaction?.userCategoryOverride != SmsCategory.PERSONAL) {
            logits[SmsCategory.PERSONAL] = (logits[SmsCategory.PERSONAL] ?: 0.0) - 9.0
        }

        // Softmax conversion to calibrated probabilities
        val probs = softmax(logits)
        val best = probs.maxByOrNull { it.value }!!
        return MlPrediction(
            category = best.key,
            confidence = best.value,
            scores = probs
        )
    }

    /**
     * Online supervised update: learns token weights and sender affinity when the user
     * reclassifies a thread, blocks a sender, or during background training passes.
     */
    fun trainOnExample(
        normalizedAddress: String,
        body: String,
        targetCategory: SmsCategory,
        weight: Double = 1.0,
        persist: Boolean = true
    ) {
        val tokens = tokenize(body)
        ensureLoaded()
        synchronized(lock) {
            val catTokens = tokenCounts.getOrPut(targetCategory) { mutableMapOf() }
            for (tok in tokens.take(60)) {
                catTokens[tok] = (catTokens[tok] ?: 0.0) + weight
                classTokenTotals[targetCategory] = (classTokenTotals[targetCategory] ?: 0.0) + weight
            }

            if (normalizedAddress.isNotBlank()) {
                val senderMap = senderHistoryWeights.getOrPut(normalizedAddress) { mutableMapOf() }
                senderMap[targetCategory] = (senderMap[targetCategory] ?: 0.0) + weight
            }

            trainedExamplesCount++
            lastTrainedAtMillis = System.currentTimeMillis()
            recomputeVocabSizeLocked()
            if (persist) saveToDiskLocked()
        }
    }

    /**
     * Batch re-training called by the background WorkManager ML service from all
     * user-verified examples (overrides, blocks, starred messages, two-way human chats).
     */
    fun replaceOnlineModel(
        examples: List<Triple<String, String, Pair<SmsCategory, Double>>>
    ) {
        synchronized(lock) {
            isLoaded = true
            SmsCategory.entries.forEach { cat ->
                tokenCounts[cat]?.clear()
                classTokenTotals[cat] = 0.0
            }
            senderHistoryWeights.clear()
            trainedExamplesCount = 0

            for ((normAddr, body, labelAndWeight) in examples) {
                val (cat, weight) = labelAndWeight
                val tokens = tokenize(body)
                val catTokens = tokenCounts.getOrPut(cat) { mutableMapOf() }
                for (tok in tokens.take(60)) {
                    catTokens[tok] = (catTokens[tok] ?: 0.0) + weight
                    classTokenTotals[cat] = (classTokenTotals[cat] ?: 0.0) + weight
                }
                if (normAddr.isNotBlank()) {
                    val senderMap = senderHistoryWeights.getOrPut(normAddr) { mutableMapOf() }
                    senderMap[cat] = (senderMap[cat] ?: 0.0) + weight
                }
                trainedExamplesCount++
            }
            lastTrainedAtMillis = System.currentTimeMillis()
            recomputeVocabSizeLocked()
            saveToDiskLocked()
        }
    }

    private fun recomputeVocabSizeLocked() {
        val vocab = hashSetOf<String>()
        tokenCounts.values.forEach { vocab.addAll(it.keys) }
        cachedVocabSize = vocab.size
    }

    private fun scoreSenderIdentity(input: MlFeatureInput, logits: MutableMap<SmsCategory, Double>) {
        when (input.senderKind) {
            SenderKind.PERSONAL_NUMBER -> {
                add(logits, SmsCategory.PERSONAL, if (input.isSavedContact) 4.6 else 2.2)
                add(logits, SmsCategory.PROMOTIONS, if (input.isSavedContact) -2.4 else -0.4)
                add(logits, SmsCategory.SPAM, if (input.isSavedContact) -3.5 else 0.15)
            }
            SenderKind.TRAI_TRANSACTIONAL -> {
                add(logits, SmsCategory.TRANSACTIONS, 3.2)
                add(logits, SmsCategory.PROMOTIONS, -1.2)
                add(logits, SmsCategory.SPAM, -1.8)
            }
            SenderKind.TRAI_PROMO -> {
                add(logits, SmsCategory.PROMOTIONS, 3.1)
                add(logits, SmsCategory.TRANSACTIONS, -1.5)
                add(logits, SmsCategory.SPAM, 0.45)
            }
            SenderKind.TRAI_SERVICE -> {
                add(logits, SmsCategory.TRANSACTIONS, 1.1)
                add(logits, SmsCategory.PROMOTIONS, 0.9)
                add(logits, SmsCategory.SPAM, -0.8)
            }
            SenderKind.SHORTCODE_OR_BRAND -> {
                add(logits, SmsCategory.PROMOTIONS, 1.1)
                add(logits, SmsCategory.TRANSACTIONS, 0.85)
                add(logits, SmsCategory.SPAM, -0.2)
            }
        }

        if (input.isKnownBank) {
            add(logits, SmsCategory.TRANSACTIONS, 2.1)
            add(logits, SmsCategory.SPAM, -1.4)
        }

        if (SPAM_SENDER_REGEX.containsMatchIn(input.address)) {
            add(logits, SmsCategory.SPAM, 6.5)
        }
    }

    private fun scoreKeywordsAndStructure(
        input: MlFeatureInput,
        tokens: List<String>,
        logits: MutableMap<SmsCategory, Double>
    ) {
        val body = input.body

        // Structured extraction signals (high-precision features)
        if (input.hasOtp) {
            add(logits, SmsCategory.TRANSACTIONS, 6.8)
            add(logits, SmsCategory.PROMOTIONS, -3.5)
            add(logits, SmsCategory.SPAM, -3.5)
        }
        if (input.hasTransaction) {
            add(logits, SmsCategory.TRANSACTIONS, 5.8)
            add(logits, SmsCategory.PROMOTIONS, -3.0)
            add(logits, SmsCategory.SPAM, -2.2)
        }
        if (input.hasReminder) {
            add(logits, SmsCategory.TRANSACTIONS, 3.6)
            add(logits, SmsCategory.PROMOTIONS, -1.8)
        }

        // Explicit carrier/header spam markers or stock-tip pump-and-dump scams
        if (EXPLICIT_SPAM_TAG_REGEX.containsMatchIn(body)) {
            add(logits, SmsCategory.SPAM, 7.0)
        }
        if (STOCK_TIP_SPAM_REGEX.containsMatchIn(body)) {
            add(logits, SmsCategory.SPAM, 6.2)
            add(logits, SmsCategory.TRANSACTIONS, -2.5)
            add(logits, SmsCategory.PROMOTIONS, -1.5)
        }

        // Weighted unigram & bigram log-odds scoring (already deduplicated to prevent single-word flooding)
        for (tok in tokens) {
            val weights = BASE_FEATURE_WEIGHTS[tok] ?: continue
            weights.forEach { (cat, w) -> add(logits, cat, w) }
        }

        // Structural / stylistic features (single pass over characters for punctuation & casing)
        val hasUrl = URL_REGEX.containsMatchIn(body)
        val hasShortLink = SHORT_LINK_REGEX.containsMatchIn(body)
        val hasCurrency = CURRENCY_REGEX.containsMatchIn(body)
        var hasPercent = false
        var exclamationCount = 0
        var letters = 0
        var uppercaseLetters = 0
        for (ch in body) {
            when {
                ch == '%' -> hasPercent = true
                ch == '!' -> exclamationCount++
                ch.isLetter() -> {
                    letters++
                    if (ch.isUpperCase()) uppercaseLetters++
                }
            }
        }
        val uppercaseRatio = if (letters >= 12) uppercaseLetters.toDouble() / letters else 0.0

        if (hasUrl) {
            add(logits, SmsCategory.PROMOTIONS, 0.85)
            add(logits, SmsCategory.PERSONAL, if (input.isSavedContact) -0.1 else -1.1)
            if (input.senderKind == SenderKind.PERSONAL_NUMBER && !input.isSavedContact) {
                add(logits, SmsCategory.SPAM, 0.9)
                // Unsolicited unknown 10-digit mobile number sending a URL + money gain claim = phishing/stock-scam spam
                if (hasCurrency && !input.hasOtp && !input.hasTransaction && !input.hasReminder &&
                    (input.interaction?.outgoingReplyCount ?: 0) == 0
                ) {
                    add(logits, SmsCategory.SPAM, 3.8)
                    add(logits, SmsCategory.PROMOTIONS, -1.5)
                    add(logits, SmsCategory.PERSONAL, -2.0)
                }
            }
        }
        if (hasShortLink) {
            add(logits, SmsCategory.PROMOTIONS, 0.7)
            if (!input.isSavedContact && !input.isKnownBank && input.senderKind != SenderKind.TRAI_TRANSACTIONAL) {
                add(logits, SmsCategory.SPAM, 2.2)
            }
        }
        if (hasPercent) {
            add(logits, SmsCategory.PROMOTIONS, 1.35)
            add(logits, SmsCategory.PERSONAL, -0.8)
        }
        if (hasCurrency && !input.hasTransaction && !input.hasReminder) {
            // Currency mentioned without a verified debit/credit or bill reminder often indicates offers for non-bank senders
            if (input.isKnownBank) {
                add(logits, SmsCategory.TRANSACTIONS, 0.75)
            } else {
                add(logits, SmsCategory.PROMOTIONS, 0.55)
                add(logits, SmsCategory.TRANSACTIONS, 0.35)
            }
        }
        if (exclamationCount >= 2) {
            add(logits, SmsCategory.PROMOTIONS, 0.8)
            add(logits, SmsCategory.SPAM, 0.65)
            add(logits, SmsCategory.TRANSACTIONS, -0.5)
        }
        if (uppercaseRatio > 0.45 && letters > 20) {
            add(logits, SmsCategory.PROMOTIONS, 0.7)
            add(logits, SmsCategory.SPAM, 0.95)
            add(logits, SmsCategory.PERSONAL, -1.0)
        }
        if (body.length in 1..65 && !hasUrl && !hasPercent && !hasCurrency && input.senderKind == SenderKind.PERSONAL_NUMBER) {
            // Short conversational text from a mobile number strongly favors PERSONAL
            add(logits, SmsCategory.PERSONAL, 1.4)
        }
    }

    private fun scoreInteractions(
        input: MlFeatureInput,
        profile: SenderInteractionProfile,
        logits: MutableMap<SmsCategory, Double>
    ) {
        // 1. Two-way replies: if user replied to this sender, it's almost never spam or marketing
        if (profile.hasTwoWayConversation) {
            val replyBoost = (1.8 + ln((profile.outgoingReplyCount + 1).toDouble())).coerceAtMost(4.2)
            if (input.senderKind == SenderKind.PERSONAL_NUMBER || input.isSavedContact) {
                add(logits, SmsCategory.PERSONAL, replyBoost)
            } else {
                add(logits, SmsCategory.TRANSACTIONS, 1.2)
            }
            add(logits, SmsCategory.SPAM, -3.5)
            add(logits, SmsCategory.PROMOTIONS, -2.0)
        }

        // 2. High one-way broadcast volume with low open/read rate -> strong Promo / Spam signal
        if (profile.incomingCount >= 4 && profile.outgoingReplyCount == 0) {
            when {
                profile.readRatio < 0.25 -> {
                    add(logits, SmsCategory.PROMOTIONS, 1.4)
                    add(logits, SmsCategory.SPAM, 0.85)
                    add(logits, SmsCategory.PERSONAL, -1.5)
                }
                profile.readRatio > 0.75 -> {
                    add(logits, SmsCategory.TRANSACTIONS, 0.6)
                    add(logits, SmsCategory.SPAM, -1.0)
                }
            }
        }

        // 3. Starred messages & pins indicate high user value (suppress Spam/Promo)
        if (profile.starredCount > 0) {
            add(logits, SmsCategory.SPAM, -2.6)
            add(logits, SmsCategory.PROMOTIONS, -0.8)
            if (input.senderKind == SenderKind.PERSONAL_NUMBER) {
                add(logits, SmsCategory.PERSONAL, 1.2)
            } else {
                add(logits, SmsCategory.TRANSACTIONS, 1.0)
            }
        }
        if (profile.pinned) {
            add(logits, SmsCategory.SPAM, -3.0)
        }
        if (profile.muted) {
            add(logits, SmsCategory.PROMOTIONS, 0.9)
            add(logits, SmsCategory.SPAM, 0.4)
        }
        if (profile.dismissedOfferCount > 0) {
            add(logits, SmsCategory.PROMOTIONS, 1.5)
        }

        // 4. Explicit user reclassification acts as a strong prior
        profile.userCategoryOverride?.let { overrideCat ->
            add(logits, overrideCat, 5.5)
        }
    }

    private fun scoreOnlineModel(
        normalizedAddress: String,
        uniqueTokens: List<String>,
        logits: MutableMap<SmsCategory, Double>
    ) {
        ensureLoaded()
        synchronized(lock) {
            if (trainedExamplesCount == 0) return

            // A. Learned sender-level history affinity
            val senderCounts = senderHistoryWeights[normalizedAddress]
            if (senderCounts != null && senderCounts.isNotEmpty()) {
                val total = senderCounts.values.sum().coerceAtLeast(1.0)
                for ((cat, cnt) in senderCounts) {
                    val share = cnt / total
                    add(logits, cat, share * 2.8)
                }
            }

            // B. Laplace-smoothed Multinomial Naive Bayes token log-likelihoods (O(1) cached vocabSize)
            val vocabSize = cachedVocabSize.coerceAtLeast(1)
            val alpha = 1.0
            val nbScale = (trainedExamplesCount.toDouble() / 12.0).coerceIn(0.15, 0.85)

            val cappedCount = uniqueTokens.size.coerceAtMost(40)
            if (cappedCount > 0) {
                val nbRaw = mutableMapOf<SmsCategory, Double>()
                for (cat in SmsCategory.entries) {
                    val catTotal = classTokenTotals[cat] ?: 0.0
                    val catMap = tokenCounts[cat] ?: emptyMap()
                    var logSum = 0.0
                    val denom = catTotal + alpha * vocabSize
                    for (i in 0 until cappedCount) {
                        val c = catMap[uniqueTokens[i]] ?: 0.0
                        logSum += ln((c + alpha) / denom)
                    }
                    nbRaw[cat] = logSum / cappedCount.toDouble()
                }
                // Center Naive Bayes log-likelihoods around mean before adding to logits
                val meanNb = nbRaw.values.average()
                for ((cat, value) in nbRaw) {
                    add(logits, cat, (value - meanNb) * nbScale * 2.0)
                }
            }
        }
    }

    private fun tokenize(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val rawWords = text.lowercase()
            .replace(URL_TOKEN_REGEX, " __url__ ")
            .replace(NON_TOKEN_CHAR_REGEX, " ")
            .trim()
            .split(WHITESPACE_REGEX)
            .filter { it.length >= 2 && it !in STOP_WORDS && !it.all { ch -> ch.isDigit() } }

        val result = ArrayList<String>(rawWords.size * 2)
        result.addAll(rawWords)
        for (i in 0 until rawWords.size - 1) {
            result.add("${rawWords[i]}_${rawWords[i + 1]}")
        }
        return result
    }

    private fun softmax(logits: Map<SmsCategory, Double>): Map<SmsCategory, Double> {
        val maxVal = logits.values.maxOrNull() ?: 0.0
        val exps = logits.mapValues { exp((it.value - maxVal).coerceIn(-30.0, 30.0)) }
        val sum = exps.values.sum().coerceAtLeast(1e-9)
        return exps.mapValues { it.value / sum }
    }

    private fun add(map: MutableMap<SmsCategory, Double>, cat: SmsCategory, delta: Double) {
        map[cat] = (map[cat] ?: 0.0) + delta
    }

    private fun modelFile(): File? = context?.let { File(it.filesDir, "sms_ml_model_v1.json") }

    private fun saveToDiskLocked() {
        val file = modelFile() ?: return
        runCatching {
            val root = JSONObject()
            root.put("trainedExamples", trainedExamplesCount)
            root.put("lastTrainedAt", lastTrainedAtMillis)

            val tokensObj = JSONObject()
            for (cat in SmsCategory.entries) {
                val catObj = JSONObject()
                tokenCounts[cat]?.entries
                    ?.sortedByDescending { it.value }
                    ?.take(600)
                    ?.forEach { (tok, cnt) -> catObj.put(tok, cnt) }
                tokensObj.put(cat.name, catObj)
            }
            root.put("tokenCounts", tokensObj)

            val sendersObj = JSONObject()
            senderHistoryWeights.entries.take(500).forEach { (addr, map) ->
                val sObj = JSONObject()
                map.forEach { (cat, cnt) -> sObj.put(cat.name, cnt) }
                sendersObj.put(addr, sObj)
            }
            root.put("senderWeights", sendersObj)

            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString())
            tmp.renameTo(file)
        }
    }

    private fun loadFromDiskLocked() {
        val file = modelFile() ?: return
        if (!file.exists()) return
        runCatching {
            val root = JSONObject(file.readText())
            trainedExamplesCount = root.optInt("trainedExamples", 0)
            lastTrainedAtMillis = root.optLong("lastTrainedAt", 0L)

            val tokensObj = root.optJSONObject("tokenCounts")
            if (tokensObj != null) {
                for (cat in SmsCategory.entries) {
                    val catObj = tokensObj.optJSONObject(cat.name) ?: continue
                    val catMap = tokenCounts.getOrPut(cat) { mutableMapOf() }
                    var total = 0.0
                    val keys = catObj.keys()
                    while (keys.hasNext()) {
                        val tok = keys.next()
                        val v = catObj.optDouble(tok, 0.0)
                        if (v > 0.0) {
                            catMap[tok] = v
                            total += v
                        }
                    }
                    classTokenTotals[cat] = total
                }
            }

            val sendersObj = root.optJSONObject("senderWeights")
            if (sendersObj != null) {
                val addrs = sendersObj.keys()
                while (addrs.hasNext()) {
                    val addr = addrs.next()
                    val sObj = sendersObj.optJSONObject(addr) ?: continue
                    val sMap = senderHistoryWeights.getOrPut(addr) { mutableMapOf() }
                    for (cat in SmsCategory.entries) {
                        val v = sObj.optDouble(cat.name, 0.0)
                        if (v > 0.0) sMap[cat] = v
                    }
                }
            }
            recomputeVocabSizeLocked()
        }
    }

    companion object {
        private val URL_TOKEN_REGEX = Regex("https?://\\S+")
        private val NON_TOKEN_CHAR_REGEX = Regex("[^a-z0-9₹\$%]+")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val URL_REGEX = Regex("(https?://|www\\.)", RegexOption.IGNORE_CASE)
        private val SHORT_LINK_REGEX = Regex("\\b(bit\\.ly|tinyurl\\.com|t\\.ly|rb\\.gy|cutt\\.ly|shorturl\\.at|wa\\.me|tiny\\.cc)/", RegexOption.IGNORE_CASE)
        private val CURRENCY_REGEX = Regex("(?:₹|Rs\\.?|INR\\.?|\\$|USD|€|£)\\s*[0-9]", RegexOption.IGNORE_CASE)
        private val EXPLICIT_SPAM_TAG_REGEX = Regex(
            "(?:^|\\s|\\[|\\()(?:suspected\\s+spam|potential\\s+spam|likely\\s+spam|spam\\s+alert|spam\\b|\\[spam\\]|spam:)",
            RegexOption.IGNORE_CASE
        )
        private val SPAM_SENDER_REGEX = Regex("(spam|scam|fraud|loanbot|betting|rummy|casino)", RegexOption.IGNORE_CASE)
        private val STOCK_TIP_SPAM_REGEX = Regex(
            "\\b(buy\\s+\\d+\\s+qty\\b|nse\\s+cash\\s+above|target\\s+sure\\s+shot|stoploss\\s+(?:rs\\.?|₹)?\\s*\\d+|sure\\s+shot\\s+(?:rs\\.?|₹|target|tips))\\b",
            RegexOption.IGNORE_CASE
        )

        private val STOP_WORDS = setOf(
            "the", "and", "for", "your", "you", "with", "from", "this", "that", "have", "has",
            "are", "was", "were", "will", "can", "all", "our", "not", "but", "into", "been",
            "dear", "sir", "madam", "hello", "hi", "please", "thank", "thanks", "regards"
        )

        /**
         * Pre-trained multi-class log-odds feature weights (unigrams + bigrams).
         * Weighted combinations prevent single-word false positives (e.g. a promo word in a bank receipt).
         */
        private val BASE_FEATURE_WEIGHTS: Map<String, Map<SmsCategory, Double>> = mapOf(
            // --- SPAM & PHISHING FEATURES ---
            "lottery" to mapOf(SmsCategory.SPAM to 3.4, SmsCategory.PROMOTIONS to -0.5),
            "jackpot" to mapOf(SmsCategory.SPAM to 3.4),
            "rummy" to mapOf(SmsCategory.SPAM to 3.2, SmsCategory.PROMOTIONS to 0.4),
            "teen_patti" to mapOf(SmsCategory.SPAM to 3.5),
            "casino" to mapOf(SmsCategory.SPAM to 3.2),
            "betting" to mapOf(SmsCategory.SPAM to 3.2),
            "free_spins" to mapOf(SmsCategory.SPAM to 3.0),
            "real_cash" to mapOf(SmsCategory.SPAM to 2.6, SmsCategory.PROMOTIONS to 0.5),
            "lucky_draw" to mapOf(SmsCategory.SPAM to 3.0),
            "claim_prize" to mapOf(SmsCategory.SPAM to 3.6),
            "kyc_expired" to mapOf(SmsCategory.SPAM to 3.8),
            "kyc_suspended" to mapOf(SmsCategory.SPAM to 3.8),
            "kyc_blocked" to mapOf(SmsCategory.SPAM to 3.8),
            "pan_immediately" to mapOf(SmsCategory.SPAM to 3.6),
            "be_blocked" to mapOf(SmsCategory.SPAM to 2.8),
            "be_suspended" to mapOf(SmsCategory.SPAM to 2.6),
            "be_disconnected" to mapOf(SmsCategory.SPAM to 2.8),
            "work_from" to mapOf(SmsCategory.SPAM to 2.2),
            "part_time" to mapOf(SmsCategory.SPAM to 2.3),
            "earn_daily" to mapOf(SmsCategory.SPAM to 3.2),
            "per_day" to mapOf(SmsCategory.SPAM to 1.8),
            "without_cibil" to mapOf(SmsCategory.SPAM to 3.5),
            "low_cibil" to mapOf(SmsCategory.SPAM to 3.2),
            "sure_shot" to mapOf(SmsCategory.SPAM to 3.4, SmsCategory.TRANSACTIONS to -1.5),
            "stoploss" to mapOf(SmsCategory.SPAM to 3.4, SmsCategory.TRANSACTIONS to -1.5),
            "nse_cash" to mapOf(SmsCategory.SPAM to 3.2, SmsCategory.TRANSACTIONS to -1.2),
            "intraday_tips" to mapOf(SmsCategory.SPAM to 3.2),
            "stock_tips" to mapOf(SmsCategory.SPAM to 3.0),
            "multibagger" to mapOf(SmsCategory.SPAM to 2.8),
            "instant_loan" to mapOf(SmsCategory.SPAM to 2.1, SmsCategory.PROMOTIONS to 1.2),
            "personal_loan" to mapOf(SmsCategory.PROMOTIONS to 1.8, SmsCategory.SPAM to 1.2),
            "pre_approved" to mapOf(SmsCategory.PROMOTIONS to 2.2, SmsCategory.SPAM to 1.1, SmsCategory.TRANSACTIONS to -1.2),
            "preapproved" to mapOf(SmsCategory.PROMOTIONS to 2.2, SmsCategory.SPAM to 1.1, SmsCategory.TRANSACTIONS to -1.2),
            "congratulations" to mapOf(SmsCategory.SPAM to 1.5, SmsCategory.PROMOTIONS to 1.3),
            "won" to mapOf(SmsCategory.SPAM to 1.8, SmsCategory.PROMOTIONS to 0.7),
            "whatsapp" to mapOf(SmsCategory.SPAM to 1.3, SmsCategory.PROMOTIONS to 0.7),
            "urgent" to mapOf(SmsCategory.SPAM to 1.1),
            "unclaimed" to mapOf(SmsCategory.SPAM to 2.5),
            "spam" to mapOf(SmsCategory.SPAM to 4.5),

            // --- PROMOTIONS & MARKETING FEATURES ---
            "discount" to mapOf(SmsCategory.PROMOTIONS to 2.4, SmsCategory.TRANSACTIONS to -0.4),
            "coupon" to mapOf(SmsCategory.PROMOTIONS to 2.5, SmsCategory.TRANSACTIONS to -0.5),
            "voucher" to mapOf(SmsCategory.PROMOTIONS to 2.2),
            "promo" to mapOf(SmsCategory.PROMOTIONS to 2.4),
            "sale" to mapOf(SmsCategory.PROMOTIONS to 2.0),
            "mega_sale" to mapOf(SmsCategory.PROMOTIONS to 2.9),
            "flash_sale" to mapOf(SmsCategory.PROMOTIONS to 2.9),
            "festive_sale" to mapOf(SmsCategory.PROMOTIONS to 2.9),
            "black_friday" to mapOf(SmsCategory.PROMOTIONS to 2.8, SmsCategory.TRANSACTIONS to -1.0),
            "trial_point" to mapOf(SmsCategory.PROMOTIONS to 2.8, SmsCategory.TRANSACTIONS to -1.0),
            "trial_points" to mapOf(SmsCategory.PROMOTIONS to 2.8, SmsCategory.TRANSACTIONS to -1.0),
            "bonus_points" to mapOf(SmsCategory.PROMOTIONS to 2.8, SmsCategory.TRANSACTIONS to -1.0),
            "reward_points" to mapOf(SmsCategory.PROMOTIONS to 2.2, SmsCategory.TRANSACTIONS to -0.6),
            "next_purchase" to mapOf(SmsCategory.PROMOTIONS to 2.6, SmsCategory.TRANSACTIONS to -1.2),
            "limited_drop" to mapOf(SmsCategory.PROMOTIONS to 2.5, SmsCategory.TRANSACTIONS to -0.8),
            "book_packages" to mapOf(SmsCategory.PROMOTIONS to 3.4, SmsCategory.TRANSACTIONS to -2.2),
            "reasonable_rates" to mapOf(SmsCategory.PROMOTIONS to 2.6, SmsCategory.TRANSACTIONS to -1.5),
            "irctctourism" to mapOf(SmsCategory.PROMOTIONS to 3.5, SmsCategory.TRANSACTIONS to -2.5),
            "try_now" to mapOf(SmsCategory.PROMOTIONS to 2.3),
            "shop_now" to mapOf(SmsCategory.PROMOTIONS to 2.7),
            "order_now" to mapOf(SmsCategory.PROMOTIONS to 2.4),
            "buy_now" to mapOf(SmsCategory.PROMOTIONS to 2.5),
            "book_now" to mapOf(SmsCategory.PROMOTIONS to 2.2),
            "apply_now" to mapOf(SmsCategory.PROMOTIONS to 2.4, SmsCategory.SPAM to 0.6),
            "avail_now" to mapOf(SmsCategory.PROMOTIONS to 2.4),
            "grab_now" to mapOf(SmsCategory.PROMOTIONS to 2.5),
            "use_code" to mapOf(SmsCategory.PROMOTIONS to 2.8, SmsCategory.TRANSACTIONS to -0.6),
            "flat" to mapOf(SmsCategory.PROMOTIONS to 1.4),
            "cashback" to mapOf(SmsCategory.PROMOTIONS to 1.9),
            "exclusive" to mapOf(SmsCategory.PROMOTIONS to 1.8),
            "limited_period" to mapOf(SmsCategory.PROMOTIONS to 2.4),
            "limited_time" to mapOf(SmsCategory.PROMOTIONS to 2.3),
            "hurry" to mapOf(SmsCategory.PROMOTIONS to 2.1, SmsCategory.SPAM to 0.4),
            "unsubscribe" to mapOf(SmsCategory.PROMOTIONS to 2.7),
            "reply_stop" to mapOf(SmsCategory.PROMOTIONS to 2.6),
            "opt_out" to mapOf(SmsCategory.PROMOTIONS to 2.5),
            "refer_earn" to mapOf(SmsCategory.PROMOTIONS to 2.5),
            "new_launch" to mapOf(SmsCategory.PROMOTIONS to 2.2),
            "festive" to mapOf(SmsCategory.PROMOTIONS to 1.7),
            "offer" to mapOf(SmsCategory.PROMOTIONS to 1.6),
            "deals" to mapOf(SmsCategory.PROMOTIONS to 1.9),
            "upgrade" to mapOf(SmsCategory.PROMOTIONS to 1.3),
            "emi_starts" to mapOf(SmsCategory.PROMOTIONS to 2.2),
            "zero_down" to mapOf(SmsCategory.PROMOTIONS to 2.2),
            "test_drive" to mapOf(SmsCategory.PROMOTIONS to 2.4),
            "webinar" to mapOf(SmsCategory.PROMOTIONS to 2.0),
            "bhk" to mapOf(SmsCategory.PROMOTIONS to 2.2, SmsCategory.SPAM to 0.8),

            // --- TRANSACTIONS, OTP, BILLS & SERVICE FEATURES ---
            "debited" to mapOf(SmsCategory.TRANSACTIONS to 3.4, SmsCategory.PROMOTIONS to -1.5, SmsCategory.SPAM to -1.5),
            "credited" to mapOf(SmsCategory.TRANSACTIONS to 3.3, SmsCategory.PROMOTIONS to -1.2, SmsCategory.SPAM to -1.2),
            "withdrawn" to mapOf(SmsCategory.TRANSACTIONS to 3.2),
            "deducted" to mapOf(SmsCategory.TRANSACTIONS to 2.8),
            "upi" to mapOf(SmsCategory.TRANSACTIONS to 2.8, SmsCategory.PROMOTIONS to -1.2),
            "by_upi" to mapOf(SmsCategory.TRANSACTIONS to 3.6, SmsCategory.PROMOTIONS to -2.0, SmsCategory.SPAM to -1.5),
            "via_upi" to mapOf(SmsCategory.TRANSACTIONS to 3.6, SmsCategory.PROMOTIONS to -2.0, SmsCategory.SPAM to -1.5),
            "txn" to mapOf(SmsCategory.TRANSACTIONS to 3.2, SmsCategory.PROMOTIONS to -1.6, SmsCategory.SPAM to -1.0),
            "bank_card" to mapOf(SmsCategory.TRANSACTIONS to 2.8, SmsCategory.PROMOTIONS to -1.2),
            "block_cc" to mapOf(SmsCategory.TRANSACTIONS to 3.4, SmsCategory.PROMOTIONS to -2.0, SmsCategory.SPAM to -1.2),
            "not_you" to mapOf(SmsCategory.TRANSACTIONS to 2.2, SmsCategory.PROMOTIONS to -1.2),
            "vpa" to mapOf(SmsCategory.TRANSACTIONS to 2.5),
            "neft" to mapOf(SmsCategory.TRANSACTIONS to 3.0),
            "imps" to mapOf(SmsCategory.TRANSACTIONS to 3.0),
            "rtgs" to mapOf(SmsCategory.TRANSACTIONS to 3.0),
            "utr" to mapOf(SmsCategory.TRANSACTIONS to 2.6),
            "avl_bal" to mapOf(SmsCategory.TRANSACTIONS to 3.2),
            "available_balance" to mapOf(SmsCategory.TRANSACTIONS to 3.2),
            "wallet_balance" to mapOf(SmsCategory.TRANSACTIONS to 3.0),
            "fund_bal" to mapOf(SmsCategory.TRANSACTIONS to 3.8, SmsCategory.PROMOTIONS to -2.2, SmsCategory.SPAM to -1.4),
            "securities_bal" to mapOf(SmsCategory.TRANSACTIONS to 3.8, SmsCategory.PROMOTIONS to -2.2, SmsCategory.SPAM to -1.4),
            "pms_bal" to mapOf(SmsCategory.TRANSACTIONS to 3.2, SmsCategory.PROMOTIONS to -1.6),
            "broker" to mapOf(SmsCategory.TRANSACTIONS to 2.6, SmsCategory.PROMOTIONS to -1.4),
            "nsesms" to mapOf(SmsCategory.TRANSACTIONS to 3.2, SmsCategory.PROMOTIONS to -1.8),
            "bsesms" to mapOf(SmsCategory.TRANSACTIONS to 3.2, SmsCategory.PROMOTIONS to -1.8),
            "mcxsms" to mapOf(SmsCategory.TRANSACTIONS to 3.2, SmsCategory.PROMOTIONS to -1.8),
            "balance" to mapOf(SmsCategory.TRANSACTIONS to 1.9),
            "statement" to mapOf(SmsCategory.TRANSACTIONS to 2.3),
            "invoice" to mapOf(SmsCategory.TRANSACTIONS to 2.4),
            "receipt" to mapOf(SmsCategory.TRANSACTIONS to 2.3),
            "otp" to mapOf(SmsCategory.TRANSACTIONS to 3.4, SmsCategory.PROMOTIONS to -1.5),
            "verification_code" to mapOf(SmsCategory.TRANSACTIONS to 3.5, SmsCategory.PROMOTIONS to -1.5),
            "confirmation_pin" to mapOf(SmsCategory.TRANSACTIONS to 3.2),
            "passcode" to mapOf(SmsCategory.TRANSACTIONS to 3.0),
            "autopay" to mapOf(SmsCategory.TRANSACTIONS to 2.8, SmsCategory.PROMOTIONS to -1.4),
            "mandate" to mapOf(SmsCategory.TRANSACTIONS to 3.0, SmsCategory.PROMOTIONS to -1.5),
            "e_mandate" to mapOf(SmsCategory.TRANSACTIONS to 3.6, SmsCategory.PROMOTIONS to -2.0),
            "sihub" to mapOf(SmsCategory.TRANSACTIONS to 3.6, SmsCategory.PROMOTIONS to -2.0),
            "cardholder" to mapOf(SmsCategory.TRANSACTIONS to 2.8, SmsCategory.PROMOTIONS to -1.4),
            "card_ending" to mapOf(SmsCategory.TRANSACTIONS to 3.2, SmsCategory.PROMOTIONS to -1.8),
            "payment_due" to mapOf(SmsCategory.TRANSACTIONS to 3.2, SmsCategory.PROMOTIONS to -1.6),
            "due_on" to mapOf(SmsCategory.TRANSACTIONS to 2.8, SmsCategory.PROMOTIONS to -1.5),
            "be_processed" to mapOf(SmsCategory.TRANSACTIONS to 2.2, SmsCategory.PROMOTIONS to -1.0),
            "your_approval" to mapOf(SmsCategory.TRANSACTIONS to 2.4, SmsCategory.PROMOTIONS to -1.2),
            "standing_instruction" to mapOf(SmsCategory.TRANSACTIONS to 3.2, SmsCategory.PROMOTIONS to -1.6),
            "broking_debit" to mapOf(SmsCategory.TRANSACTIONS to 3.2),
            "traded_value" to mapOf(SmsCategory.TRANSACTIONS to 3.8, SmsCategory.PROMOTIONS to -1.8),
            "trade_value" to mapOf(SmsCategory.TRANSACTIONS to 4.0, SmsCategory.PROMOTIONS to -2.2, SmsCategory.SPAM to -1.2),
            "fo_trade" to mapOf(SmsCategory.TRANSACTIONS to 4.0, SmsCategory.PROMOTIONS to -2.2),
            "fao_bill" to mapOf(SmsCategory.TRANSACTIONS to 4.2, SmsCategory.PROMOTIONS to -2.4, SmsCategory.SPAM to -1.5),
            "nse_fao" to mapOf(SmsCategory.TRANSACTIONS to 4.2, SmsCategory.PROMOTIONS to -2.4, SmsCategory.SPAM to -1.5),
            "bill_dated" to mapOf(SmsCategory.TRANSACTIONS to 3.4, SmsCategory.PROMOTIONS to -1.8),
            "registered_email" to mapOf(SmsCategory.TRANSACTIONS to 2.8, SmsCategory.PROMOTIONS to -1.4),
            "iiflcs" to mapOf(SmsCategory.TRANSACTIONS to 2.8, SmsCategory.PROMOTIONS to -1.4),
            "iifl" to mapOf(SmsCategory.TRANSACTIONS to 2.4, SmsCategory.PROMOTIONS to -1.2),
            "nse" to mapOf(SmsCategory.TRANSACTIONS to 2.6, SmsCategory.PROMOTIONS to -1.2),
            "bse" to mapOf(SmsCategory.TRANSACTIONS to 2.6, SmsCategory.PROMOTIONS to -1.2),
            "mcx" to mapOf(SmsCategory.TRANSACTIONS to 2.6, SmsCategory.PROMOTIONS to -1.2),
            "executed_trades" to mapOf(SmsCategory.TRANSACTIONS to 4.2, SmsCategory.PROMOTIONS to -2.2, SmsCategory.SPAM to -1.5),
            "executed_trade" to mapOf(SmsCategory.TRANSACTIONS to 4.0, SmsCategory.PROMOTIONS to -2.0, SmsCategory.SPAM to -1.2),
            "client_code" to mapOf(SmsCategory.TRANSACTIONS to 3.6, SmsCategory.PROMOTIONS to -2.0),
            "trade_date" to mapOf(SmsCategory.TRANSACTIONS to 3.6, SmsCategory.PROMOTIONS to -2.0),
            "contract_note" to mapOf(SmsCategory.TRANSACTIONS to 4.0, SmsCategory.PROMOTIONS to -2.2),
            "trade_confirmation" to mapOf(SmsCategory.TRANSACTIONS to 4.0, SmsCategory.PROMOTIONS to -2.2),
            "trades" to mapOf(SmsCategory.TRANSACTIONS to 2.2, SmsCategory.PROMOTIONS to -1.0),
            "jmfs" to mapOf(SmsCategory.TRANSACTIONS to 2.4, SmsCategory.PROMOTIONS to -1.2),
            "brokerage" to mapOf(SmsCategory.TRANSACTIONS to 2.4, SmsCategory.PROMOTIONS to -1.0),
            "holding_statement" to mapOf(SmsCategory.TRANSACTIONS to 3.4, SmsCategory.PROMOTIONS to -1.8),
            "margin_shortfall" to mapOf(SmsCategory.TRANSACTIONS to 3.6, SmsCategory.PROMOTIONS to -1.8),
            "stock_exchange" to mapOf(SmsCategory.TRANSACTIONS to 3.2, SmsCategory.PROMOTIONS to -1.2),
            "cibil" to mapOf(SmsCategory.TRANSACTIONS to 3.8, SmsCategory.PROMOTIONS to -1.8),
            "credit_score" to mapOf(SmsCategory.TRANSACTIONS to 2.8, SmsCategory.PROMOTIONS to -1.0),
            "prescription" to mapOf(SmsCategory.TRANSACTIONS to 3.4, SmsCategory.PROMOTIONS to -1.5),
            "pickup_reminder" to mapOf(SmsCategory.TRANSACTIONS to 3.6, SmsCategory.PROMOTIONS to -1.8),
            "return_pick" to mapOf(SmsCategory.TRANSACTIONS to 3.0, SmsCategory.PROMOTIONS to -1.2),
            "paypal" to mapOf(SmsCategory.TRANSACTIONS to 3.2, SmsCategory.PROMOTIONS to -1.5),
            "kyc" to mapOf(SmsCategory.TRANSACTIONS to 2.4, SmsCategory.PROMOTIONS to -0.8),
            "account_confirmation" to mapOf(SmsCategory.TRANSACTIONS to 3.4, SmsCategory.PROMOTIONS to -1.5),
            "outstanding" to mapOf(SmsCategory.TRANSACTIONS to 2.2),
            "demat" to mapOf(SmsCategory.TRANSACTIONS to 2.8),
            "cdsl" to mapOf(SmsCategory.TRANSACTIONS to 3.0),
            "nsdl" to mapOf(SmsCategory.TRANSACTIONS to 3.0),
            "folio" to mapOf(SmsCategory.TRANSACTIONS to 2.5),
            "mutual_fund" to mapOf(SmsCategory.TRANSACTIONS to 2.4),
            "sip" to mapOf(SmsCategory.TRANSACTIONS to 2.2),
            "emi" to mapOf(SmsCategory.TRANSACTIONS to 1.6),
            "recharge" to mapOf(SmsCategory.TRANSACTIONS to 2.1),
            "shipment" to mapOf(SmsCategory.TRANSACTIONS to 2.8),
            "dispatched" to mapOf(SmsCategory.TRANSACTIONS to 2.7),
            "delivered" to mapOf(SmsCategory.TRANSACTIONS to 2.5),
            "delivery" to mapOf(SmsCategory.TRANSACTIONS to 1.8),
            "parcel" to mapOf(SmsCategory.TRANSACTIONS to 2.6),
            "tracking" to mapOf(SmsCategory.TRANSACTIONS to 2.2),
            "pnr" to mapOf(SmsCategory.TRANSACTIONS to 3.1),
            "flight" to mapOf(SmsCategory.TRANSACTIONS to 2.3),
            "boarding" to mapOf(SmsCategory.TRANSACTIONS to 2.6),
            "irctc" to mapOf(SmsCategory.TRANSACTIONS to 3.0),
            "pucc" to mapOf(SmsCategory.TRANSACTIONS to 3.0),
            "fastag" to mapOf(SmsCategory.TRANSACTIONS to 2.9),
            "challan" to mapOf(SmsCategory.TRANSACTIONS to 2.8),
            "appointment" to mapOf(SmsCategory.TRANSACTIONS to 2.2),
            "password" to mapOf(SmsCategory.TRANSACTIONS to 2.4),

            // --- PERSONAL CONVERSATIONAL FEATURES ---
            "call_me" to mapOf(SmsCategory.PERSONAL to 2.4, SmsCategory.PROMOTIONS to -1.0),
            "reach" to mapOf(SmsCategory.PERSONAL to 1.5),
            "reached" to mapOf(SmsCategory.PERSONAL to 2.1),
            "home" to mapOf(SmsCategory.PERSONAL to 1.2),
            "dinner" to mapOf(SmsCategory.PERSONAL to 2.2),
            "lunch" to mapOf(SmsCategory.PERSONAL to 2.2),
            "tomorrow" to mapOf(SmsCategory.PERSONAL to 1.2),
            "meeting" to mapOf(SmsCategory.PERSONAL to 1.3),
            "sorry" to mapOf(SmsCategory.PERSONAL to 1.8),
            "okay" to mapOf(SmsCategory.PERSONAL to 2.2),
            "ok" to mapOf(SmsCategory.PERSONAL to 1.8),
            "coming" to mapOf(SmsCategory.PERSONAL to 1.9),
            "where" to mapOf(SmsCategory.PERSONAL to 1.5),
            "let_me" to mapOf(SmsCategory.PERSONAL to 1.6),
            "talk" to mapOf(SmsCategory.PERSONAL to 1.6),
            "happy_birthday" to mapOf(SmsCategory.PERSONAL to 2.8)
        )
    }
}
