package com.example.activity

import com.example.data.model.ActivityCategory
import com.example.data.model.ActivityDirection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ClassifiedActivity(
    val category: ActivityCategory,
    val direction: ActivityDirection,
    val amount: Double? = null,
    val currency: String? = null
)

object ActivityClassifier {

    private val paymentPackages = listOf(
        "paisa", "phonepe", "paytm", "bhim", "paypal", "venmo", "cash",
        "squareup", "revolut", "wise", "zelle", "cred", "freecharge",
        "mobikwik", "amazon.in", "bank", "chase", "wellsfargo", "citi",
        "hdfc", "icici", "sbi", "axis", "kotak", "amex", "capitalone",
        "hsbc", "barclays", "monzo", "n26"
    )

    private val paymentKeywords = listOf(
        "paid", "debited", "credited", "received", "sent", "payment",
        "upi", "transaction", "purchase", "charged", "refund", "transfer",
        "spent", "withdrawal", "deposit", "invoice", "receipt", "txn"
    )

    private val callPackages = listOf(
        "dialer", "telecom", "incallui", "phone", "contacts"
    )

    private val callKeywords = listOf(
        "missed call", "incoming call", "outgoing call", "ongoing call",
        "voice call", "video call", "calling", "voicemail"
    )

    private val messagePackages = listOf(
        "whatsapp", "telegram", "signal", "messaging", "mms", "sms",
        "slack", "discord", "teams", "gm", "mail", "outlook", "messages",
        "orca", "viber"
    )

    private val debitKeywords = listOf(
        "debited", "paid", "sent", "spent", "charged", "purchase", "withdrawn", "withdrawal", "payment of"
    )

    private val creditKeywords = listOf(
        "credited", "received", "refund", "cashback", "deposited", "deposit", "returned"
    )

    private val amountRegex = Regex(
        """(₹|Rs\.?|INR|\$|USD|€|EUR|£|GBP)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)|([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s*(INR|USD|EUR|GBP)""",
        RegexOption.IGNORE_CASE
    )

    fun dateKeyOf(timestampMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timestampMs))

    fun isoTimestampOf(timestampMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date(timestampMs))

    fun timeOf(timestampMs: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMs))

    fun classifyNotification(
        packageName: String,
        title: String,
        body: String
    ): ClassifiedActivity {
        val pkgLower = packageName.lowercase(Locale.US)
        val combined = "$title $body".lowercase(Locale.US)

        val amountPair = extractAmountAndCurrency(combined)
        val isPaymentPkg = paymentPackages.any { pkgLower.contains(it) }
        val isPaymentText = paymentKeywords.any { combined.contains(it) }

        if (isPaymentPkg || (amountPair != null && isPaymentText)) {
            val direction = when {
                creditKeywords.any { combined.contains(it) } -> ActivityDirection.CREDIT
                debitKeywords.any { combined.contains(it) } -> ActivityDirection.DEBIT
                else -> ActivityDirection.SYSTEM
            }
            return ClassifiedActivity(
                category = ActivityCategory.PAYMENT,
                direction = direction,
                amount = amountPair?.first,
                currency = amountPair?.second
            )
        }

        val isCallPkg = callPackages.any { pkgLower.contains(it) }
        val isCallText = callKeywords.any { combined.contains(it) }
        if (isCallPkg || isCallText) {
            val direction = when {
                combined.contains("missed") -> ActivityDirection.MISSED
                combined.contains("incoming") -> ActivityDirection.INCOMING
                combined.contains("outgoing") -> ActivityDirection.OUTGOING
                else -> ActivityDirection.SYSTEM
            }
            return ClassifiedActivity(
                category = ActivityCategory.CALL,
                direction = direction
            )
        }

        if (messagePackages.any { pkgLower.contains(it) }) {
            return ClassifiedActivity(
                category = ActivityCategory.MESSAGE,
                direction = ActivityDirection.INCOMING
            )
        }

        return ClassifiedActivity(
            category = ActivityCategory.APP_USAGE,
            direction = ActivityDirection.SYSTEM
        )
    }

    fun extractAmountAndCurrency(text: String): Pair<Double, String>? {
        val match = amountRegex.find(text) ?: return null
        val rawCurrency = (match.groupValues[1].ifBlank { match.groupValues[4] }).uppercase(Locale.US)
        val rawNumber = (match.groupValues[2].ifBlank { match.groupValues[3] }).replace(",", "")
        val value = rawNumber.toDoubleOrNull() ?: return null
        val normalizedCurrency = when (rawCurrency) {
            "₹", "RS", "RS.", "INR" -> "INR"
            "$", "USD" -> "USD"
            "€", "EUR" -> "EUR"
            "£", "GBP" -> "GBP"
            else -> rawCurrency
        }
        return value to normalizedCurrency
    }
}
