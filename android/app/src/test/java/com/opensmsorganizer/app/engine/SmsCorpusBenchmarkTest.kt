package com.opensmsorganizer.app.engine

import com.opensmsorganizer.app.data.ReminderType
import com.opensmsorganizer.app.data.SmsCategory
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.abs

/**
 * Automated regression benchmark evaluating SmsIntelligenceEngine + SmsMlClassifier across a
 * curated corpus of real-world Indian & global SMS templates (src/test/resources/sms_corpus_benchmark.json).
 *
 * Covers UPI & bank debits, RuPay-on-UPI cards, credits/refunds, credit card & utility bill
 * e-statements, brokerage/demat/depository alerts (CDSL/NSDL/NSE/BSE/IIFL/JMFS/Zerodha/CAMS),
 * OTPs & OTP negative traps, travel/delivery notices, offers/promotions, spam/scams, and personal chats.
 */
class SmsCorpusBenchmarkTest {

    private val fixedNow = 1_765_700_000_000L

    @Test
    fun benchmarkCorpus_passesAllCategorizationAndExtractionAssertions() {
        val stream = javaClass.classLoader?.getResourceAsStream("sms_corpus_benchmark.json")
            ?: error("Missing test resource: sms_corpus_benchmark.json")
        val rawJson = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val cases = parseBenchmarkCases(rawJson)
        if (cases.size < 80) {
            fail("Expected at least 80 benchmark SMS cases, found ${cases.size}")
        }

        val failures = mutableListOf<String>()

        cases.forEachIndexed { idx, tc ->
            val interaction = if (tc.promoHeavyHistory) {
                SenderInteractionProfile(
                    normalizedAddress = SmsIntelligenceEngine.normalizeAddress(tc.address),
                    incomingCount = 20,
                    outgoingReplyCount = 0,
                    readIncomingCount = 2,
                    dismissedOfferCount = 3
                )
            } else null

            val result = SmsIntelligenceEngine.analyze(
                smsId = 10_000L + idx,
                address = tc.address,
                senderName = tc.senderName,
                body = tc.body,
                timestamp = fixedNow,
                isSavedContact = tc.isSavedContact,
                interactionProfile = interaction
            )
            val meta = result.metaEntity
            val caseErrors = mutableListOf<String>()

            if (result.category != tc.expectedCategory) {
                caseErrors.add("category expected=${tc.expectedCategory} actual=${result.category}")
            }
            if (tc.hasExpectedOtp && result.otp?.code != tc.expectedOtp) {
                caseErrors.add("otp expected=${tc.expectedOtp} actual=${result.otp?.code}")
            }
            if (tc.hasExpectedTxnType && meta.txnType != tc.expectedTxnType) {
                caseErrors.add("txnType expected=${tc.expectedTxnType} actual=${meta.txnType}")
            }
            if (tc.hasExpectedTxnAmount) {
                val exp = tc.expectedTxnAmount
                val act = meta.txnAmount
                val mismatch = (exp == null && act != null) ||
                    (exp != null && (act == null || abs(exp - act) > 0.01))
                if (mismatch) {
                    caseErrors.add("txnAmount expected=$exp actual=$act")
                }
            }
            if (tc.expectedTxnBalance != null) {
                val act = meta.txnBalance
                if (act == null || abs(tc.expectedTxnBalance - act) > 0.01) {
                    caseErrors.add("txnBalance expected=${tc.expectedTxnBalance} actual=$act")
                }
            }
            if (tc.expectedTxnMask != null && meta.txnAccountMask != tc.expectedTxnMask) {
                caseErrors.add("txnMask expected=${tc.expectedTxnMask} actual=${meta.txnAccountMask}")
            }
            if (tc.expectedTxnMerchant != null &&
                !tc.expectedTxnMerchant.equals(meta.txnMerchant, ignoreCase = true)
            ) {
                caseErrors.add("txnMerchant expected=${tc.expectedTxnMerchant} actual=${meta.txnMerchant}")
            }
            if (tc.hasExpectedReminderType && meta.reminderType != tc.expectedReminderType) {
                caseErrors.add("reminderType expected=${tc.expectedReminderType} actual=${meta.reminderType}")
            }
            if (tc.expectedReminderAmount != null) {
                val act = meta.reminderAmount
                if (act == null || abs(tc.expectedReminderAmount - act) > 0.01) {
                    caseErrors.add("reminderAmount expected=${tc.expectedReminderAmount} actual=$act")
                }
            }
            if (tc.expectOffer != null) {
                val hasOffer = !meta.offerDiscount.isNullOrBlank() || !meta.offerCode.isNullOrBlank()
                if (hasOffer != tc.expectOffer) {
                    caseErrors.add(
                        "offer expected=${tc.expectOffer} actual=$hasOffer " +
                            "(discount=${meta.offerDiscount}, code=${meta.offerCode})"
                    )
                }
            }

            if (caseErrors.isNotEmpty()) {
                failures.add("[${tc.id} | ${tc.group} | ${tc.address}] ${caseErrors.joinToString("; ")}")
            }
        }

        if (failures.isNotEmpty()) {
            fail(
                "SMS Benchmark failed ${failures.size}/${cases.size} cases:\n" +
                    failures.joinToString("\n")
            )
        }
    }

