package com.nos486.smsbridge

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.UUID
import java.util.concurrent.Executors

/** Dashboard: status at a glance, counters, things that need attention, quick actions and recent SMS. */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var toolbar: MaterialToolbar
    private lateinit var heroCard: MaterialCardView
    private lateinit var heroIconBg: View
    private lateinit var heroIcon: ImageView
    private lateinit var heroTitle: TextView
    private lateinit var heroSubtitle: TextView
    private lateinit var enabled: MaterialSwitch
    private lateinit var statPending: TextView
    private lateinit var statSent: TextView
    private lateinit var statFailed: TextView
    private lateinit var errorCard: View
    private lateinit var errorText: TextView
    private lateinit var warningsTitle: View
    private lateinit var warningsCard: View
    private lateinit var warnings: LinearLayout
    private lateinit var lastSuccess: TextView
    private lateinit var empty: View
    private val adapter = MessageAdapter()

    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var refreshing = false
    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, REFRESH_MS)
        }
    }

    private class Snapshot(
        val stats: OutboxStats,
        val recent: List<SmsRecord>,
        val lastSuccessAt: Long,
        val lastError: String,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        toolbar = findViewById(R.id.toolbar)
        heroCard = findViewById(R.id.heroCard)
        heroIconBg = findViewById(R.id.heroIconBg)
        heroIcon = findViewById(R.id.heroIcon)
        heroTitle = findViewById(R.id.heroTitle)
        heroSubtitle = findViewById(R.id.heroSubtitle)
        enabled = findViewById(R.id.enabled)
        statPending = findViewById(R.id.statPending)
        statSent = findViewById(R.id.statSent)
        statFailed = findViewById(R.id.statFailed)
        errorCard = findViewById(R.id.errorCard)
        errorText = findViewById(R.id.errorText)
        warningsTitle = findViewById(R.id.warningsTitle)
        warningsCard = findViewById(R.id.warningsCard)
        warnings = findViewById(R.id.warnings)
        lastSuccess = findViewById(R.id.lastSuccess)
        empty = findViewById(R.id.empty)

        findViewById<RecyclerView>(R.id.recent).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
            itemAnimator = null
        }

        toolbar.setOnMenuItemClickListener {
            if (it.itemId == R.id.action_settings) openSettings()
            true
        }

        enabled.isChecked = prefs.enabled
        enabled.setOnCheckedChangeListener { _, on -> setEnabled(on) }
        findViewById<MaterialButton>(R.id.test).setOnClickListener { sendTest() }
        findViewById<MaterialButton>(R.id.retry).setOnClickListener { retryAll() }
        findViewById<MaterialButton>(R.id.importOld).setOnClickListener { chooseImportRange() }

        Setup.requestPermissions(this)
        if (prefs.enabled) ForwarderService.start(this)
    }

    override fun onResume() {
        super.onResume()
        toolbar.subtitle = prefs.deviceName
        enabled.isChecked = prefs.enabled
        ui.post(refresher)
    }

    override fun onPause() {
        ui.removeCallbacks(refresher)
        super.onPause()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))

    private fun setEnabled(on: Boolean) {
        if (on == prefs.enabled) return
        prefs.enabled = on
        if (on) {
            Scheduler.ensurePeriodic(this)
            ForwarderService.start(this)
            Outbox.kick(this, force = true)
        } else {
            ForwarderService.stop(this)
        }
        refresh()
    }

    private fun retryAll() {
        io.execute {
            val n = SmsDatabase.get(this).retryFailed()
            Outbox.kick(this, force = true)
            runOnUiThread {
                toast(if (n > 0) "${Fmt.num(n)} پیام ناموفق دوباره در صف قرار گرفت" else "ارسال صف از سر گرفته شد")
                refresh()
            }
        }
    }

    private fun sendTest() {
        if (!prefs.isConfigured) {
            toast("ابتدا آدرس سرور را در تنظیمات وارد کنید")
            return openSettings()
        }
        toast("در حال ارسال…")
        io.execute {
            val msg = testSend(prefs)
            runOnUiThread { if (!isFinishing) MaterialAlertDialogBuilder(this).setMessage(msg).setPositiveButton("باشه", null).show() }
        }
    }

    private fun chooseImportRange() {
        if (!InboxScanner.hasPermission(this)) {
            toast("ابتدا دسترسی خواندن پیامک را بدهید")
            return Setup.requestPermissions(this)
        }
        if (!prefs.isConfigured) {
            toast("ابتدا آدرس سرور را در تنظیمات وارد کنید")
            return openSettings()
        }
        val labels = arrayOf("۲۴ ساعت گذشته", "۷ روز گذشته", "۳۰ روز گذشته")
        val days = intArrayOf(1, 7, 30)
        MaterialAlertDialogBuilder(this)
            .setTitle("ارسال پیامک‌های قبلی")
            .setItems(labels) { _, i -> importOlder(days[i], labels[i]) }
            .setNegativeButton("انصراف", null)
            .show()
    }

    private fun importOlder(days: Int, label: String) {
        val since = System.currentTimeMillis() - days * DateUtils.DAY_IN_MILLIS
        toast("در حال بررسی صندوق پیامک…")
        io.execute {
            val count = runCatching { InboxScanner.countNew(this, since) }.getOrDefault(0)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (count == 0) return@runOnUiThread toast("پیامک ارسال‌نشده‌ای در $label پیدا نشد")
                MaterialAlertDialogBuilder(this)
                    .setTitle("ارسال پیامک‌های قبلی")
                    .setMessage("${Fmt.num(count)} پیامک ارسال‌نشده در $label پیدا شد. به صف ارسال اضافه شوند؟")
                    .setPositiveButton("ارسال") { _, _ ->
                        io.execute {
                            val added = runCatching { InboxScanner.importSince(this, since) }.getOrDefault(0)
                            Outbox.kick(this, force = true)
                            runOnUiThread {
                                toast("${Fmt.num(added)} پیامک به صف ارسال اضافه شد")
                                refresh()
                            }
                        }
                    }
                    .setNegativeButton("انصراف", null)
                    .show()
            }
        }
    }

    private fun refresh() {
        if (refreshing) return // Never queue up reads if the DB is slow.
        refreshing = true
        io.execute {
            val snap = try {
                val db = SmsDatabase.get(this)
                Snapshot(db.stats(), db.recent(RECENT_LIMIT), prefs.lastSuccessAt, prefs.lastError)
            } catch (t: Throwable) {
                null
            } finally {
                refreshing = false
            }
            val warn = collectWarnings()
            runOnUiThread { if (!isFinishing && snap != null) render(snap, warn) }
        }
    }

    private fun render(s: Snapshot, warn: List<Warning>) {
        val st = s.stats
        statPending.text = Fmt.num(st.pending)
        statSent.text = Fmt.num(st.sentLast24h)
        statFailed.text = Fmt.num(st.failed)

        val failing = st.pending > 0 && s.lastError.isNotEmpty()
        when {
            !prefs.enabled -> hero(R.drawable.ic_pause_circle, R.color.idle, R.color.idle_container,
                "ارسال متوقف است", "برای شروع، کلید را روشن کنید")
            !prefs.isConfigured -> hero(R.drawable.ic_warning, R.color.pending, R.color.pending_container,
                "سرور تنظیم نشده", "آدرس API را در تنظیمات وارد کنید")
            failing -> hero(R.drawable.ic_cloud_off, R.color.failed, R.color.failed_container,
                "ارسال با مشکل مواجه است", "${Fmt.num(st.pending)} پیامک در صف؛ خودکار دوباره تلاش می‌شود")
            st.pending > 0 -> hero(R.drawable.ic_schedule, R.color.pending, R.color.pending_container,
                "در حال ارسال…", "${Fmt.num(st.pending)} پیامک در صف")
            else -> hero(R.drawable.ic_check_circle, R.color.ok, R.color.ok_container,
                "فعال و به‌روز", if (s.lastSuccessAt > 0) "همه پیامک‌ها ارسال شده‌اند" else "در انتظار پیامک")
        }

        lastSuccess.text = if (s.lastSuccessAt > 0) "آخرین ارسال: ${Fmt.relative(s.lastSuccessAt)}" else ""

        val showError = s.lastError.isNotEmpty() && (st.pending + st.failed) > 0
        errorCard.visibility = if (showError) View.VISIBLE else View.GONE
        errorText.text = s.lastError

        renderWarnings(warn)

        adapter.submitList(s.recent)
        empty.visibility = if (s.recent.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun hero(@DrawableRes icon: Int, @ColorRes fg: Int, @ColorRes bg: Int, title: String, subtitle: String) {
        val fgColor = ContextCompat.getColor(this, fg)
        heroCard.setCardBackgroundColor(ContextCompat.getColor(this, bg))
        heroIconBg.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.surface))
        heroIcon.setImageResource(icon)
        heroIcon.imageTintList = ColorStateList.valueOf(fgColor)
        heroTitle.text = title
        heroSubtitle.text = subtitle
    }

    private class Warning(val text: String, val action: String, val onClick: () -> Unit)

    private fun collectWarnings(): List<Warning> = buildList {
        if (!prefs.isConfigured) add(Warning("آدرس سرور تنظیم نشده", "تنظیم") { openSettings() })
        if (!Setup.granted(this@MainActivity, Manifest.permission.RECEIVE_SMS))
            add(Warning("دسترسی دریافت پیامک داده نشده", "اجازه") { Setup.requestPermissions(this@MainActivity) })
        else if (!Setup.granted(this@MainActivity, Manifest.permission.READ_SMS))
            add(Warning("دسترسی خواندن پیامک برای بازیابی پیامک‌های جاافتاده لازم است", "اجازه") {
                Setup.requestPermissions(this@MainActivity)
            })
        if (!Setup.isIgnoringBatteryOptimizations(this@MainActivity))
            add(Warning("بهینه‌سازی باتری روشن است؛ ممکن است سیستم برنامه را ببندد", "خاموش کن") {
                Setup.requestBatteryExemption(this@MainActivity)
            })
        if (!Setup.notificationsEnabled(this@MainActivity))
            add(Warning("اعلان‌ها خاموش است", "روشن کن") { Setup.openAppInfo(this@MainActivity) })
    }

    private var shownWarnings: List<String> = emptyList()

    private fun renderWarnings(list: List<Warning>) {
        val visible = if (list.isEmpty()) View.GONE else View.VISIBLE
        warningsTitle.visibility = visible
        warningsCard.visibility = visible
        val texts = list.map { it.text }
        if (texts == shownWarnings) return
        shownWarnings = texts
        warnings.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (w in list) {
            val row = inflater.inflate(R.layout.item_warning, warnings, false)
            row.findViewById<TextView>(R.id.text).text = w.text
            row.findViewById<MaterialButton>(R.id.action).apply {
                text = w.action
                setOnClickListener { w.onClick() }
            }
            warnings.addView(row)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == Setup.REQ_PERMS) {
            if (prefs.enabled) ForwarderService.start(this)
            if (!Setup.isIgnoringBatteryOptimizations(this)) Setup.requestBatteryExemption(this)
            refresh()
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REFRESH_MS = 3_000L
        private const val RECENT_LIMIT = 50

        /** Sends a one-off test message (not stored in the outbox) and describes the outcome. */
        fun testSend(prefs: Prefs): String {
            val sms = SmsRecord(
                id = UUID.randomUUID().toString(), sender = "TEST-SENDER", body = "این یک پیامک آزمایشی از SMS Bridge است",
                receivedAt = System.currentTimeMillis(), simSlot = null,
                status = SmsDatabase.STATUS_PENDING, attempts = 0, lastError = null,
            )
            return when (val r = ApiClient.send(prefs, sms)) {
                SendResult.Ok -> "✅ ارسال آزمایشی موفق بود"
                is SendResult.Reject -> "❌ سرور پیام را رد کرد:\n${r.reason}"
                is SendResult.Retry -> "❌ خطا در ارسال:\n${r.reason}"
            }
        }
    }
}
