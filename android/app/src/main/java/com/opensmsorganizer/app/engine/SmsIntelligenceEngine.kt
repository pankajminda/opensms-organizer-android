package com.opensmsorganizer.app.engine

import com.opensmsorganizer.app.data.CustomRuleEntity
import com.opensmsorganizer.app.data.ParsedSmsMetaEntity
import com.opensmsorganizer.app.data.ReminderType
import com.opensmsorganizer.app.data.SmsCategory

data class ExtractedOtp(val code: String, val expiresAt: Long)

data class AnalyzedSmsResult(
    val smsId: Long,
    val normalizedAddress: String,
    val senderName: String,
    val category: SmsCategory,
    val otp: ExtractedOtp?,
    val metaEntity: ParsedSmsMetaEntity
)

enum class SenderKind {
    PERSONAL_NUMBER,
    TRAI_PROMO,
    TRAI_TRANSACTIONAL,
    TRAI_SERVICE,
    SHORTCODE_OR_BRAND
}

/**
 * 100% On-Device SMS Classification & Extraction Engine.
 * Strict sender-aware classification:
 * - PERSONAL: Only real human phone numbers (especially saved contacts) with non-spam, non-transactional, non-promo content.
 * - TRANSACTIONS: Bank/UPI debits & credits, OTPs, bills, travel PNRs, deliveries, wallet/account/demat/gov alerts, -T/-G/160xxx senders.
 * - PROMOTIONS: Marketing offers, coupons, sales, -P/140xxx telemarketers, and non-transactional brand/shortcode blasts.
 * - SPAM: Explicit [SPAM]/carrier-tagged spam, scams, phishing, gambling/rummy/betting, fake jobs, and unsolicited loan/short-link spam.
 */
object SmsIntelligenceEngine {

    /** Increment whenever classification/extraction logic improves so cached Room rows auto-reparse once. */
    const val PARSER_VERSION = 21

    private val bankPatterns = listOf(
        Regex("TATACD|TATA\\s*CARD", RegexOption.IGNORE_CASE) to "Tata Card",
        Regex("SBICRD|SBI\\s*CARD", RegexOption.IGNORE_CASE) to "SBI Card",
        Regex("HDFC", RegexOption.IGNORE_CASE) to "HDFC Bank",
        Regex("ICICI", RegexOption.IGNORE_CASE) to "ICICI Bank",
        Regex("SBI", RegexOption.IGNORE_CASE) to "State Bank of India",
        Regex("AXIS", RegexOption.IGNORE_CASE) to "Axis Bank",
        Regex("KOTAK", RegexOption.IGNORE_CASE) to "Kotak Bank",
        Regex("ONECARD|ONECAR", RegexOption.IGNORE_CASE) to "OneCard",
        Regex("AUBANK|AUFB", RegexOption.IGNORE_CASE) to "AU Bank",
        Regex("AMEX", RegexOption.IGNORE_CASE) to "American Express",
        Regex("CHASE", RegexOption.IGNORE_CASE) to "Chase Bank",
        Regex("CITI", RegexOption.IGNORE_CASE) to "Citibank",
        Regex("PAYTM", RegexOption.IGNORE_CASE) to "Paytm",
        Regex("PHONEPE", RegexOption.IGNORE_CASE) to "PhonePe",
        Regex("AMAZON\\s*PAY|AMZNPAY", RegexOption.IGNORE_CASE) to "Amazon Pay",
        Regex("PRMILK|PROVILAC", RegexOption.IGNORE_CASE) to "Provilac",
        Regex("FASTAG", RegexOption.IGNORE_CASE) to "FASTag",
        Regex("JMFINS|JMFS|JM\\s*FINANCIAL", RegexOption.IGNORE_CASE) to "JM Financial",
        Regex("IIFLCS|IIFLSC|IIFL", RegexOption.IGNORE_CASE) to "IIFL Securities",
        Regex("ZERODH", RegexOption.IGNORE_CASE) to "Zerodha",
        Regex("FYERS", RegexOption.IGNORE_CASE) to "FYERS",
        Regex("GROWW", RegexOption.IGNORE_CASE) to "Groww",
        Regex("UPSTOX|RKSV", RegexOption.IGNORE_CASE) to "Upstox",
        Regex("ANGELB|ANGELO|ANGEL\\s*ONE", RegexOption.IGNORE_CASE) to "Angel One",
        Regex("MOTILA|MOSL", RegexOption.IGNORE_CASE) to "Motilal Oswal",
        Regex("KOTSEC|KSEC", RegexOption.IGNORE_CASE) to "Kotak Securities",
        Regex("HDFCSE|HDFCSEC", RegexOption.IGNORE_CASE) to "HDFC Securities",
        Regex("ICICID|ISEC", RegexOption.IGNORE_CASE) to "ICICI Direct",
        Regex("SHAREK", RegexOption.IGNORE_CASE) to "Sharekhan",
        Regex("NSESMS|NSEIND", RegexOption.IGNORE_CASE) to "NSE",
        Regex("BSESMS|BSEIND", RegexOption.IGNORE_CASE) to "BSE",
        Regex("MCXSMS|MCXIND", RegexOption.IGNORE_CASE) to "MCX",
        Regex("CDSL", RegexOption.IGNORE_CASE) to "CDSL",
        Regex("NSDL", RegexOption.IGNORE_CASE) to "NSDL",
        Regex("YESBNK", RegexOption.IGNORE_CASE) to "Yes Bank",
        Regex("INDUSB", RegexOption.IGNORE_CASE) to "IndusInd Bank",
        Regex("IDFCFB", RegexOption.IGNORE_CASE) to "IDFC First Bank",
        Regex("RBLBNK", RegexOption.IGNORE_CASE) to "RBL Bank",
        Regex("PNBSMS", RegexOption.IGNORE_CASE) to "Punjab National Bank",
        Regex("BOIIND", RegexOption.IGNORE_CASE) to "Bank of India",
        Regex("CANBNK", RegexOption.IGNORE_CASE) to "Canara Bank",
        Regex("FEDBNK|FEDERAL\\s+BANK", RegexOption.IGNORE_CASE) to "Federal Bank",
        Regex("BOBSMS|BANK\\s+OF\\s+BARODA", RegexOption.IGNORE_CASE) to "Bank of Baroda",
        Regex("UNIONB|UNION\\s+BANK", RegexOption.IGNORE_CASE) to "Union Bank",
        Regex("HSBC", RegexOption.IGNORE_CASE) to "HSBC",
        Regex("SCBIND|STANDARD\\s+CHARTERED", RegexOption.IGNORE_CASE) to "Standard Chartered"
    )

    private val dltPrefixRegex = Regex("^[A-Z]{2}-", RegexOption.IGNORE_CASE)
    private val dltSuffixRegex = Regex("-[SPGT]$", RegexOption.IGNORE_CASE)

    // Strong OTP signal keywords
    private val invisibleCharRegex = Regex("[\\u200B-\\u200D\\uFEFF]")
    private val otpKeywordRegex = Regex(
        "((?:<#>|&lt;#&gt;)|\\b(?:otp|one[\\s-]?time[\\s-]?(?:password|pin|code)|(?:verification|confirmation|security|login|log[\\s-]?in|sign[\\s-]?in|auth(?:entication)?|access|activation|recovery|reset|secret|2fa|two[\\s-]?factor|mfa|delivery)\\s+(?:otp|pin|code)|\\d[\\s-]?digit\\s+(?:code|pin)|passcode|verify\\s+(?:with|code)|m-?pin|t-?pin)\\b)",
        RegexOption.IGNORE_CASE
    )

    // Generic "code" / "pin" paired with explicit sign-in / login / verify / expiry / do-not-share context
    // e.g. "Enter the code 366379 to sign in to FYERS", "Your code: 366379. Valid for 5 mins."
    private val genericCodeWordRegex = Regex("\\b(?:code|pin)\\b", RegexOption.IGNORE_CASE)
    private val inlineAuthActionRegex = Regex(
        "\\b(?:sign[\\s-]?in|signing[\\s-]?in|log[\\s-]?in|logging[\\s-]?in|verif(?:y|ying|ication)|authenticat(?:e|ing|ion)|confirm(?:ing|ation)?\\s+(?:your|identity|login|sign[\\s-]?in|account|request|number|email|phone|order|delivery)|reset(?:ting)?\\s+(?:your\\s+)?password|valid\\s+for\\s+\\d+\\s*(?:min(?:ute)?s?|sec(?:ond)?s?)|expires?\\s+in\\s+\\d+|do\\s+not\\s+share|never\\s+share|don'?t\\s+share)\\b",
        RegexOption.IGNORE_CASE
    )
    private val nonOtpCodeContextRegex = Regex(
        "\\b(?:promo(?:tional)?|coupon|voucher|discount|offer|referral|cashback|zip|postal|pin|area|ifsc|swift|branch|bar|qr|hsn?|sac|error|status|country|std|isd|tracking|product|item)\\s+(?:code|pin)\\b|\\b(?:%\\s*off|flat\\s+(?:₹|rs\\.?|inr\\.?|\\$)?\\s*\\d+)\\b",
        RegexOption.IGNORE_CASE
    )
    private val excludedCodeModifierRegex = Regex(
        "\\b(?:promo(?:tional)?|coupon|voucher|discount|offer|referral|zip|postal|pin|area|ifsc|swift|branch|bar|qr|hsn?|sac|error|status|country|std|isd|tracking|product|item)\\s+$",
        RegexOption.IGNORE_CASE
    )