    private data class BenchmarkCase(
        val id: String,
        val group: String,
        val address: String,
        val senderName: String?,
        val isSavedContact: Boolean,
        val promoHeavyHistory: Boolean,
        val body: String,
        val expectedCategory: SmsCategory,
        val hasExpectedOtp: Boolean,
        val expectedOtp: String?,
        val hasExpectedTxnType: Boolean,
        val expectedTxnType: String?,
        val hasExpectedTxnAmount: Boolean,
        val expectedTxnAmount: Double?,
        val expectedTxnBalance: Double?,
        val expectedTxnMask: String?,
        val expectedTxnMerchant: String?,
        val hasExpectedReminderType: Boolean,
        val expectedReminderType: ReminderType?,
        val expectedReminderAmount: Double?,
        val expectOffer: Boolean?
    )

    @Suppress("UNCHECKED_CAST")
    private fun parseBenchmarkCases(json: String): List<BenchmarkCase> {
        val root = MinimalJsonParser(json).parseValue() as List<Map<String, Any?>>
        return root.map { obj ->
            BenchmarkCase(
                id = obj["id"] as String,
                group = obj["group"] as String,
                address = obj["address"] as String,
                senderName = obj["senderName"] as? String,
                isSavedContact = (obj["isSavedContact"] as? Boolean) ?: false,
                promoHeavyHistory = (obj["promoHeavyHistory"] as? Boolean) ?: false,
                body = obj["body"] as String,
                expectedCategory = SmsCategory.valueOf(obj["expectedCategory"] as String),
                hasExpectedOtp = obj.containsKey("expectedOtp"),
                expectedOtp = obj["expectedOtp"] as? String,
                hasExpectedTxnType = obj.containsKey("expectedTxnType"),
                expectedTxnType = obj["expectedTxnType"] as? String,
                hasExpectedTxnAmount = obj.containsKey("expectedTxnAmount"),
                expectedTxnAmount = (obj["expectedTxnAmount"] as? Number)?.toDouble(),
                expectedTxnBalance = (obj["expectedTxnBalance"] as? Number)?.toDouble(),
                expectedTxnMask = obj["expectedTxnMask"] as? String,
                expectedTxnMerchant = obj["expectedTxnMerchant"] as? String,
                hasExpectedReminderType = obj.containsKey("expectedReminderType"),
                expectedReminderType = (obj["expectedReminderType"] as? String)?.let { ReminderType.valueOf(it) },
                expectedReminderAmount = (obj["expectedReminderAmount"] as? Number)?.toDouble(),
                expectOffer = obj["expectOffer"] as? Boolean
            )
        }
    }

    /** Zero-dependency RFC 8259 JSON parser for pure JVM unit tests (avoids Android org.json stubs). */
    private class MinimalJsonParser(private val s: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) error("Unexpected end of JSON")
            return when (s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> consume("true", true)
                'f' -> consume("false", false)
                'n' -> consume("null", null)
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                require(s[pos] == ':') { "Expected ':' at $pos" }
                pos++
                map[key] = parseValue()
                skipWs()
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> error("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWs()
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> error("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        val esc = s[pos++]
                        when (esc) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = s.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> error("Invalid escape \\$esc at $pos")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            error("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && (s[pos].isDigit() || s[pos] == '.' || s[pos] == 'e' || s[pos] == 'E' || s[pos] == '+' || s[pos] == '-')) {
                pos++
            }
            val raw = s.substring(start, pos)
            return if (raw.contains('.') || raw.contains('e', true)) raw.toDouble() else raw.toLong()
        }

        private fun <T> consume(literal: String, value: T): T {
            require(s.startsWith(literal, pos)) { "Expected $literal at $pos" }
            pos += literal.length
            return value
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }
    }
}
