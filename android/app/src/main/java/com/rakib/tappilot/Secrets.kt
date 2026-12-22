package com.rakib.tappilot

/** Points 11 and 12: text that must never reach an AI (one-time codes, card numbers, banking messages). */
object Secrets {
    private val codeWords = Regex(
        "(otp|one[- ]?time|verification|verify|passcode|password|\\bpin\\b|\\bcode\\b|কোড|পিন|পাসওয়ার্ড|যাচাই)",
        RegexOption.IGNORE_CASE)
    private val shortNumber = Regex("(?<!\\d)\\d{4,8}(?!\\d)")
    private val dashedCode = Regex("(?<![\\w-])[A-Z0-9]{3,4}-[A-Z0-9]{3,4}(?![\\w-])")
    private val cardNumber = Regex("(?<!\\d)(?:\\d[ -]?){13,19}(?!\\d)")
    private val moneyWords = Regex(
        "(\\bbank\\b|a/c|account no|balance|debited|credited|trxid|txn|transaction|cash ?out|cash ?in|bkash|nagad|rocket|" +
            "ব্যালেন্স|লেনদেন|টাকা পাঠ|ক্যাশ আউট|একাউন্ট|অ্যাকাউন্ট)",
        RegexOption.IGNORE_CASE)

    fun looksOtp(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return codeWords.containsMatchIn(text) && (shortNumber.containsMatchIn(text) || dashedCode.containsMatchIn(text))
    }

    fun looksCard(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return cardNumber.findAll(text).any { luhn(it.value.filter(Char::isDigit)) }
    }

    fun looksBanking(text: String?): Boolean = !text.isNullOrBlank() && moneyWords.containsMatchIn(text)

    private fun luhn(d: String): Boolean {
        if (d.length !in 13..19) return false
        var sum = 0
        var dbl = false
        for (i in d.length - 1 downTo 0) {
            var n = d[i] - '0'
            if (dbl) { n *= 2; if (n > 9) n -= 9 }
            sum += n
            dbl = !dbl
        }
        return sum % 10 == 0
    }
}