    // Direct imperative phrasing: "Enter the code 366379 to sign in...", "Enter 366379 to sign in...", "Use code 482916 to verify..."
    private val directImperativeOtpRegex = Regex(
        "\\b(?:enter|use|type|input)\\s+(?:the\\s+|this\\s+|your\\s+)?(?:(?:\\d[\\s-]?digit\\s+)?(?:code|pin|otp)\\s+)?(?:[A-Z]-)?(\\d{4,8})\\s+(?:to|for)\\s+(?:sign[\\s-]?in|log[\\s-]?in|login|verify|verifying|confirm|confirming|authenticate|authenticating|reset|access|complete|continue|proceed)\\b",
        RegexOption.IGNORE_CASE
    )

    // Pattern A: Code comes BEFORE the phrase ("<#> 5731 is your JioHotstar verification code", "Use 701443 as your parcel confirmation PIN")
    private val otpBeforeContextRegex = Regex(
        "(?:<#>\\s*|\\buse\\s+|\\benter\\s+)?\\b(\\d{4,8})\\b(?=\\s+(?:is\\s+(?:your|the|a)|as\\s+(?:your|the)|for\\s+(?:verifying|login|log[\\s-]?in|sign[\\s-]?in|your|confirming|authenticating)|to\\s+(?:verify|confirm|login|log[\\s-]?in|sign[\\s-]?in|authenticate|reset|access|complete|continue|proceed)))",
        RegexOption.IGNORE_CASE
    )

    // Pattern B: Keyword comes BEFORE the code ("verification code is 8731", "Enter the code 366379", "OTP: 482916", "G-904812")
    private val otpAfterContextRegex = Regex(
        "(?:otp|(?:verification|confirmation|security|login|log[\\s-]?in|sign[\\s-]?in|access|activation|auth(?:entication)?|recovery|reset)\\s+(?:code|pin)|\\d[\\s-]?digit\\s+(?:code|pin)|passcode|code|pin)(?:\\s+(?:for\\s+\\w+|to\\s+\\w+)){0,3}(?:\\s+is|\\s*[:#=-])?\\s*(?:[A-Z]-)?(\\d{4,8})\\b",
        RegexOption.IGNORE_CASE
    )

    // Pattern B2: Long same-sentence OTP bridge ("Your OTP to validate MPledge ... from Demat A/C *14834124 is 5720.")
    // Allows line breaks and abbreviation dots (e.g. "A/C. *14834124") while stopping at true sentence boundaries.
    private val otpSentenceIsRegex = Regex(
        "\\b(?:otp|one[\\s-]?time[\\s-]?(?:password|pin|code)|(?:verification|confirmation|security|login|sign[\\s-]?in)\\s+(?:code|pin)|passcode)\\b(?:(?![!?]|\\.\\s+[a-z])[\\s\\S]){1,180}?\\bis\\s*[:#=-]?\\s*(?:[A-Z]-)?(\\d{4,8})\\b",
        RegexOption.IGNORE_CASE
    )

    // Pattern C: Google SMS Retriever "<#> 5731 ..." (handles optional punctuation, colon, or newline after <#>)
    private val smsRetrieverRegex = Regex("(?:<#>|&lt;#&gt;)(?:[^\\d\\n]{0,24}|\\s+)\\b(\\d{4,8})\\b", RegexOption.IGNORE_CASE)

    // Pattern D: Fallback standalone 4–8 digit token (inline; excludes masked *1234/XX1234, currency, URL query/path digits)
    private val standaloneCodeRegex = Regex(
        "(?<![₹\$€£.,\\d*•∗⁎＊×xX/=-])\\b(\\d{4,8})\\b(?!\\s*(?:\\.\\d|am\\b|pm\\b|hrs?\\b|mins?\\b|days?\\b|gb\\b|mb\\b|rs\\b|inr\\b|usd\\b))",
        RegexOption.IGNORE_CASE
    )
    // Future-tense "click link to generate/receive OTP" prompts that do NOT contain an OTP yet
    private val generateOtpPromptRegex = Regex(
        "\\b(?:(?:to|and)\\s+generate\\s+(?:an?\\s+|your\\s+)?otp|will\\s+(?:receive|get|be\\s+sent)\\s+(?:an?\\s+|your\\s+)?otp|click\\s+(?:on\\s+)?(?:the\\s+)?link\\b[^\\n]{0,120}\\bgenerate\\s+otp)\\b",
        RegexOption.IGNORE_CASE
    )

    // Secondary Multi-Line Fallback Engine Regexes (for multi-line SMS where OTP sits at the end of the body)
    private val softAuthContextRegex = Regex(
        "\\b(otp|one[\\s-]?time|verif(?:y|ication)|passcode|pin|login|sign[\\s-]?in|auth(?:enticat(?:e|ion))?|do\\s+not\\s+share|never\\s+share|valid\\s+for\\s+\\d+\\s*(?:min(?:ute)?s?|sec(?:ond)?s?)|expires?\\s+in\\s+\\d+)\\b",
        RegexOption.IGNORE_CASE
    )
    private val shortDoNotShareOtpRegex = Regex(
        "\\b(?:do\\s+not\\s+share|never\\s+share|don'?t\\s+share)\\b",
        RegexOption.IGNORE_CASE
    )
    // Standard WebOTP format: "@example.com #123456"
    private val webOtpLineRegex = Regex("^@[A-Za-z0-9.-]+\\s+#(\\d{4,8})\\s*$")
    // Android SMS Retriever trailing 11-char app hash (e.g. "/wAX/OsgZgE" or "FA+9qCX9VSu")
    private val smsRetrieverHashLineRegex = Regex("^[A-Za-z0-9+/=_-]{8,16}$")
    // Dedicated standalone code on its own trailing line (never matches masked *14834124 account lines)
    private val multilineStandaloneEndLineRegex = Regex(
        "^\\s*(?:[A-Z]-|(?:[-•>]\\s+)|[#:\\[(]\\s*)?(\\d{4,8}|\\d{3}[\\s-]\\d{3})\\s*[\\]).!]?\\s*$"
    )
    // Labelled OTP at the end of a trailing line (e.g. "Code: 849201", "OTP - 5731")
    private val multilineTrailingLabelledCodeRegex = Regex(
        "(?:otp|code|pin|passcode|password|token|is)\\s*[:=#-]?\\s*(?:[A-Z]-)?(\\d{4,8}|\\d{3}[\\s-]\\d{3})\\s*[.!]?\\s*$",
        RegexOption.IGNORE_CASE
    )
    // Bare 4–8 digit token anchored at the very end of the final meaningful line
    private val multilineEndAnchoredCodeRegex = Regex(
        "(?<![₹\$€£.,\\d*•∗⁎＊×xX/=-])\\b(\\d{4,8})\\b\\s*[.!]?\\s*$"
    )

    private val currencyPrecededRegex = Regex("(?:₹|Rs\\.?|INR\\.?|\\$|USD|€|£)\\s*\\d", RegexOption.IGNORE_CASE)
    private val nonOtpPrefixRegex = Regex(
        "(?:ending(?:\\s+in)?|demat(?:\\s+(?:a/c\\.?|acct\\.?|account|id|no\\.?))?|a/c\\.?|acct\\.?|account(?:\\s*(?:no\\.?|number))?|bo\\s*id|dp\\s*id|client\\s*(?:id|code)|folio(?:\\s*no\\.?)?|card|xx+|x{2,4}|ref(?:\\s*no\\.?)?|order(?:\\s*id)?|txn|utr|call|dial|helpline|toll[\\s-]?free|no\\.)\\s*[:#*•∗⁎＊×xX.-]*\\s*$",
        RegexOption.IGNORE_CASE
    )

    // Explicit carrier/header spam markers or high-confidence scam/junk patterns
    private val explicitSpamTagRegex = Regex(
        "(?:^|\\s|\\[|\\()(?:suspected\\s+spam|potential\\s+spam|likely\\s+spam|spam\\s+alert|spam\\b|\\[spam\\]|spam:)",
        RegexOption.IGNORE_CASE
    )

    private val spamSenderRegex = Regex("(spam|scam|fraud|loanbot|betting|rummy|casino)", RegexOption.IGNORE_CASE)

