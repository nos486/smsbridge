package com.nos486.smsbridge

import android.icu.text.SimpleDateFormat
import android.icu.util.ULocale
import java.text.NumberFormat
import java.util.Date
import java.util.Locale

/** Persian formatting helpers (Persian digits, Jalali calendar). */
object Fmt {
    private val FA = Locale("fa", "IR")
    private val CAL = ULocale("fa_IR@calendar=persian")

    fun num(n: Int): String = NumberFormat.getIntegerInstance(FA).format(n)

    fun digits(s: String): String = buildString(s.length) {
        for (ch in s) append(if (ch in '0'..'9') '۰' + (ch - '0') else ch)
    }

    fun time(millis: Long): String = SimpleDateFormat("HH:mm", CAL).format(Date(millis))

    /** "۱۴:۰۵" for today, "۱۴۰۵/۰۹/۳۰ · ۱۴:۰۵" otherwise. */
    fun dateTime(millis: Long): String {
        val day = SimpleDateFormat("yyyy/MM/dd", CAL)
        val d = Date(millis)
        return if (day.format(d) == day.format(Date())) time(millis) else "${day.format(d)} · ${time(millis)}"
    }

    fun relative(millis: Long): String {
        val diff = (System.currentTimeMillis() - millis).coerceAtLeast(0)
        val min = diff / 60_000
        return when {
            min < 1 -> "همین الان"
            min < 60 -> "${num(min.toInt())} دقیقه پیش"
            min < 24 * 60 -> "${num((min / 60).toInt())} ساعت پیش"
            else -> dateTime(millis)
        }
    }
}
