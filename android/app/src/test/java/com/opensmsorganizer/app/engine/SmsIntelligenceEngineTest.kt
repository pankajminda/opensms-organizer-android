package com.opensmsorganizer.app.engine

import com.opensmsorganizer.app.data.CustomRuleEntity
import com.opensmsorganizer.app.data.ReminderType
import com.opensmsorganizer.app.data.SmsCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsIntelligenceEngineTest {

    private val fixedNow = 1_733_200_000_000L

    // --- Sender Kind Classification ---

    @Test
    fun classifySenderKind_identifiesTraiDltHeaders() {
        assertEquals(SenderKind.TRAI_PROMO, SmsIntelligenceEngine.classifySenderKind("VM-MYNTRA-P"))
        assertEquals(SenderKind.TRAI_TRANSACTIONAL, SmsIntelligenceEngine.classifySenderKind("AD-HDFCBK-T"))
        assertEquals(SenderKind.TRAI_TRANSACTIONAL, SmsIntelligenceEngine.classifySenderKind("JD-VAHAN-G"))
        assertEquals(SenderKind.TRAI_SERVICE, SmsIntelligenceEngine.classifySenderKind("VA-JIOHTR-S"))
    }

    @Test
    fun classifySenderKind_identifiesSpecialNumericSeriesAndShortcodes() {
        assertEquals(SenderKind.TRAI_PROMO, SmsIntelligenceEngine.classifySenderKind("1409001234"))
        assertEquals(SenderKind.TRAI_PROMO, SmsIntelligenceEngine.classifySenderKind("+911409001234"))
        assertEquals(SenderKind.TRAI_TRANSACTIONAL, SmsIntelligenceEngine.classifySenderKind("1600123456"))
        assertEquals(SenderKind.TRAI_TRANSACTIONAL, SmsIntelligenceEngine.classifySenderKind("+911600123456"))
        assertEquals(SenderKind.SHORTCODE_OR_BRAND, SmsIntelligenceEngine.classifySenderKind("1800123456"))
        assertEquals(SenderKind.SHORTCODE_OR_BRAND, SmsIntelligenceEngine.classifySenderKind("1860123456"))
        assertEquals(SenderKind.SHORTCODE_OR_BRAND, SmsIntelligenceEngine.classifySenderKind("56767"))
        assertEquals(SenderKind.SHORTCODE_OR_BRAND, SmsIntelligenceEngine.classifySenderKind("HDFCBK"))
        assertEquals(SenderKind.SHORTCODE_OR_BRAND, SmsIntelligenceEngine.classifySenderKind("5000000001"))
    }

    @Test
    fun classifySenderKind_identifiesPersonalMobileAndInternationalE164() {
        assertEquals(SenderKind.PERSONAL_NUMBER, SmsIntelligenceEngine.classifySenderKind("9800000001"))
        assertEquals(SenderKind.PERSONAL_NUMBER, SmsIntelligenceEngine.classifySenderKind("+919800000001"))
        assertEquals(SenderKind.PERSONAL_NUMBER, SmsIntelligenceEngine.classifySenderKind("09800000001"))
        assertEquals(SenderKind.PERSONAL_NUMBER, SmsIntelligenceEngine.classifySenderKind("+14155550199"))
        assertEquals(SenderKind.PERSONAL_NUMBER, SmsIntelligenceEngine.classifySenderKind("+447700900123"))
    }

    // --- Address Normalization & Display Name Inference ---

    @Test
    fun normalizeAddress_stripsDltPrefixesAndFormatsPersonalNumbers() {
        assertEquals("+919800000001", SmsIntelligenceEngine.normalizeAddress("+91 98000-00001"))
        assertEquals("HDFCBK", SmsIntelligenceEngine.normalizeAddress("AD-HDFCBK-T"))
        assertEquals("MYNTRA", SmsIntelligenceEngine.normalizeAddress("VM-MYNTRA-P"))
        assertEquals("JIOHTR", SmsIntelligenceEngine.normalizeAddress("VA-JIOHTR-S"))
    }

    @Test
    fun inferDisplayName_prefersSavedContactAndRecognizesBrands() {
        assertEquals("Alex Rivera", SmsIntelligenceEngine.inferDisplayName("AD-HDFCBK-T", "Alex Rivera"))
        assertEquals("HDFC Bank", SmsIntelligenceEngine.inferDisplayName("AD-HDFCBK-T", null))
        assertEquals("State Bank of India", SmsIntelligenceEngine.inferDisplayName("VK-SBIINB-S", null))
        assertEquals("JioHotstar", SmsIntelligenceEngine.inferDisplayName("VA-JIOHTR-S", null))
        assertEquals("IndiGo Airlines", SmsIntelligenceEngine.inferDisplayName("AD-INDIGO-S", null))
        assertEquals("Swiggy", SmsIntelligenceEngine.inferDisplayName("AX-SWIGGY-S", null))
        assertEquals("UNKNOWN99", SmsIntelligenceEngine.inferDisplayName("UNKNOWN99", null))
    }

    // --- Automated SIM Binding / Verification Payloads ---

    @Test
    fun isAutomatedVerificationPayload_detectsBankSimBindingAndRejectsNormalText() {
        assertTrue(SmsIntelligenceEngine.isAutomatedVerificationPayload("HDFCUPI 9a8b7c6d5e4f3a2b1c0d"))
        assertTrue(SmsIntelligenceEngine.isAutomatedVerificationPayload("KMBSIMBINDC 8827162534"))
        assertTrue(SmsIntelligenceEngine.isAutomatedVerificationPayload("Do not edit or forward this SMS. Device binding request."))
        assertTrue(SmsIntelligenceEngine.isAutomatedVerificationPayload("MYCRD\nKz4i+L9hd38xQ7mP2nR"))
        assertTrue(SmsIntelligenceEngine.isAutomatedVerificationPayload("Token: aB3cD4eF5gH6iJ7kL8mN9pQ0"))

        assertFalse(SmsIntelligenceEngine.isAutomatedVerificationPayload(""))
        assertFalse(SmsIntelligenceEngine.isAutomatedVerificationPayload("Hey, are we still meeting for dinner at 8pm?"))
        assertFalse(SmsIntelligenceEngine.isAutomatedVerificationPayload("Read this article https://example.com/Ab3C4d5E6f7G8h9I0j1K2L3M4N"))
    }

    // --- OTP Extraction ---

    @Test
    fun extractOtpCode_handlesBeforeAndAfterContextPatterns() {
        assertEquals(
            "5731",
            SmsIntelligenceEngine.extractOtpCode("<#> 5731 is your JioHotstar verification code")
        )
        assertEquals(
            "849201",
            SmsIntelligenceEngine.extractOtpCode("Your HDFC Bank verification code is 849201. Do not share.")
        )
        assertEquals(
            "904812",
            SmsIntelligenceEngine.extractOtpCode("Your Google verification code: G-904812")
        )
        assertEquals(
            "701443",
            SmsIntelligenceEngine.extractOtpCode("Use 701443 as your parcel confirmation PIN")
        )
    }

    @Test
    fun extractOtpCode_handlesMultilineWebOtpAndRetrieverHashAndSpacedCode() {
        assertEquals(
            "482916",
            SmsIntelligenceEngine.extractOtpCode("Your login code for Example.\n@example.com #482916")
        )
        assertEquals(
            "739104",
            SmsIntelligenceEngine.extractOtpCode("Use this code to sign in to MyApp\n\n739104\n/wAX/OsgZgE")
        )
        assertEquals(
            "482916",
            SmsIntelligenceEngine.extractOtpCode("Verify your login attempt\n482 916")
        )
        assertEquals(
            "583920",
            SmsIntelligenceEngine.extractOtpCode("583920 - Do not share with anyone")
        )
    }

    @Test
    fun extractOtpCode_handlesEnterCodeToSignInAndGenericAuthCodePatterns() {
        assertEquals(
            "366379",
            SmsIntelligenceEngine.extractOtpCode(
                "Enter the code 366379 to sign in to your FYERS account. Valid for 5 minutes."
            )
        )
        assertEquals(
            "366379",
            SmsIntelligenceEngine.extractOtpCode("Enter the code 366379 to sign in.")
        )
        assertEquals(
            "482916",
            SmsIntelligenceEngine.extractOtpCode("Enter 482916 to sign in to your account")
        )
        assertEquals(
            "918273",
            SmsIntelligenceEngine.extractOtpCode("Your 6-digit code is 918273")
        )
        assertEquals(
            "742815",
            SmsIntelligenceEngine.extractOtpCode("Your FYERS sign-in code is 742815. Do not share.")
        )
        assertEquals(
            "605129",
            SmsIntelligenceEngine.extractOtpCode("Your FYERS code: 605129. Valid for 10 mins.")
        )

        val analyzed = SmsIntelligenceEngine.analyze(
            smsId = 1099L,
            address = "VM-FYERS-S",
            senderName = null,
            body = "Enter the code 366379 to sign in to your FYERS account.",
            timestamp = 1_700_000_000_000L
        )
        assertEquals(SmsCategory.TRANSACTIONS, analyzed.category)
        assertEquals("FYERS", analyzed.senderName)
        assertEquals("366379", analyzed.otp?.code)
        assertEquals("366379", analyzed.metaEntity.otpCode)

        // JiHotstar / JioHotstar SMS Retriever format with Unicode non-breaking/zero-width spaces and promo history
        val hotstarBody = "<#>\u00A05731\u200B is your JiHotstar verification code. Do not share it with anyone.\n/wAX/OsgZgE"
        assertEquals("5731", SmsIntelligenceEngine.extractOtpCode(hotstarBody))
        assertEquals("5731", SmsIntelligenceEngine.extractOtpCode("<#>5731 is your JiHotstar verification code."))
        assertEquals("JioHotstar", SmsIntelligenceEngine.inferDisplayName("AX-JIOHOT-S", null))

        val hotstarAnalyzed = SmsIntelligenceEngine.analyze(
            smsId = 1100L,
            address = "VA-JIOHTR-S",
            senderName = null,
            body = hotstarBody,
            timestamp = 1_700_000_000_000L,
            interactionProfile = SenderInteractionProfile(
                normalizedAddress = "JIOHTR",
                incomingCount = 20,
                outgoingReplyCount = 0,
                readIncomingCount = 2,
                dismissedOfferCount = 3
            )
        )
        assertEquals(SmsCategory.TRANSACTIONS, hotstarAnalyzed.category)
        assertEquals("JioHotstar", hotstarAnalyzed.senderName)
        assertEquals("5731", hotstarAnalyzed.otp?.code)
        assertEquals("5731", hotstarAnalyzed.metaEntity.otpCode)
    }

    @Test
    fun extractOtpCode_excludesYearsCurrencyAccountHelplineAndNonOtpCodes() {
        assertNull(SmsIntelligenceEngine.extractOtpCode("Your OTP statement summary for 2026 has arrived"))
        assertEquals("2026", SmsIntelligenceEngine.extractOtpCode("Your OTP is 2026. Valid for 5 mins."))
        assertNull(
            SmsIntelligenceEngine.extractOtpCode(
                "Rs. 4500 debited from a/c XX1234. Call helpline 18001234 for OTP assistance."
            )
        )
        assertNull(SmsIntelligenceEngine.extractOtpCode("Meet me at Gate 4520 at 6pm"))
        assertNull(SmsIntelligenceEngine.extractOtpCode("Use promo code 5050 for 20% off when you sign in"))
        assertNull(SmsIntelligenceEngine.extractOtpCode("Enter your postal code 411001 to verify delivery"))
        assertNull(SmsIntelligenceEngine.extractOtpCode("Enter pin code 400001 to verify serviceability"))

        // CDSL margin pledge link prompt with masked Demat A/C *14834124 must NOT extract account digits as OTP
        val cdslPledgeBody =
            "CDSL-Click on link https://www.cdslindia.com/Authentication/OTP.aspx?id=P to verify Margin Pledge/Funding Txns setup from Demat A/C *14834124 and generate OTP"
        assertNull(SmsIntelligenceEngine.extractOtpCode(cdslPledgeBody))
        assertNull(
            SmsIntelligenceEngine.extractOtpCode(
                "CDSL Demat A/C 14834124 margin pledge link to verify and generate OTP"
            )
        )
        val cdslAnalyzed = SmsIntelligenceEngine.analyze(
            smsId = 1101L,
            address = "JM-CDSLTX-S",
            senderName = null,
            body = cdslPledgeBody,
            timestamp = fixedNow
        )
        assertEquals(SmsCategory.TRANSACTIONS, cdslAnalyzed.category)
        assertEquals("CDSL", cdslAnalyzed.senderName)
        assertNull(cdslAnalyzed.otp)
        assertNull(cdslAnalyzed.metaEntity.otpCode)

        // CDSL MPledge actual OTP SMS must extract 4763 (after "is") and never Demat A/C *26524138
        val cdslOtpBody =
            "CDSL-Your OTP to validate MPledge/Margin Funding Pledge Txns setup from Demat A/C *26524138 is 4763. OTP is valid for 15 mins. Plz dont share OTP with anyone"
        assertEquals("4763", SmsIntelligenceEngine.extractOtpCode(cdslOtpBody))
        assertEquals(
            "4763",
            SmsIntelligenceEngine.extractOtpCode(
                "CDSL-Your OTP to validate MPledge setup for Ref 987654 from Demat A/C 26524138 is 4763. Valid for 15 mins."
            )
        )
        val cdslOtpAnalyzed = SmsIntelligenceEngine.analyze(
            smsId = 1102L,
            address = "JM-CDSLTX-S",
            senderName = null,
            body = cdslOtpBody,
            timestamp = fixedNow
        )
        assertEquals(SmsCategory.TRANSACTIONS, cdslOtpAnalyzed.category)
        assertEquals("CDSL", cdslOtpAnalyzed.senderName)
        assertEquals("4763", cdslOtpAnalyzed.otp?.code)
        assertEquals("4763", cdslOtpAnalyzed.metaEntity.otpCode)

        // CDSL MPledge OTP with Demat A/C *14834124 must extract 5720 (single-line, multi-line, A/C., and Unicode mask variants)
        val cdslOtp5720Body =
            "CDSL-Your OTP to validate MPledge/Margin Funding Pledge Txns setup from Demat A/C *14834124 is 5720. OTP is valid for 15 mins. Plz dont share OTP with anyone"
        assertEquals("5720", SmsIntelligenceEngine.extractOtpCode(cdslOtp5720Body))
        assertEquals(
            "5720",
            SmsIntelligenceEngine.extractOtpCode(
                "CDSL-Your OTP to validate MPledge/Margin Funding Pledge Txns setup from Demat A/C.\n*14834124 is 5720.\nOTP is valid for 15 mins."
            )
        )
        assertEquals(
            "5720",
            SmsIntelligenceEngine.extractOtpCode(
                "CDSL-Your OTP to validate MPledge/Margin Funding Pledge Txns setup from Demat A/C ∗14834124 is 5720. OTP is valid for 15 mins."
            )
        )
        val cdslOtp5720Analyzed = SmsIntelligenceEngine.analyze(
            smsId = 1103L,
            address = "JM-CDSLTX-S",
            senderName = null,
            body = cdslOtp5720Body,
            timestamp = fixedNow
        )
        assertEquals(SmsCategory.TRANSACTIONS, cdslOtp5720Analyzed.category)
        assertEquals("CDSL", cdslOtp5720Analyzed.senderName)
        assertEquals("5720", cdslOtp5720Analyzed.otp?.code)
        assertEquals("5720", cdslOtp5720Analyzed.metaEntity.otpCode)
    }

    // --- Spam Detection ---

    @Test
    fun detectSpam_flagsScamsAndExplicitTagsWhileProtectingSavedContacts() {
        assertTrue(
            SmsIntelligenceEngine.detectSpam(
                address = "+919800000001",
                body = "[SPAM] Claim your free reward now",
                senderKind = SenderKind.PERSONAL_NUMBER,
                isSavedContact = true
            )
        )
        assertTrue(
            SmsIntelligenceEngine.detectSpam(
                address = "SCAMBOT",
                body = "Hello there",
                senderKind = SenderKind.SHORTCODE_OR_BRAND,
                isSavedContact = false
            )
        )
        assertFalse(
            SmsIntelligenceEngine.detectSpam(
                address = "+919800000001",
                body = "Did you win the lottery yesterday?",
                senderKind = SenderKind.PERSONAL_NUMBER,
                isSavedContact = true
            )
        )
        assertTrue(
            SmsIntelligenceEngine.detectSpam(
                address = "+919800000099",
                body = "Your KYC expired and account will be blocked today. Click bit.ly/verify-now",
                senderKind = SenderKind.PERSONAL_NUMBER,
                isSavedContact = false
            )
        )
        assertTrue(
            SmsIntelligenceEngine.detectSpam(
                address = "+919800000099",
                body = "Earn Rs. 5000 daily from home. WhatsApp us now for part time job!",
                senderKind = SenderKind.PERSONAL_NUMBER,
                isSavedContact = false
            )
        )
        assertTrue(
            SmsIntelligenceEngine.detectSpam(
                address = "+919800000099",
                body = "Buy 500 qty NSE cash above 120 target sure shot stoploss Rs. 110",
                senderKind = SenderKind.PERSONAL_NUMBER,
                isSavedContact = false
            )
        )
        assertFalse(
            SmsIntelligenceEngine.detectSpam(
                address = "AD-HDFCBK-T",
                body = "Rs. 450 debited from A/c XX1234 via UPI.",
                senderKind = SenderKind.TRAI_TRANSACTIONAL,
                isSavedContact = false
            )
        )
    }

    // --- End-to-End Analyze: Transactions & Balances ---

    @Test
    fun analyze_extractsInrUpiDebitTransactionAndBalance() {
        val result = SmsIntelligenceEngine.analyze(
            smsId = 101L,
            address = "AD-HDFCBK-T",
            senderName = null,
            body = "Rs. 1,250.50 debited from A/c XX4821 via UPI to SWIGGY on 03-Dec. Avl Bal: Rs. 24,500.00",
            timestamp = fixedNow
        )

        assertEquals(SmsCategory.TRANSACTIONS, result.category)
        assertEquals("HDFC Bank", result.senderName)
        assertEquals("DEBIT", result.metaEntity.txnType)
        assertEquals(1250.50, result.metaEntity.txnAmount ?: 0.0, 0.001)
        assertEquals("₹", result.metaEntity.txnCurrency)
        assertEquals("HDFC Bank", result.metaEntity.txnBankName)
        assertEquals("••4821", result.metaEntity.txnAccountMask)
        assertEquals("UPI", result.metaEntity.txnMethod)
        assertEquals("SWIGGY", result.metaEntity.txnMerchant)
        assertEquals("Food & Dining", result.metaEntity.txnCategory)
        assertEquals(24500.0, result.metaEntity.txnBalance ?: 0.0, 0.001)
    }

    @Test
    fun analyze_extractsUsdCreditTransaction() {
        val result = SmsIntelligenceEngine.analyze(
            smsId = 102L,
            address = "CHASEBNK",
            senderName = null,
            body = "USD 3,500.00 credited to your Chase account ending 9912 via NEFT. Available balance: $12,400.00",
            timestamp = fixedNow
        )

        assertEquals(SmsCategory.TRANSACTIONS, result.category)
        assertEquals("CREDIT", result.metaEntity.txnType)
        assertEquals(3500.0, result.metaEntity.txnAmount ?: 0.0, 0.001)
        assertEquals("$", result.metaEntity.txnCurrency)
        assertEquals("Chase Bank", result.metaEntity.txnBankName)
        assertEquals("••9912", result.metaEntity.txnAccountMask)
        assertEquals("NetBanking", result.metaEntity.txnMethod)
        assertEquals("Salary & Credits", result.metaEntity.txnCategory)
        assertEquals(12400.0, result.metaEntity.txnBalance ?: 0.0, 0.001)
    }

    @Test
    fun analyze_excludesOtpPromptsFailedTxnsAndMandatesFromSpending() {
        val otpPrompt = SmsIntelligenceEngine.analyze(
            smsId = 103L,
            address = "AD-HDFCBK-T",
            senderName = null,
            body = "OTP 482916 for txn of Rs. 5,000.00 spent on HDFC Bank Card XX1234 at Amazon.",
            timestamp = fixedNow
        )
        assertEquals(SmsCategory.TRANSACTIONS, otpPrompt.category)
        assertEquals("482916", otpPrompt.otp?.code)
        assertNull(otpPrompt.metaEntity.txnAmount)

        val declined = SmsIntelligenceEngine.analyze(
            smsId = 104L,
            address = "AD-HDFCBK-T",
            senderName = null,
            body = "Transaction of Rs. 2,400.00 on your HDFC Bank card XX1234 was declined due to insufficient funds.",
            timestamp = fixedNow
        )
        assertNull(declined.metaEntity.txnAmount)

        val mandate = SmsIntelligenceEngine.analyze(
            smsId = 105L,
            address = "AD-HDFCBK-T",
            senderName = null,
            body = "Your UPI Autopay mandate created for Rs. 499.00 towards Netflix.",
            timestamp = fixedNow
        )
        assertNull(mandate.metaEntity.txnAmount)
    }

    @Test
    fun analyze_extractsStandaloneWalletBalanceWithoutDebit() {
        val result = SmsIntelligenceEngine.analyze(
            smsId = 106L,
            address = "AX-PRMILK-S",
            senderName = null,
            body = "Provilac Wallet balance is Rs. 2,574.00",
            timestamp = fixedNow
        )

        assertNull(result.metaEntity.txnAmount)
        assertEquals(2574.0, result.metaEntity.txnBalance ?: 0.0, 0.001)
        assertEquals("Provilac Wallet", result.metaEntity.txnBankName)
        assertEquals("Wallet", result.metaEntity.txnAccountMask)
    }

    // --- End-to-End Analyze: Reminders ---

    @Test
    fun analyze_extractsFlightAndTrainRemindersAndIgnoresTravelAds() {
        val flight = SmsIntelligenceEngine.analyze(
            smsId = 201L,
            address = "AD-INDIGO-S",
            senderName = null,
            body = "IndiGo Flight 6E-204 BLR -> DEL on 18 Dec. PNR: AB12CD. Boarding starts 45m prior.",
            timestamp = fixedNow
        )
        assertEquals(SmsCategory.TRANSACTIONS, flight.category)
        assertEquals(ReminderType.FLIGHT, flight.metaEntity.reminderType)
        assertEquals("Flight BLR → DEL", flight.metaEntity.reminderTitle)
        assertEquals("PNR AB12CD", flight.metaEntity.reminderRefCode)
        assertEquals("18 Dec", flight.metaEntity.reminderDueDate)

        val train = SmsIntelligenceEngine.analyze(
            smsId = 202L,
            address = "AD-IRCTC-T",
            senderName = null,
            body = "IRCTC Ticket confirmed PNR: 4521890341 for 22-Dec Coach B3 Berth 42.",
            timestamp = fixedNow
        )
        assertEquals(ReminderType.TRAIN, train.metaEntity.reminderType)
        assertEquals("PNR 4521890341", train.metaEntity.reminderRefCode)
        assertEquals("22-Dec", train.metaEntity.reminderDueDate)

        val travelAd = SmsIntelligenceEngine.analyze(
            smsId = 203L,
            address = "VM-IRCTC-P",
            senderName = null,
            body = "Book packages on irctctourism at reasonable rates! Flight deals starting Rs. 2999.",
            timestamp = fixedNow
        )
        assertNull(travelAd.metaEntity.reminderType)
    }

    @Test
    fun analyze_extractsUnpaidBillReminderAndExcludesPaidConfirmation() {
        val unpaidBill = SmsIntelligenceEngine.analyze(
            smsId = 204L,
            address = "AD-AIRTEL-S",
            senderName = null,
            body = "Your Airtel Postpaid bill of Rs. 1,178.82 is generated. Pay by 15 Dec to avoid late fee.",
            timestamp = fixedNow
        )
        assertEquals(ReminderType.BILL, unpaidBill.metaEntity.reminderType)
        assertEquals(1178.82, unpaidBill.metaEntity.reminderAmount ?: 0.0, 0.001)
        assertEquals("15 Dec", unpaidBill.metaEntity.reminderDueDate)
        assertNull(unpaidBill.metaEntity.txnAmount)

        val paidConfirmation = SmsIntelligenceEngine.analyze(
            smsId = 205L,
            address = "AD-AIRTEL-S",
            senderName = null,
            body = "Thank you for your payment of Rs. 1,178.82 towards your Airtel Postpaid bill. Your bill has been paid.",
            timestamp = fixedNow
        )
        assertNull(paidConfirmation.metaEntity.reminderType)
    }

    @Test
    fun analyze_classifiesTataCardEmandateAndRecurringDueRemindersAsTransactionsNotOffers() {
        val metaRecurring = SmsIntelligenceEngine.analyze(
            smsId = 208L,
            address = "AD-TATACD-S",
            senderName = null,
            body = "Dear Cardholder, your payment of INR. 1011.46 at MetaPlatformsIrelandLimited is due on 02/12/2026 and will be processed through your credit card ending 4821. To opt-out visit https://sihub.in/managesi. T&C apply.",
            timestamp = fixedNow
        )
        assertEquals(SmsCategory.TRANSACTIONS, metaRecurring.category)
        assertEquals("Tata Card", metaRecurring.senderName)
        assertEquals(ReminderType.BILL, metaRecurring.metaEntity.reminderType)
        assertEquals(1011.46, metaRecurring.metaEntity.reminderAmount ?: 0.0, 0.001)
        assertEquals("02/12/2026", metaRecurring.metaEntity.reminderDueDate)
        assertNull(metaRecurring.metaEntity.txnAmount)
        assertNull(metaRecurring.metaEntity.offerBrand)
        assertNull(metaRecurring.metaEntity.offerDiscount)

        val anthropicMandate = SmsIntelligenceEngine.analyze(
            smsId = 209L,
            address = "AX-TATACD-S",
            senderName = null,
            body = "Dear Cardholder, your Anthropic e-Mandate payment (SiHub ID: Ycbid9HBgO) for INR 20338.14 is due on 29/11/2026 and requires your approval to be processed. Visit https://sihub.in/approve. T&C apply.",
            timestamp = fixedNow
        )
        assertEquals(SmsCategory.TRANSACTIONS, anthropicMandate.category)
        assertEquals("Tata Card", anthropicMandate.senderName)
        assertEquals(ReminderType.BILL, anthropicMandate.metaEntity.reminderType)
        assertEquals(20338.14, anthropicMandate.metaEntity.reminderAmount ?: 0.0, 0.001)
        assertEquals("29/11/2026", anthropicMandate.metaEntity.reminderDueDate)
        assertEquals("ID Ycbid9HBgO", anthropicMandate.metaEntity.reminderRefCode)
        assertNull(anthropicMandate.metaEntity.txnAmount)
        assertNull(anthropicMandate.metaEntity.offerBrand)

        val cardPaymentReceipt = SmsIntelligenceEngine.analyze(
            smsId = 210L,
            address = "AD-TATACD-S",
            senderName = null,
            body = "Dear Cardholder, we have received your payment of INR. 15,240.00 towards your Tata Card ending 4821. T&C apply.",
            timestamp = fixedNow
        )
        assertEquals(SmsCategory.TRANSACTIONS, cardPaymentReceipt.category)
        assertEquals("Tata Card", cardPaymentReceipt.senderName)
        assertEquals(15240.0, cardPaymentReceipt.metaEntity.txnAmount ?: 0.0, 0.001)
        assertNull(cardPaymentReceipt.metaEntity.reminderType)
        assertNull(cardPaymentReceipt.metaEntity.offerBrand)
    }

    @Test
    fun analyze_extractsDeliveryAndReturnPickupReminders() {
        val delivery = SmsIntelligenceEngine.analyze(
            smsId = 206L,
            address = "AX-AMAZON-S",
            senderName = null,
            body = "Your Amazon shipment Order #AMZ-99812 is out for delivery today.",
            timestamp = fixedNow
        )
        assertEquals(ReminderType.DELIVERY, delivery.metaEntity.reminderType)
        assertEquals("Amazon Delivery", delivery.metaEntity.reminderTitle)
        assertEquals("#AMZ-99812", delivery.metaEntity.reminderRefCode)
        assertEquals("Today", delivery.metaEntity.reminderDueDate)

        val pickup = SmsIntelligenceEngine.analyze(
            smsId = 207L,
            address = "AX-AMAZON-S",
            senderName = null,
            body = "Pickup reminder: Amazon return pickup for Order #RET-44512 scheduled tomorrow.",
            timestamp = fixedNow
        )
        assertEquals(ReminderType.DELIVERY, pickup.metaEntity.reminderType)
        assertEquals("Amazon Return Pickup", pickup.metaEntity.reminderTitle)
        assertEquals("#RET-44512", pickup.metaEntity.reminderRefCode)
        assertEquals("Tomorrow", pickup.metaEntity.reminderDueDate)
    }

    // --- End-to-End Analyze: Offers, Spam Suppression, Custom Rules & Outgoing ---

    @Test
    fun analyze_extractsPromotionalOfferFields() {
        val promo = SmsIntelligenceEngine.analyze(
            smsId = 301L,
            address = "VM-MYNTRA-P",
            senderName = null,
            body = "Flash Sale! Get flat 40% off on shoes. Use code SAVE40 valid till 25 Dec. Shop now!",
            timestamp = fixedNow
        )
        assertEquals(SmsCategory.PROMOTIONS, promo.category)
        assertEquals("Myntra", promo.metaEntity.offerBrand)
        assertEquals("SAVE40", promo.metaEntity.offerCode)
        assertNotNull(promo.metaEntity.offerDiscount)
        assertTrue(promo.metaEntity.offerDiscount!!.contains("40%"))
        assertEquals("Valid 25 Dec", promo.metaEntity.offerExpires)
    }

    @Test
    fun analyze_suppressesExtractedMetadataOnSpam() {
        val spam = SmsIntelligenceEngine.analyze(
            smsId = 302L,
            address = "+919800000099",
            senderName = null,
            body = "Airtel Warning: SPAM | Congratulations you won Rs. 50000 credited to your account. OTP 999888.",
            timestamp = fixedNow
        )
        assertEquals(SmsCategory.SPAM, spam.category)
        assertNull(spam.otp)
        assertNull(spam.metaEntity.otpCode)
        assertNull(spam.metaEntity.txnAmount)
        assertNull(spam.metaEntity.reminderType)
        assertNull(spam.metaEntity.offerCode)
    }

    @Test
    fun analyze_appliesEnabledCustomRulesAndIgnoresDisabledRules() {
        val disabledRule = CustomRuleEntity(
            id = 1L,
            name = "Disabled",
            matchField = "body",
            keyword = "sale",
            targetCategory = SmsCategory.SPAM,
            autoStar = true,
            enabled = false
        )
        val bodyRule = CustomRuleEntity(
            id = 2L,
            name = "Rent receipts",
            matchField = "body",
            keyword = "house rent",
            targetCategory = SmsCategory.TRANSACTIONS,
            autoStar = true,
            enabled = true
        )
        val senderRule = CustomRuleEntity(
            id = 3L,
            name = "VIP brand",
            matchField = "sender",
            keyword = "MYNTRA",
            targetCategory = SmsCategory.PERSONAL,
            autoStar = false,
            enabled = true
        )

        val rentMsg = SmsIntelligenceEngine.analyze(
            smsId = 401L,
            address = "+919800000001",
            senderName = "Landlord",
            body = "Please confirm house rent received for December",
            timestamp = fixedNow,
            customRules = listOf(disabledRule, bodyRule),
            isSavedContact = true
        )
        assertEquals(SmsCategory.TRANSACTIONS, rentMsg.category)
        assertTrue(rentMsg.metaEntity.starred)

        val promoOverridden = SmsIntelligenceEngine.analyze(
            smsId = 402L,
            address = "VM-MYNTRA-P",
            senderName = null,
            body = "Flash sale 50% off! Shop now.",
            timestamp = fixedNow,
            customRules = listOf(disabledRule, senderRule)
        )
        assertEquals(SmsCategory.PERSONAL, promoOverridden.category)
        assertFalse(promoOverridden.metaEntity.starred)
    }

    @Test
    fun analyze_classifiesOutgoingMessagesCorrectly() {
        val humanReply = SmsIntelligenceEngine.analyze(
            smsId = 501L,
            address = "+919800000001",
            senderName = "Jordan",
            body = "On my way, see you in 10 mins",
            timestamp = fixedNow,
            isOutgoing = true,
            isSavedContact = true
        )
        assertEquals(SmsCategory.PERSONAL, humanReply.category)

        val simBindingOutgoing = SmsIntelligenceEngine.analyze(
            smsId = 502L,
            address = "+919800000002",
            senderName = null,
            body = "HDFCUPI 9a8b7c6d5e4f3a2b1c0d",
            timestamp = fixedNow,
            isOutgoing = true
        )
        assertEquals(SmsCategory.TRANSACTIONS, simBindingOutgoing.category)

        val shortcodeOutgoing = SmsIntelligenceEngine.analyze(
            smsId = 503L,
            address = "56767",
            senderName = null,
            body = "STOP",
            timestamp = fixedNow,
            isOutgoing = true
        )
        assertEquals(SmsCategory.TRANSACTIONS, shortcodeOutgoing.category)
    }

    @Test
    fun analyze_classifiesBrokerageExecutedTradesNoticeAsTransactions() {
        val body =
            "All your executed trades in client code 116810613 for Trade date Dec  4 2026 , will be available at https://jmfs.ltd/JMFINS/9lTDF6A61C9 This link will expire next day 9:20 AM.-JMFS"

        val lowReadProfile = SenderInteractionProfile(
            normalizedAddress = "JMFS",
            incomingCount = 12,
            outgoingReplyCount = 0,
            readIncomingCount = 1
        )

        val serviceSenderResult = SmsIntelligenceEngine.analyze(
            smsId = 601L,
            address = "JM-JMFS-S",
            senderName = null,
            body = body,
            timestamp = fixedNow,
            interactionProfile = lowReadProfile
        )
        assertEquals(SmsCategory.TRANSACTIONS, serviceSenderResult.category)
        assertEquals("JM Financial", serviceSenderResult.senderName)
        assertNull(serviceSenderResult.otp)
        assertNull(serviceSenderResult.metaEntity.offerCode)

        val genericSenderResult = SmsIntelligenceEngine.analyze(
            smsId = 602L,
            address = "JM-BROKER-S",
            senderName = null,
            body = body,
            timestamp = fixedNow,
            interactionProfile = lowReadProfile
        )
        assertEquals(SmsCategory.TRANSACTIONS, genericSenderResult.category)
        assertNull(genericSenderResult.otp)
    }

    @Test
    fun analyze_classifiesIiflFoTradeValueAndNseFaoBillDrAsTransactionsNotOffers() {
        val lowReadProfile = SenderInteractionProfile(
            normalizedAddress = "IIFLCS",
            incomingCount = 15,
            outgoingReplyCount = 0,
            readIncomingCount = 1
        )

        val foTradeMsg = SmsIntelligenceEngine.analyze(
            smsId = 603L,
            address = "AD-IIFLCS-S",
            senderName = null,
            body = "Dear Customer, For AL622070, your FO trade value for 04th Dec is Rs 1320.00. Please check your registered email for more details. - IIFLCS",
            timestamp = fixedNow,
            interactionProfile = lowReadProfile
        )
        assertEquals(SmsCategory.TRANSACTIONS, foTradeMsg.category)
        assertEquals("IIFL Securities", foTradeMsg.senderName)
        assertNull(foTradeMsg.metaEntity.offerDiscount)
        assertNull(foTradeMsg.metaEntity.offerCode)
        assertNull(foTradeMsg.otp)

        val faoBill1 = SmsIntelligenceEngine.analyze(
            smsId = 604L,
            address = "TM-IIFLCS-S",
            senderName = null,
            body = "Dear Customer, For PANK0301, NSE FAO Bill dated Dec 04 for Rs.37030.00 Dr. Check FAO Bill for details. - IIFLCS",
            timestamp = fixedNow,
            interactionProfile = lowReadProfile
        )
        assertEquals(SmsCategory.TRANSACTIONS, faoBill1.category)
        assertEquals("IIFL Securities", faoBill1.senderName)
        assertEquals("DEBIT", faoBill1.metaEntity.txnType)
        assertEquals(37030.0, faoBill1.metaEntity.txnAmount ?: 0.0, 0.01)
        assertNull(faoBill1.metaEntity.offerDiscount)
        assertNull(faoBill1.metaEntity.offerCode)

        val faoBill2 = SmsIntelligenceEngine.analyze(
            smsId = 605L,
            address = "TM-IIFLCS-S",
            senderName = null,
            body = "Dear Customer, For AL622070, NSE FAO Bill dated Dec 04 for Rs.28574.16 Dr. Check FAO Bill for details. - IIFLCS",
            timestamp = fixedNow,
            interactionProfile = lowReadProfile
        )
        assertEquals(SmsCategory.TRANSACTIONS, faoBill2.category)
        assertEquals("DEBIT", faoBill2.metaEntity.txnType)
        assertEquals(28574.16, faoBill2.metaEntity.txnAmount ?: 0.0, 0.01)
        assertNull(faoBill2.metaEntity.offerDiscount)
    }

    @Test
    fun analyze_classifiesHdfcUpiCardTxnAndNseBrokerFundBalAsTransactionsNotOffers() {
        val hdfcPromoHeavyProfile = SenderInteractionProfile(
            normalizedAddress = "HDFCBK",
            incomingCount = 25,
            outgoingReplyCount = 0,
            readIncomingCount = 2,
            dismissedOfferCount = 4
        )
        val hdfcUpiCardBody = """
            Txn Rs.50.00
            On HDFC Bank Card 3736
            At *3841@ybl
            by UPI 671312904093
            On 13-12
            Not You?
            Call 18002586161/SMS BLOCK CC 3736 to 7308080808
        """.trimIndent()
        val hdfcResult = SmsIntelligenceEngine.analyze(
            smsId = 606L,
            address = "VM-HDFCBK-S",
            senderName = null,
            body = hdfcUpiCardBody,
            timestamp = fixedNow,
            interactionProfile = hdfcPromoHeavyProfile
        )
        assertEquals(SmsCategory.TRANSACTIONS, hdfcResult.category)
        assertEquals("HDFC Bank", hdfcResult.senderName)
        assertEquals("DEBIT", hdfcResult.metaEntity.txnType)
        assertEquals(50.0, hdfcResult.metaEntity.txnAmount ?: 0.0, 0.001)
        assertEquals("₹", hdfcResult.metaEntity.txnCurrency)
        assertEquals("••3736", hdfcResult.metaEntity.txnAccountMask)
        assertEquals("*3841@ybl", hdfcResult.metaEntity.txnMerchant)
        assertEquals("UPI", hdfcResult.metaEntity.txnMethod)
        assertNull(hdfcResult.metaEntity.offerDiscount)
        assertNull(hdfcResult.metaEntity.offerCode)
        assertNull(hdfcResult.otp)

        val nseFundBalBody =
            "JMFINANCIALSERVICESLIMITED on 05-12-2026 reported your Fund bal Rs.20052.280 & Securities bal 0.000. This excludes your Bank, DP & PMS bal with the broker-NSE"
        val nseResult = SmsIntelligenceEngine.analyze(
            smsId = 607L,
            address = "JM-NSESMS-S",
            senderName = null,
            body = nseFundBalBody,
            timestamp = fixedNow,
            interactionProfile = SenderInteractionProfile(
                normalizedAddress = "NSESMS",
                incomingCount = 10,
                outgoingReplyCount = 0,
                readIncomingCount = 1
            )
        )
        assertEquals(SmsCategory.TRANSACTIONS, nseResult.category)
        assertEquals("NSE", nseResult.senderName)
        assertEquals(20052.28, nseResult.metaEntity.txnBalance ?: 0.0, 0.001)
        assertNull(nseResult.metaEntity.offerDiscount)
        assertNull(nseResult.metaEntity.offerCode)
        assertNull(nseResult.otp)

        val iiflDec10 = SmsIntelligenceEngine.analyze(
            smsId = 608L,
            address = "TM-IIFLCS-S",
            senderName = null,
            body = "Dear Customer, For PANK0301, NSE FAO Bill dated Dec 10 for Rs.38435.00 Dr. Check FAO Bill for details. - IIFLCS",
            timestamp = fixedNow,
            interactionProfile = SenderInteractionProfile(
                normalizedAddress = "IIFLCS",
                incomingCount = 15,
                outgoingReplyCount = 0,
                readIncomingCount = 1
            )
        )
        assertEquals(SmsCategory.TRANSACTIONS, iiflDec10.category)
        assertEquals("IIFL Securities", iiflDec10.senderName)
        assertEquals("DEBIT", iiflDec10.metaEntity.txnType)
        assertEquals(38435.0, iiflDec10.metaEntity.txnAmount ?: 0.0, 0.01)
        assertNull(iiflDec10.metaEntity.offerDiscount)
        assertNull(iiflDec10.metaEntity.offerCode)
    }

    @Test
    fun analyze_classifiesTataCardEstatementNotReceivedAsBillReminderNotCredit() {
        val tataStatementBody =
            "E-statement of Tata Credit Card ending XX73 dated 12/12/2026 has been mailed. If not received, SMS ENRS to 5676791. Total Amt Due Rs 38812, Min Amt Due Rs 1941. Payment Due Date 01 Jan 2027."
        val result = SmsIntelligenceEngine.analyze(
            smsId = 609L,
            address = "VM-TATACD-S",
            senderName = null,
            body = tataStatementBody,
            timestamp = fixedNow
        )

        assertEquals(SmsCategory.TRANSACTIONS, result.category)
        assertEquals("Tata Card", result.senderName)
        assertNull(result.metaEntity.txnAmount)
        assertNull(result.metaEntity.txnType)
        assertEquals(ReminderType.BILL, result.metaEntity.reminderType)
        assertEquals("Tata Card Payment Due", result.metaEntity.reminderTitle)
        assertEquals(38812.0, result.metaEntity.reminderAmount ?: 0.0, 0.01)
        assertEquals("01 Jan 2027", result.metaEntity.reminderDueDate)
        assertNull(result.otp)
    }
}