    private val spamPatterns = listOf(
        Regex("\\b(congratulations!?\\s+you\\s+(?:have\\s+)?won|lottery|jackpot|lucky\\s+draw|claim\\s+your\\s+(?:prize|reward|cash)|unclaimed\\s+prize)\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(kyc\\s+(?:expired|suspended|blocked|pending|deactivated)|(?:account|sim|card|pan|aadhaar|electricity|power)\\s+(?:will\\s+be|has\\s+been)\\s+(?:blocked|suspended|disconnected|deactivated)\\s*(?:today|tonight|soon)?|update\\s+(?:your\\s+)?(?:kyc|pan)\\s+immediately)\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(earn\\s+(?:₹|rs\\.?|\\$)?\\s*\\d{3,6}\\s*(?:daily|weekly|per\\s+day|from\\s+home)|part[\\s-]?time\\s+job|work\\s+from\\s+home\\s+(?:job|earn)|whatsapp\\s+(?:us|me|now)\\s+(?:to\\s+earn|for\\s+job))\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(rummy|teen\\s*patti|junglee|poker|casino|betting|free\\s+spins|win\\s+real\\s+cash|play\\s+(?:&|and)\\s+win|deposit\\s+.*bonus|fantasy\\s+cash)\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(instant\\s+loan\\s+without\\s+cibil|low\\s+cibil\\s+loan|guaranteed\\s+(?:stock|intraday|nifty|banknifty)\\s+tips|sure\\s+shot\\s+tips|100%\\s+(?:accuracy|guaranteed\\s+return)|multibagger\\s+call|buy\\s+\\d+\\s+qty\\b|nse\\s+cash\\s+above|target\\s+sure\\s+shot|stoploss\\s+(?:rs\\.?|₹)?\\s*\\d+)\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(pre-?approved\\s+(?:personal\\s+)?loan\\s+(?:of|upto|up\\s+to)|loan\\s+approved\\s+without\\s+documents|get\\s+instant\\s+cash\\s+loan)\\b", RegexOption.IGNORE_CASE)
    )

    private val shortLinkRegex = Regex("\\b(bit\\.ly|tinyurl\\.com|t\\.ly|rb\\.gy|cutt\\.ly|shorturl\\.at|wa\\.me|tiny\\.cc)/", RegexOption.IGNORE_CASE)

    // Strong bank/financial transaction anchors (must NOT be suppressed by marketing footers)
    private val hardTxnAnchorRegex = Regex(
        "\\b(debited|credited|withdrawn|deducted|a/c|acct|upi\\s+ref|by\\s+upi|via\\s+upi|utr|avl\\.?\\s*bal|available\\s+balance|wallet\\s+balance|fund\\s+bal(?:ance)?|securities\\s+bal(?:ance)?|card\\s+ending|bank\\s+card\\s+\\d{4}|mandate\\s+executed|autopay|neft|imps|rtgs|txnd)\\b|\\b(?:txn|transaction|debit|credit)\\s*(?:of\\s+)?[:\\-]?\\s*(?:₹|rs\\.?|inr\\.?|\\$|usd|€|eur|£|gbp)|(?:(?<=\\d)|(?<=\\d\\s))(?:dr|cr)\\.?(?=$|[\\s,;])",
        RegexOption.IGNORE_CASE
    )

    // Broader transactional/account/service notices (category = TRANSACTIONS even without extracted amount)
    private val transactionalNoticeRegex = Regex(
        "\\b(debited|credited|withdrawn|deducted|a/c|acct|account\\s+no|upi|vpa|neft|imps|rtgs|utr|avl\\.?\\s*bal|available\\s+bal|wallet\\s+balance|closing\\s+balance|fund\\s+bal(?:ance)?|securities\\s+bal(?:ance)?|block\\s+cc|statement|invoice|receipt|payment\\s+(?:of|received|successful|failed|due)|recharge\\s+(?:of|successful|done)|plan\\s+activated|broking\\s+debit|executed\\s+trades?|trade\\s+(?:date|value|confirmation|summary|executed)|fo\\s+trade|f&o|fao\\s+bill|client\\s+code|contract\\s+note|margin\\s+(?:call|shortfall)|demat|cdsl|nsdl|nse|bse|mcx|broker|traded\\s+value|cibil\\s+score|mutual\\s+fund|folio|sip|emi|policy\\s+no|premium\\s+due|income\\s+tax|pucc|challan|fastag|order\\s+(?:confirmed|placed|shipped|dispatched|delivered|cancelled)|prescription|pickup\\s+reminder|return\\s+pick\\s*up|account\\s+confirmation|reviewing\\s+your\\s+account|shipment|out\\s+for\\s+delivery|parcel|tracking|pnr|ticket\\s+booked|flight|train|appointment|password\\s+(?:changed|reset)|logged\\s+in|kyc\\s+verified)\\b",
        RegexOption.IGNORE_CASE
    )

    // Marketing / promotional signals
    private val promoKeywordRegex = Regex(
        "\\b(flat\\s+(?:₹|rs\\.?|\\$)?\\s*\\d+%?\\s*off|up\\s+to\\s+\\d+%?\\s*off|\\d+%\\s+(?:off|discount|cashback)|cashback\\s+(?:offer|up\\s+to|to\\s+spend)|on\\s+your\\s+next\\s+purchase|bonus\\s+points|trial\\s+points?|black\\s+friday|limited\\s+drop|book\\s+packages|irctctourism|use\\s+(?:code|coupon)|promo\\s+code|coupon\\s+code|voucher|mega\\s+sale|flash\\s+sale|festive\\s+sale|clearance\\s+sale|big\\s+sale|weekend\\s+sale|shop\\s+now|order\\s+now|buy\\s+now|book\\s+now|try\\s+now|avail\\s+(?:now|offer)|grab\\s+(?:now|yours)|hurry!?|limited\\s+(?:time|period)|exclusive\\s+offer|special\\s+offer|best\\s+deals?|unsubscribe|reply\\s+stop|opt[\\s-]?out|t&c\\s+apply|zero\\s+down\\s+payment|emi\\s+starts|apply\\s+now|upgrade\\s+now|refer\\s+(?:&|and)\\s+earn|new\\s+launch|pre-?book\\s+now|book\\s+a\\s+test\\s+drive|free\\s+delivery\\s+on)\\b",
        RegexOption.IGNORE_CASE
    )

    // Strict offer/deal signals for Offers Vault extraction (excludes compliance footers like opt-out/unsubscribe/t&c apply)
    private val offerExtractSignalRegex = Regex(
        "\\b(flat\\s+(?:₹|rs\\.?|inr\\.?|\\$)?\\s*\\d+%?\\s*off|up\\s+to\\s+\\d+%?\\s*off|\\d+%\\s+(?:off|discount|cashback)|cashback\\s+(?:offer|up\\s+to|to\\s+spend)|on\\s+your\\s+next\\s+purchase|bonus\\s+points|trial\\s+points?|black\\s+friday|limited\\s+drop|use\\s+(?:code|coupon)|promo\\s+code|coupon\\s+code|voucher|mega\\s+sale|flash\\s+sale|festive\\s+sale|clearance\\s+sale|big\\s+sale|weekend\\s+sale|shop\\s+now|order\\s+now|buy\\s+now|book\\s+now|try\\s+now|avail\\s+(?:now|offer)|grab\\s+(?:now|yours)|exclusive\\s+offer|special\\s+offer|best\\s+deals?|refer\\s+(?:&|and)\\s+earn|free\\s+delivery\\s+on)\\b",
        RegexOption.IGNORE_CASE
    )

    private val unsolicitedBlastRegex = Regex(
        "(https?://|www\\.|\\b(?:offer|discount|sale|loan|credit\\s+card|insurance|real\\s+estate|bhk|flat\\s+for\\s+sale|plot|investment|apply\\s+now|call\\s+now|register\\s+now|click\\s+here|limited\\s+seats|free\\s+demo|webinar)\\b)",
        RegexOption.IGNORE_CASE
    )

    private val amountRegex = Regex("(?:₹|Rs\\.?|INR\\.?|\\$|USD|€|EUR|£|GBP)\\s*([0-9][0-9,]*(?:\\.\\d{1,3})?)", RegexOption.IGNORE_CASE)
    // Fallback for banks like SBI that omit currency symbols ("A/C X3091 debited by 500.00 on date...")
    private val currencyLessTxnAmountRegex = Regex(
        "\\b(?:debited|credited|withdrawn|deducted|paid|spent|received)\\s+(?:by|for|with|of)?\\s*([0-9][0-9,]*\\.\\d{1,2})\\b",
        RegexOption.IGNORE_CASE
    )
    private val balanceRegex = Regex(
        "(?:avl\\.?\\s*bal(?:ance)?|avail(?:able)?\\s*bal(?:ance)?|wallet\\s+bal(?:ance)?(?:\\s*is)?|fund\\s+bal(?:ance)?(?:\\s*is)?|closing\\s+bal(?:ance)?(?:\\s*is)?|updated\\s+bal(?:ance)?(?:\\s*is)?|current\\s+bal(?:ance)?(?:\\s*is)?|bal(?:ance)?(?:\\s*is)?)[:\\s]*(?:₹|Rs\\.?|INR\\.?|\\$|USD|€|£)?\\s*([0-9][0-9,]*(?:\\.\\d{1,3})?)",
        RegexOption.IGNORE_CASE
    )
    private val accountRegex = Regex(
        "\\b(?:(?:a/c|ac|acct|account|card)(?:\\s*no\\.?)?|ending(?:\\s+in)?|xx|x{2,4})[\\s:.-]*(?:([xX*]+\\d{3,4})|(\\d{4}))\\b",
        RegexOption.IGNORE_CASE
    )
    private val merchantRegex = Regex(
        "\\b(?:at|to|towards|via\\s+UPI\\s+to|VPA|merchant)[ \\t]+([A-Za-z0-9 &'.@_*+-]{2,32}?)(?=[ \\t]+(?:on|ref|avl|bal|using|by|via|from)\\b|\\.(?:\\s|$)|,|\\r?\\n|$)",
        RegexOption.IGNORE_CASE
    )

    // Pre-compiled hot-path Regexes (eliminates per-SMS Pattern.compile overhead)
    private val nonPersonalPhoneCharRegex = Regex("[^+0-9]")
    private val nonAlnumRegex = Regex("[^A-Z0-9]")
    private val lineSplitRegex = Regex("\\r?\\n")
    private val spaceOrDashRegex = Regex("[\\s-]")
    private val yearCandidates = setOf("2024", "2025", "2026", "2027", "2028")
    private val explicitYearOtpRegex = Regex("(?:otp|code|pin)\\s*(?:is|:)?\\s*(202[4-8])\\b", RegexOption.IGNORE_CASE)
    private val spamLureKeywordRegex = Regex("\\b(click|claim|win|loan|kyc|bonus|free|urgent|blocked|verify|cash|earn)\\b", RegexOption.IGNORE_CASE)

    private val purePromoOfferRegex = Regex(
        "\\b(get\\s+up\\s+to|cashback\\s+(?:offer|to\\s+spend)|on\\s+your\\s+next\\s+purchase|bonus\\s+points|trial\\s+points?|before\\s+it\\s+expires|pre-?approved|apply\\s+now|use\\s+code|flat\\s+\\d+%?\\s+off|win\\s+up\\s+to)\\b",
        RegexOption.IGNORE_CASE
    )
    private val debitKeywordRegex = Regex(
        "(?<!not\\s)(?<!never\\s)(?<!n't\\s)\\b(debited|debit\\s+(?:of\\s+)?(?:₹|rs\\.?|inr\\.?|\\$|usd|€|eur|£|gbp)|spent|paid|deducted|withdrawn|charged|(?<!next\\s)purchase|transferred|sent\\s+(?:to\\b|via\\s+upi\\b|from\\b|₹|rs\\.?|inr|\\$)|txn\\s+of|autopay)\\b|(?:(?<=\\d)|(?<=\\d\\s))dr\\.?(?=$|[\\s,;])|\\bdr\\.(?=\\s*(?:from|in|to|of|a/c|acct|rs\\.?|inr|₹))",
        RegexOption.IGNORE_CASE
    )
    // Short bank card/UPI transaction headers like "Txn Rs.50.00 On HDFC Bank Card 3736 At *3841@ybl by UPI ..."
    private val genericTxnDebitRegex = Regex(
        "\\b(?:txn|transaction)\\s*(?:of\\s+|alert[:\\s]+)?[:\\-]?\\s*(?:₹|rs\\.?|inr\\.?|\\$|usd|€|eur|£|gbp)",
        RegexOption.IGNORE_CASE
    )
    private val creditKeywordRegex = Regex(
        "(?<!not\\s)(?<!never\\s)(?<!n't\\s)\\b(credited|credit\\s+(?:of\\s+)?(?:₹|rs\\.?|inr\\.?|\\$|usd|€|eur|£|gbp)|received(?!\\s+(?:your\\s+|the\\s+|this\\s+)?(?:e-?statement|statement|sms|mail|email|copy|card|otp|bill)\\b)|deposited|refund(?:ed)?|salary\\s+credited|reversed)\\b|(?:(?<=\\d)|(?<=\\d\\s))cr\\.?(?=$|[\\s,;])|\\bcr\\.(?=\\s*(?:to|in|of|a/c|acct|rs\\.?|inr|₹))",
        RegexOption.IGNORE_CASE
    )
    private val reversalRefundCreditRegex = Regex(
        "\\b(?:reversed|refund(?:ed)?\\s+(?:to|in|into|credited)|credited\\s+(?:back|for\\s+failed))\\b",
        RegexOption.IGNORE_CASE
    )
    private val billNoticeRegex = Regex(
        "\\b(bill\\s+of|e-?statement\\s+(?:of|for|generated)|statement\\s+(?:generated|for|of)|total\\s+(?:(?:amt\\.?|amount)\\s+)?due|min(?:imum)?\\s+(?:(?:amt\\.?|amount)\\s+)?due|outstanding|credit\\s+limit|available\\s+limit|payment\\s+due|due\\s+date)\\b",
        RegexOption.IGNORE_CASE
    )
    private val nonCompletedTxnRegex = Regex(
        "\\b(failed|declined|unsuccessful|rejected|cancelled|canceled|could\\s+not\\s+be\\s+processed|insufficient\\s+(?:funds|balance)|mandate\\s+(?:created|registered|set\\s*up|modified|revoked|cancelled|paused|request)|e-?mandate\\s+payment|autopay\\s+(?:created|registered|set\\s*up|cancelled|paused)|standing\\s+instruction\\s+(?:created|registered|cancelled)|collect\\s+request|payment\\s+request|will\\s+be\\s+(?:debited|auto-?debited|deducted|processed)|requires\\s+your\\s+approval|is\\s+due\\s+on|scheduled\\s+for|upcoming\\s+(?:emi|debit|autopay)|traded\\s+value|request\\s+to\\s+pay)\\b",
        RegexOption.IGNORE_CASE
    )
    // Brokerage / exchange trading bills, contract notes & demat ledger notices (TRANSACTIONS category, NOT bank money-in/out)
    private val brokerTradeLedgerRegex = Regex(
        "\\b(?:fao\\s+bill|f&o\\s+(?:bill|trade)|fo\\s+trade|trade\\s+(?:value|summary|confirmation)|traded\\s+value|contract\\s+note|executed\\s+trades?|(?:nse|bse|mcx)\\s+(?:fao|fo|cm|cd|eq)\\s+bill|brokerage\\s+bill|broking\\s+debit|margin\\s+(?:shortfall|call|pledge)|demat\\s+(?:a/c|acct|account)|units\\s+allotted|sip\\s+purchase)\\b",
        RegexOption.IGNORE_CASE
    )
    private val paidDebitedReceivedRegex = Regex(
        "(?<!not\\s)(?<!never\\s)(?<!n't\\s)\\b(paid|debited|received(?!\\s+(?:your\\s+|the\\s+|this\\s+)?(?:e-?statement|statement|sms|mail|email|copy|card|otp|bill)\\b)|credited)\\b",
        RegexOption.IGNORE_CASE
    )
    private val standaloneBalanceContextRegex = Regex(
        "\\b(avl\\.?\\s*bal|available\\s+bal|wallet\\s+bal|closing\\s+bal|fund\\s+bal|securities\\s+bal|broker|nse|bse|a/c|acct|account)\\b",
        RegexOption.IGNORE_CASE
    )

    // Pre-compiled Reminder Regexes
    private val flightTriggerRegex = Regex("\\b(flight|boarding|indigo|vistara|air\\s?india|delta|united)\\b", RegexOption.IGNORE_CASE)
    private val flightContextRegex = Regex("\\b(pnr|flight|boarding)\\b", RegexOption.IGNORE_CASE)
    private val travelAdExcludeRegex = Regex("\\b(book\\s+packages|unable\\s+to\\s+get|irctctourism|tour\\s+package|reasonable\\s+rates|insurance\\s+certificate|pa\\s+insurance|update\\s+nominee)\\b", RegexOption.IGNORE_CASE)
    private val flightRouteRegex = Regex("\\b([A-Z]{3})\\s*(?:to|->|-)\\s*([A-Z]{3})\\b")
    private val flightPnrRegex = Regex("\\bPNR[:\\s#-]*([A-Z0-9]{5,10})\\b", RegexOption.IGNORE_CASE)
    private val flightDateRegex = Regex("(\\d{1,2}\\s+(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec))", RegexOption.IGNORE_CASE)

    private val trainTriggerRegex = Regex("\\b(train|irctc|coach|berth)\\b", RegexOption.IGNORE_CASE)
    private val trainContextRegex = Regex("\\b(pnr|confirmed|coach|trn:)\\b", RegexOption.IGNORE_CASE)
    private val trainPnrRegex = Regex("\\bPNR[:\\s#-]*(\\d{8,12}|[A-Z0-9]{6,10})\\b", RegexOption.IGNORE_CASE)
    private val trainDateRegex = Regex("(\\d{1,2}[-\\s](?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec))", RegexOption.IGNORE_CASE)

    private val billTriggerRegex = Regex("\\b(bill|e-?statement|statement|electricity|broadband|postpaid|credit\\s+card|cardholder|e-?mandate|standing\\s+instruction|sihub|autopay|auto-?debit|broking\\s+debit|emi|premium|recurring\\s+payment)\\b", RegexOption.IGNORE_CASE)
    private val billDueContextRegex = Regex("\\b(due|pay\\s+by|last\\s+date|due\\s+date|clear\\s+your\\s+outstanding|payable)\\b", RegexOption.IGNORE_CASE)
    private val billAlreadyPaidRegex = Regex(
        "\\b(thank\\s+you\\s+for\\s+(?:your\\s+)?(?:the\\s+)?payment|we\\s+have\\s+received\\s+(?:your\\s+)?payment|payment\\s+(?:of\\s+[^\\n]{0,24}\\s+)?(?:received|successful|credited|processed|confirmed)|bill\\s+(?:has\\s+been\\s+)?paid|successfully\\s+paid|has\\s+been\\s+paid|paid\\s+successfully|auto-?debited\\s+successfully|received\\s+towards\\s+your)\\b",
        RegexOption.IGNORE_CASE
    )
    private val billTotalDueAmountRegex = Regex(
        "(?:total\\s+(?:(?:amt\\.?|amount)\\s+)?due|amount\\s+(?:due|payable)|bill\\s+(?:amount|of)|outstanding(?:\\s+(?:amt\\.?|amount))?)\\s*(?:is|of)?[:\\s-]*(?:₹|Rs\\.?|INR\\.?|\\$|USD|€|EUR|£|GBP)\\s*([0-9][0-9,]*(?:\\.\\d{1,2})?)",
        RegexOption.IGNORE_CASE
    )
    private val billDueAmountRegex = Regex(
        "(?:total\\s+(?:(?:amt\\.?|amount)\\s+)?due|amount\\s+(?:due|payable)|bill\\s+(?:amount|of)|outstanding(?:\\s+(?:amt\\.?|amount))?|min(?:imum)?\\s+(?:(?:amt\\.?|amount)\\s+)?due|emi\\s+of|premium\\s+of|payment\\s+(?:of|for)|pay)\\s*(?:is|of)?[:\\s-]*(?:₹|Rs\\.?|INR\\.?|\\$|USD|€|EUR|£|GBP)\\s*([0-9][0-9,]*(?:\\.\\d{1,2})?)",
        RegexOption.IGNORE_CASE
    )
    private val billDueDateRegex = Regex(
        "(?:due(?:\\s+date|\\s+by|\\s+on)?|pay\\s+by)(?:\\s+is)?[:\\s-]*(\\d{1,2}[-\\s/](?:(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)(?:[-\\s/]\\d{2,4})?|\\d{1,2}[-\\s/]\\d{2,4})|(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\\s+\\d{1,2}(?:,?\\s*\\d{2,4})?)",
        RegexOption.IGNORE_CASE
    )
    private val billRefRegex = Regex(
        "(?:SiHub\\s+ID|Mandate\\s+ID)[:\\s#-]*([A-Za-z0-9-]{4,18})",
        RegexOption.IGNORE_CASE
    )

    private val deliveryTriggerRegex = Regex("\\b(out\\s+for\\s+delivery|arriving\\s+today|dispatched|shipped|shipment\\s+containing|parcel\\s+confirmation|pickup\\s+reminder|return\\s+pick\\s*up)\\b", RegexOption.IGNORE_CASE)
    private val deliveryRefRegex = Regex("(?:Order|AWB|Tracking)[:\\s#-]*([A-Z0-9-]{5,18})", RegexOption.IGNORE_CASE)

    // Pre-compiled Offer Regexes
    private val offerCodeRegex = Regex("(?:use\\s+code|code|coupon|promo)[:\\s-]*([A-Z0-9]{4,14})\\b", RegexOption.IGNORE_CASE)
    private val offerDiscountRegex = Regex("(flat\\s+(?:₹|Rs\\.?|INR\\.?|\\$)?\\s?\\d+(?:%|\\s*off)?|up\\s+to\\s+\\d+%\\s+off|\\d+%\\s+(?:off|cashback|discount)|(?:₹|Rs\\.?|INR\\.?|\\$)\\s?\\d+(?:\\.\\d{1,2})?\\s+(?:off|cashback)|\\d+\\s+(?:bonus|trial|reward)\\s+points?)", RegexOption.IGNORE_CASE)
    private val offerExpiresRegex = Regex("(?:valid\\s+(?:till|until)|till|before|ends?)[:\\s]*(\\d{1,2}\\s+(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)|today|tonight)", RegexOption.IGNORE_CASE)

    // Pre-compiled Currency & Expense Category Regexes
    private val inrCurrencyRegex = Regex("₹|\\bRs\\.?|\\bINR\\.?(?=\\s|\\d|$)", RegexOption.IGNORE_CASE)
    private val usdCurrencyRegex = Regex("\\$|\\bUSD\\b", RegexOption.IGNORE_CASE)
    private val eurCurrencyRegex = Regex("€|\\bEUR\\b", RegexOption.IGNORE_CASE)
    private val gbpCurrencyRegex = Regex("£|\\bGBP\\b", RegexOption.IGNORE_CASE)

    private val catFoodRegex = Regex("swiggy|zomato|starbucks|coffee|cafe|restaurant|dining|pizza|provilac")
    private val catShoppingRegex = Regex("amazon|flipkart|myntra|nykaa|apple|target|walmart|store|netmeds")
    private val catTravelRegex = Regex("indigo|irctc|uber|ola|fuel|petrol|flight|metro|fastag")
    private val catBillsRegex = Regex("airtel|jio|electricity|broadband|fiber|bill|postpaid|utility")
    private val catSubRegex = Regex("netflix|spotify|youtube|prime|hotstar|subscription")
    private val catUpiRegex = Regex("upi|vpa|neft|imps|transfer")

    // Automated Bank / UPI SIM-binding & device-verification payload detectors (e.g. HDFCUPI, KMBSIMBINDC, CDSLMBPROD, MYCRD, JANPROD, CREDUPI, YESPRODUPI, GODIGITAL, JP7)
    private val simBindingKeywordRegex = Regex(
        "\\b([a-z0-9]{0,6}simbind\\w*|hdfcupi|hdfcwc[a-z0-9]{8,}|hdfcmbc\\w*|cdslmb\\w*|janprod|mycrd|credupi|yesprodupi|godigital|mbactivate|upireg|mbprod|mobverify|simverify|devverify|iciciupi|axisupi|sbiupi|kotakupi|bhimupi|paytmupi|phonepeupi|gpay\\s+verif)\\b",
        RegexOption.IGNORE_CASE
    )
    private val simBindingInstructionRegex = Regex(
        "(?:do\\s+not\\s+(?:edit|modify|alter|delete|change|copy|forward|share)(?:\\s+(?:or\\s+)?(?:edit|modify|alter|delete|change|copy|forward|share)){0,3}\\s+(?:this\\s+)?(?:sms|message)|(?:device|sim|mobile\\s+number)\\s+(?:binding|verification)\\s+(?:sms|code|token|message|request))",
        RegexOption.IGNORE_CASE
    )
    private val stripUrlRegex = Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE)
    private val whitespaceSplitRegex = Regex("\\s+")
    private val upperCodePrefixWithPayloadRegex = Regex(
        "^\\s*[A-Z][A-Z0-9_-]{2,16}(?:\\s+|\\r?\\n)[A-Za-z0-9+/=_#*:.%$!&?()@^~-]{14,}"
    )
    private val machineTokenRegex = Regex("[A-Za-z0-9+/=_#*:.%$!&?()@^~-]{20,}")

    /**
     * Detects automated machine-generated SIM-binding, UPI, and banking device-verification SMS
     * (commonly sent to 10-digit virtual mobile numbers, e.g. HDFCUPI, KMBSIMBINDC, CDSLMBPROD, MYCRD, JANPROD, CREDUPI, YESPRODUPI, GODIGITAL, JP7)
     * so they are classified under TRANSACTIONS instead of PERSONAL.
     */
    fun isAutomatedVerificationPayload(body: String): Boolean {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return false

        if (simBindingKeywordRegex.containsMatchIn(trimmed)) return true
        if (simBindingInstructionRegex.containsMatchIn(trimmed)) return true

        val withoutUrls = stripUrlRegex.replace(trimmed, " ")

        // Pattern 1: ALL-CAPS app/bank prefix followed by an encoded/hash token (e.g. "MYCRD\nKz4i+L9hd3...", "JP7 **%G%...")
        if (upperCodePrefixWithPayloadRegex.containsMatchIn(withoutUrls)) {
            val secondToken = withoutUrls.trim().split(whitespaceSplitRegex).getOrNull(1).orEmpty()
            var digits = 0
            var letters = 0
            for (ch in secondToken) {
                if (ch.isDigit()) digits++
                else if (ch.isLetter()) letters++
            }
            if (digits >= 3 && letters >= 3) return true
        }

        // Pattern 2: Standalone high-entropy machine token (Base64 / Hex / symbol-encoded hash >= 20 chars)
        for (match in machineTokenRegex.findAll(withoutUrls)) {
            val token = match.value
            var digits = 0
            var letters = 0
            var upper = 0
            var lower = 0
            var encodedSymbols = 0
            for (ch in token) {
                when {
                    ch.isDigit() -> digits++
                    ch.isUpperCase() -> {
                        letters++
                        upper++
                    }
                    ch.isLowerCase() -> {
                        letters++
                        lower++
                    }
                    ch == '+' || ch == '/' || ch == '=' || ch == '#' || ch == '*' || ch == '_' ||
                        ch == '%' || ch == '$' || ch == '!' || ch == '&' || ch == '?' || ch == '(' || ch == ')' || ch == '.' -> encodedSymbols++
                }
            }
            if (digits >= 4 && letters >= 4) {
                if (encodedSymbols >= 1) return true
                if (upper >= 3 && lower >= 3 && token.length >= 20) return true
                if (token.length >= 24 && digits >= 6 && letters >= 6) return true
            }
        }

        return false
    }

    /**
     * Classifies the originating SMS address strictly so special/shortcode/telemarketer numbers
     * are NEVER confused with human personal phone numbers.
     */
    fun classifySenderKind(address: String): SenderKind {
        val trimmed = address.trim()
        val upper = trimmed.uppercase()

        // 1. Indian TRAI DLT alphanumeric headers (e.g. VA-JIOHTR-S, AD-HDFCBK-T, VM-MYNTRA-P, JD-VAHAN-G)
        if (upper.endsWith("-P")) return SenderKind.TRAI_PROMO
        if (upper.endsWith("-T") || upper.endsWith("-G")) return SenderKind.TRAI_TRANSACTIONAL
        if (upper.endsWith("-S")) return SenderKind.TRAI_SERVICE

        // 2. Any address containing letters is an alphanumeric brand/shortcode header (never a personal phone)
        if (trimmed.any { it.isLetter() }) return SenderKind.SHORTCODE_OR_BRAND

        val digits = trimmed.filter { it.isDigit() }
        // 3. Empty or short numeric codes (3–9 digits: e.g. 121, 1909, 56767, 5676788, 575758)
        if (digits.length < 10) return SenderKind.SHORTCODE_OR_BRAND

        // Strip Indian country/trunk prefix (+91 / 91 / 0) to inspect local 10-digit series
        val local10 = when {
            digits.length == 12 && digits.startsWith("91") -> digits.substring(2)
            digits.length == 11 && digits.startsWith("0") -> digits.substring(1)
            digits.length == 10 -> digits
            else -> null
        }

        if (local10 != null) {
            // Indian TRAI 140xxxxxxx = Registered Telemarketers (Promotional)
            if (local10.startsWith("140")) return SenderKind.TRAI_PROMO
            // Indian TRAI 160xxxxxxx = Banking / RBI / SEBI / Insurance Transactional & Service calls/SMS
            if (local10.startsWith("160")) return SenderKind.TRAI_TRANSACTIONAL
            // Toll-free & customer care numbers (1800, 1860, 1900)
            if (local10.startsWith("1800") || local10.startsWith("1860") || local10.startsWith("1900")) {
                return SenderKind.SHORTCODE_OR_BRAND
            }
            // Genuine Indian mobile numbers start with 6, 7, 8, or 9; or international +E.164 numbers
            if (local10[0] in '6'..'9' || (trimmed.startsWith("+") && !trimmed.startsWith("+91"))) {
                return SenderKind.PERSONAL_NUMBER
            }
            // Other 10-digit special prefixes (e.g. 1xxxx, 5xxxx, 0xxxx) are commercial/automated
            return SenderKind.SHORTCODE_OR_BRAND
        }

        // Standard international E.164 phone number (+1..., +44..., etc.)
        if (trimmed.startsWith("+") && digits.length in 10..15) {
            return SenderKind.PERSONAL_NUMBER
        }

        return SenderKind.SHORTCODE_OR_BRAND
    }

    fun normalizeAddress(address: String): String {
        val trimmed = address.trim().uppercase()
        if (classifySenderKind(trimmed) == SenderKind.PERSONAL_NUMBER) {
            return nonPersonalPhoneCharRegex.replace(trimmed, "")
        }
        val stripped = dltSuffixRegex.replace(dltPrefixRegex.replace(trimmed, ""), "")
        return nonAlnumRegex.replace(stripped, "").ifBlank { trimmed }
    }

    fun inferDisplayName(address: String, contactName: String?): String {
        if (!contactName.isNullOrBlank()) return contactName
        bankPatterns.firstOrNull { it.first.containsMatchIn(address) }?.let { return it.second }
        val norm = normalizeAddress(address)
        return when {
            norm.contains("JIOHTR", true) || norm.contains("JIOHOT", true) ||
                norm.contains("JIHTR", true) || norm.contains("JIHOTS", true) ||
                norm.contains("HOTSTR", true) || norm.contains("HOTSTA", true) -> "JioHotstar"
            norm.contains("NETMED", true) -> "Netmeds"
            norm.contains("PRMILK", true) -> "Provilac"
            norm.contains("INDIGO", true) -> "IndiGo Airlines"
            norm.contains("IRCTC", true) -> "IRCTC Rail"
            norm.contains("AMZN", true) || norm.contains("AMAZON", true) -> "Amazon"
            norm.contains("AIRTEL", true) -> "Airtel"
            norm.contains("JIO", true) -> "Jio"
            norm.contains("SWIGGY", true) -> "Swiggy"
            norm.contains("ZOMATO", true) -> "Zomato"
            norm.contains("MYNTRA", true) -> "Myntra"
            norm.contains("FLIPKT", true) -> "Flipkart"
            norm.contains("GOOGLE", true) -> "Google"
            norm.contains("FYERS", true) -> "FYERS"
            else -> address
        }
    }

    fun extractOtpCode(rawBody: String): String? {
        val body = invisibleCharRegex.replace(rawBody.replace('\u00A0', ' '), "")
        val hasPrimaryKeyword = otpKeywordRegex.containsMatchIn(body)
        val hasInlineCodeAuthContext = !nonOtpCodeContextRegex.containsMatchIn(body) && (
            (genericCodeWordRegex.containsMatchIn(body) && inlineAuthActionRegex.containsMatchIn(body)) ||
                directImperativeOtpRegex.containsMatchIn(body)
            )
        val hasStrongInlineContext = hasPrimaryKeyword || hasInlineCodeAuthContext
        val isMultiLine = body.contains('\n') || body.contains('\r')
        val hasSoftMultiLineContext = isMultiLine && softAuthContextRegex.containsMatchIn(body)
        val hasShortDoNotShareContext = body.length <= 80 &&
            shortDoNotShareOtpRegex.containsMatchIn(body) &&
            !stripUrlRegex.containsMatchIn(body) &&
            !currencyPrecededRegex.containsMatchIn(body)

        if (!hasStrongInlineContext && !hasSoftMultiLineContext && !hasShortDoNotShareContext) return null

        // Primary Engine: High-precision inline context matches
        if (hasStrongInlineContext) {
            for (match in directImperativeOtpRegex.findAll(body)) {
                val codeGroup = match.groups[1] ?: continue
                val candidate = codeGroup.value
                if (isExcludedNumberContext(body, codeGroup.range.first, candidate)) continue
                if (isValidOtpCandidate(candidate, body)) return candidate
            }

            for (match in otpBeforeContextRegex.findAll(body)) {
                val codeGroup = match.groups[1] ?: continue
                val candidate = codeGroup.value
                if (isExcludedNumberContext(body, codeGroup.range.first, candidate)) continue
                if (isValidOtpCandidate(candidate, body)) return candidate
            }

            for (match in smsRetrieverRegex.findAll(body)) {
                val codeGroup = match.groups[1] ?: continue
                val candidate = codeGroup.value
                if (isExcludedNumberContext(body, codeGroup.range.first, candidate)) continue
                if (isValidOtpCandidate(candidate, body)) return candidate
            }

            for (match in otpAfterContextRegex.findAll(body)) {
                val prefixStart = (match.range.first - 20).coerceAtLeast(0)
                val prefixWindow = body.substring(prefixStart, match.range.first)
                if (excludedCodeModifierRegex.containsMatchIn(prefixWindow)) continue
                val codeGroup = match.groups[1] ?: continue
                val candidate = codeGroup.value
                if (isExcludedNumberContext(body, codeGroup.range.first, candidate)) continue
                if (isValidOtpCandidate(candidate, body)) return candidate
            }

            for (match in otpSentenceIsRegex.findAll(body)) {
                val codeGroup = match.groups[1] ?: continue
                val candidate = codeGroup.value
                if (isExcludedNumberContext(body, codeGroup.range.first, candidate)) continue
                if (isValidOtpCandidate(candidate, body)) return candidate
            }
        }

        // Secondary Fallback Engine: Multi-line SMS where the OTP sits at the end of the text body
        if (isMultiLine) {
            extractMultilineTrailingOtp(body)?.let { return it }
        }

        // Final Inline Fallback (when strong inline OTP context or short "Do Not Share" context are present,
        // excluding future-tense "click link to generate OTP" prompts that carry no OTP yet)
        if ((hasStrongInlineContext || hasShortDoNotShareContext) && !generateOtpPromptRegex.containsMatchIn(body)) {
            for (match in standaloneCodeRegex.findAll(body)) {
                val candidate = match.groupValues[1]
                if (isExcludedNumberContext(body, match.range.first, candidate)) continue
                if (isValidOtpCandidate(candidate, body)) return candidate
            }
        }

        return null
    }

    /**
     * Secondary fallback Regex engine dedicated to multi-line SMS messages where the OTP code
     * appears on a trailing line or at the very end of the message body (avoiding earlier
     * card digits, transaction amounts, or reference numbers).
     */
    private fun extractMultilineTrailingOtp(body: String): String? {
        val rawLines = body.split(lineSplitRegex)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (rawLines.size < 2) return null

        // Stage 1: Standard WebOTP line at the end ("@domain.com #123456")
        for (line in rawLines.asReversed().take(2)) {
            webOtpLineRegex.find(line)?.groupValues?.getOrNull(1)?.let { candidate ->
                if (isValidOtpCandidate(candidate, body)) return candidate
            }
        }

        // Strip trailing SMS Retriever base64 app-hash lines (e.g. "/wAX/OsgZgE") that contain no spaces
        val meaningfulLines = rawLines.toMutableList()
        while (meaningfulLines.size > 1) {
            val tail = meaningfulLines.last()
            val looksLikeAppHash = !tail.contains(' ') &&
                smsRetrieverHashLineRegex.matches(tail) &&
                tail.any { it.isLetter() } &&
                !tail.all { it.isDigit() }
            if (looksLikeAppHash) {
                meaningfulLines.removeAt(meaningfulLines.lastIndex)
            } else {
                break
            }
        }

        // Scan the last 2 meaningful lines bottom-up so end-of-body codes take precedence
        val trailingLines = meaningfulLines.takeLast(2).asReversed()

        // Stage 2: Dedicated standalone OTP line (e.g. "849201", "- 849201", "482 916", "G-849201")
        for (line in trailingLines) {
            multilineStandaloneEndLineRegex.find(line)?.groupValues?.getOrNull(1)?.let { raw ->
                val normalized = spaceOrDashRegex.replace(raw, "")
                if (isValidOtpCandidate(normalized, body)) return normalized
            }
        }

        // Stage 3: Labelled code at the end of a trailing line (e.g. "Code: 849201" or "Your PIN is 5731.")
        for (line in trailingLines) {
            multilineTrailingLabelledCodeRegex.find(line)?.let { match ->
                val codeGroup = match.groups[1] ?: return@let
                val normalized = spaceOrDashRegex.replace(codeGroup.value, "")
                if (!isExcludedNumberContext(line, codeGroup.range.first, normalized) &&
                    isValidOtpCandidate(normalized, body)
                ) {
                    return normalized
                }
            }
        }

        // Stage 4: Bare 4–8 digit code anchored at the very end of the last meaningful line
        val finalLine = meaningfulLines.last()
        multilineEndAnchoredCodeRegex.find(finalLine)?.let { match ->
            val codeGroup = match.groups[1] ?: return@let
            val candidate = codeGroup.value
            if (!isExcludedNumberContext(finalLine, codeGroup.range.first, candidate) &&
                isValidOtpCandidate(candidate, body)
            ) {
                return candidate
            }
        }

        return null
    }

    private fun isExcludedNumberContext(text: String, matchStart: Int, candidate: String): Boolean {
        if (matchStart > 0) {
            val prev = text[matchStart - 1]
            if (prev == '*' || prev == '•' || prev == '∗' || prev == '⁎' || prev == '＊' || prev == '×' ||
                prev == 'x' || prev == 'X'
            ) {
                return true
            }
        }

        val currencyStart = (matchStart - 8).coerceAtLeast(0)
        val currencyWindow = text.substring(currencyStart, matchStart)
        if (currencyPrecededRegex.containsMatchIn(currencyWindow + candidate)) return true

        val prefixStart = (matchStart - 36).coerceAtLeast(0)
        val prefixWindow = text.substring(prefixStart, matchStart)
        if (nonOtpPrefixRegex.containsMatchIn(prefixWindow)) return true

        return false
    }

    private fun isValidOtpCandidate(code: String, body: String): Boolean {
        if (code.length !in 4..8) return false
        if (code.length == 4 && code in yearCandidates) {
            if (explicitYearOtpRegex.findAll(body).none { it.groupValues[1] == code }) return false
        }
        return true
    }

    fun detectSpam(
        address: String,
        body: String,
        senderKind: SenderKind,
        isSavedContact: Boolean
    ): Boolean {
        // Explicit SPAM tagging in sender or message body always flags as SPAM
        if (spamSenderRegex.containsMatchIn(address) || explicitSpamTagRegex.containsMatchIn(body)) {
            return true
        }
        // Saved contacts won't be falsely flagged unless explicitly tagged SPAM above
        if (isSavedContact) return false

        // High-confidence phishing, gambling, lottery, fake job, and loan scams
        if (spamPatterns.any { it.containsMatchIn(body) }) return true

        // Unsolicited shortened link + urgency/money/promo lure from unknown phone or telemarketer
        val isUntrustedSender = senderKind == SenderKind.PERSONAL_NUMBER || senderKind == SenderKind.TRAI_PROMO
        if (isUntrustedSender && shortLinkRegex.containsMatchIn(body) &&
            spamLureKeywordRegex.containsMatchIn(body)
        ) {
            return true
        }

        return false
    }

    private val defaultClassifier by lazy { SmsMlClassifier(null) }

    fun analyze(
        smsId: Long,
        address: String,
        senderName: String?,
        body: String,
        timestamp: Long,
        customRules: List<CustomRuleEntity> = emptyList(),
        isOutgoing: Boolean = false,
        isSavedContact: Boolean = false,
        interactionProfile: SenderInteractionProfile? = null,
        mlClassifier: SmsMlClassifier? = null
    ): AnalyzedSmsResult {
        val senderKind = classifySenderKind(address)
        val normalized = normalizeAddress(address)
        val addressBankMatch = bankPatterns.firstOrNull { it.first.containsMatchIn(address) }?.second
        val displayName = if (!senderName.isNullOrBlank()) {
            senderName
        } else {
            addressBankMatch ?: inferDisplayName(address, null)
        }
        val isKnownBank = addressBankMatch != null

        // 1. OTP extraction
        val otp: ExtractedOtp? = if (!isOutgoing) {
            extractOtpCode(body)?.let { ExtractedOtp(it, timestamp + 15 * 60 * 1000L) }
        } else null

        // 2. Transaction extraction (allow real debit/credit even if SMS has a promo footer)
        val hasHardTxnAnchor = hardTxnAnchorRegex.containsMatchIn(body)
        val isPurePromoOffer = !hasHardTxnAnchor && (
            senderKind == SenderKind.TRAI_PROMO ||
                purePromoOfferRegex.containsMatchIn(body)
            )
        val isCredit = creditKeywordRegex.containsMatchIn(body)
        val isDebit = debitKeywordRegex.containsMatchIn(body) || (!isCredit && genericTxnDebitRegex.containsMatchIn(body))
        val isBillNoticeOnly = billNoticeRegex.containsMatchIn(body) &&
            !paidDebitedReceivedRegex.containsMatchIn(body)

        var txnType: String? = null
        var txnAmount: Double? = null
        var txnCurrency: String? = null
        var txnBank: String? = null
        var txnMask: String? = null
        var txnMerchant: String? = null
        var txnBalance: Double? = null
        var txnCategory: String? = null
        var txnMethod: String? = null

        val isWalletMsg = body.contains("wallet", true) || body.contains("fastag", true)
        val extractedMask = accountRegex.find(body)?.let { match ->
            val raw = match.groupValues[1].ifBlank { match.groupValues[2] }
            raw.filter { it.isDigit() }.takeLast(4).takeIf { it.isNotEmpty() }?.let { "••$it" }
        }
        val extractedBalance = balanceRegex.find(body)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()

        fun resolveBankLabel(): String {
            val matchedBankBase = addressBankMatch
                ?: bankPatterns.firstOrNull { it.first.containsMatchIn(body) }?.second
                ?: displayName
            return if (isWalletMsg && !matchedBankBase.contains("wallet", true) && !matchedBankBase.contains("bank", true)) {
                "$matchedBankBase Wallet"
            } else {
                matchedBankBase
            }
        }

        val isReversalOrRefundCredit = reversalRefundCreditRegex.containsMatchIn(body)
        val isNonCompletedTxn = nonCompletedTxnRegex.containsMatchIn(body) && !isReversalOrRefundCredit
        val isBrokerTradeLedger = brokerTradeLedgerRegex.containsMatchIn(body)
        // Exclude OTP authorization prompts, failed/mandate notices, brokerage trade bills (not bank money-in/out), and human chats
        val isEligibleTxnSender = senderKind != SenderKind.PERSONAL_NUMBER || isKnownBank

        if (!isOutgoing && isEligibleTxnSender && otp == null && !isPurePromoOffer &&
            !isBillNoticeOnly && !isNonCompletedTxn && !isBrokerTradeLedger && (isDebit || isCredit)
        ) {
            val amt = (amountRegex.find(body)?.groupValues?.get(1)
                ?: currencyLessTxnAmountRegex.find(body)?.groupValues?.get(1))
                ?.replace(",", "")
                ?.toDoubleOrNull()
            if (amt != null && amt > 0.0) {
                txnType = if (isDebit && !isCredit) "DEBIT" else if (isCredit && !isDebit) "CREDIT" else "DEBIT"
                txnAmount = amt
                txnCurrency = detectCurrency(body)
                txnBank = resolveBankLabel()
                txnMask = extractedMask ?: if (isWalletMsg) "Wallet" else "••0000"
                txnMerchant = merchantRegex.find(body)?.groupValues?.get(1)?.trim()?.ifBlank { displayName } ?: displayName
                txnBalance = extractedBalance
                txnMethod = when {
                    body.contains("UPI", true) || body.contains("VPA", true) -> "UPI"
                    body.contains("card", true) -> "Card"
                    body.contains("NEFT", true) || body.contains("IMPS", true) || body.contains("RTGS", true) -> "NetBanking"
                    isWalletMsg -> "Wallet"
                    else -> "Account"
                }
                txnCategory = classifyExpenseCategory(body, txnMerchant, txnType == "CREDIT")
            }
        } else if (!isOutgoing && !isPurePromoOffer && extractedBalance != null &&
            (isWalletMsg || isKnownBank || standaloneBalanceContextRegex.containsMatchIn(body))
        ) {
            // Standalone wallet or bank balance update (e.g. "Provilac Wallet balance is Rs. 2574.00")
            txnBalance = extractedBalance
            txnCurrency = detectCurrency(body)
            txnBank = resolveBankLabel()
            txnMask = extractedMask ?: if (isWalletMsg) "Wallet" else "Account"
        }

        // 3. Reminder extraction (Flight, Train, Bill, Delivery)
        var remType: ReminderType? = null
        var remTitle: String? = null
        var remDueDate: String? = null
        var remAmount: Double? = null
        var remRef: String? = null

        if (!isOutgoing) {
            val isTravelAdOrInsurance = travelAdExcludeRegex.containsMatchIn(body)
            when {
                !isTravelAdOrInsurance && flightTriggerRegex.containsMatchIn(body) && flightContextRegex.containsMatchIn(body) -> {
                    remType = ReminderType.FLIGHT
                    val route = flightRouteRegex.find(body)
                    remTitle = if (route != null) "Flight ${route.groupValues[1]} → ${route.groupValues[2]}" else "$displayName Flight"
                    remRef = flightPnrRegex.find(body)?.groupValues?.get(1)?.let { "PNR $it" }
                    remDueDate = flightDateRegex.find(body)?.groupValues?.get(1) ?: "Upcoming"
                }
                !isTravelAdOrInsurance && trainTriggerRegex.containsMatchIn(body) && trainContextRegex.containsMatchIn(body) -> {
                    remType = ReminderType.TRAIN
                    remTitle = "$displayName Train Journey"
                    remRef = trainPnrRegex.find(body)?.groupValues?.get(1)?.let { "PNR $it" }
                    remDueDate = trainDateRegex.find(body)?.groupValues?.get(1) ?: "Upcoming"
                }
                billTriggerRegex.containsMatchIn(body) &&
                    billDueContextRegex.containsMatchIn(body) &&
                    !billAlreadyPaidRegex.containsMatchIn(body) -> {
                    remType = ReminderType.BILL
                    remTitle = "$displayName Payment Due"
                    remAmount = (billTotalDueAmountRegex.find(body)?.groupValues?.get(1)
                        ?: billDueAmountRegex.find(body)?.groupValues?.get(1)
                        ?: amountRegex.find(body)?.groupValues?.get(1))
                        ?.replace(",", "")
                        ?.toDoubleOrNull()
                    remDueDate = billDueDateRegex.find(body)?.groupValues?.get(1) ?: "Due soon"
                    remRef = billRefRegex.find(body)?.groupValues?.get(1)?.let { "ID $it" }
                }
                deliveryTriggerRegex.containsMatchIn(body) -> {
                    remType = ReminderType.DELIVERY
                    remTitle = if (body.contains("pickup", true) || body.contains("pick up", true)) {
                        "$displayName Return Pickup"
                    } else {
                        "$displayName Delivery"
                    }
                    remRef = deliveryRefRegex.find(body)?.groupValues?.get(1)?.let { "#$it" }
                    remDueDate = when {
                        body.contains("today", true) -> "Today"
                        body.contains("tomorrow", true) -> "Tomorrow"
                        else -> "In transit"
                    }
                }
            }
        }

        // 4. Multi-feature ML Classification (Sender identity + weighted n-gram/structural scoring + historical interactions + online Naive Bayes)
        val classifier = mlClassifier ?: defaultClassifier
        val mlPrediction = classifier.classify(
            MlFeatureInput(
                address = address,
                normalizedAddress = normalized,
                body = body,
                senderKind = senderKind,
                isSavedContact = isSavedContact,
                isKnownBank = isKnownBank,
                isOutgoing = isOutgoing,
                hasOtp = otp != null,
                hasTransaction = txnAmount != null || txnBalance != null,
                hasReminder = remType != null,
                interaction = interactionProfile
            )
        )
        var category = mlPrediction.category

        // Suppress extracted OTP/Txn/Reminder if ML strongly classifies as SPAM (e.g. phishing scam with fake currency/codes)
        val effectiveOtp = if (category == SmsCategory.SPAM) null else otp
        if (category == SmsCategory.SPAM) {
            txnAmount = null
            txnType = null
            txnBalance = null
            remType = null
        }

        // 5. Offer extraction (only for genuine promotional SMS without OTP, transaction, or bill/travel reminder)
        var offerBrand: String? = null
        var offerCode: String? = null
        var offerDiscount: String? = null
        var offerExpires: String? = null

        val hasActualOfferSignal = offerExtractSignalRegex.containsMatchIn(body)
        if (!isOutgoing &&
            category == SmsCategory.PROMOTIONS &&
            effectiveOtp == null &&
            txnAmount == null &&
            remType == null &&
            hasActualOfferSignal
        ) {
            offerBrand = displayName
            offerCode = offerCodeRegex.find(body)?.groupValues?.get(1)?.uppercase()
            offerDiscount = offerDiscountRegex.find(body)?.groupValues?.get(1)?.uppercase() ?: "Special Offer"
            offerExpires = offerExpiresRegex.find(body)?.groupValues?.get(1)?.let { "Valid $it" } ?: "Limited time"
        }

        // 6. User Custom Rules override ML category
        var autoStar = false
        for (rule in customRules) {
            if (!rule.enabled || rule.keyword.isBlank()) continue
            val hitSender = address.contains(rule.keyword, true) || displayName.contains(rule.keyword, true)
            val hitBody = body.contains(rule.keyword, true)
            val matched = when (rule.matchField) {
                "sender" -> hitSender
                "body" -> hitBody
                else -> hitSender || hitBody
            }
            if (matched) {
                category = rule.targetCategory
                if (rule.autoStar) autoStar = true
                break
            }
        }

        val entity = ParsedSmsMetaEntity(
            smsId = smsId,
            normalizedAddress = normalized,
            detectedCategory = category,
            starred = autoStar,
            otpCode = effectiveOtp?.code,
            otpExpiresAt = effectiveOtp?.expiresAt,
            txnType = txnType,
            txnAmount = txnAmount,
            txnCurrency = txnCurrency,
            txnBankName = txnBank,
            txnAccountMask = txnMask,
            txnMerchant = txnMerchant,
            txnBalance = txnBalance,
            txnCategory = txnCategory,
            txnMethod = txnMethod,
            reminderType = remType,
            reminderTitle = remTitle,
            reminderDueDate = remDueDate,
            reminderAmount = remAmount,
            reminderRefCode = remRef,
            offerBrand = offerBrand,
            offerCode = offerCode,
            offerDiscount = offerDiscount,
            offerExpires = offerExpires
        )

        return AnalyzedSmsResult(
            smsId = smsId,
            normalizedAddress = normalized,
            senderName = displayName,
            category = category,
            otp = effectiveOtp,
            metaEntity = entity
        )
    }

    private fun detectCurrency(body: String): String = when {
        inrCurrencyRegex.containsMatchIn(body) -> "₹"
        usdCurrencyRegex.containsMatchIn(body) -> "$"
        eurCurrencyRegex.containsMatchIn(body) -> "€"
        gbpCurrencyRegex.containsMatchIn(body) -> "£"
        else -> "₹"
    }

    private fun classifyExpenseCategory(body: String, merchant: String, isCredit: Boolean): String {
        if (isCredit) return "Salary & Credits"
        val text = "$merchant $body".lowercase()
        return when {
            catFoodRegex.containsMatchIn(text) -> "Food & Dining"
            catShoppingRegex.containsMatchIn(text) -> "Shopping"
            catTravelRegex.containsMatchIn(text) -> "Travel & Fuel"
            catBillsRegex.containsMatchIn(text) -> "Bills & Utilities"
            catSubRegex.containsMatchIn(text) -> "Subscriptions"
            catUpiRegex.containsMatchIn(text) -> "Transfers & UPI"
            else -> "Other"
        }
    }
}
