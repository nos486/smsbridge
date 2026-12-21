package com.nos486.smsbridge

import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.concurrent.Executors

class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var urlLayout: TextInputLayout
    private lateinit var url: TextInputEditText
    private lateinit var token: TextInputEditText
    private lateinit var deviceName: TextInputEditText
    private lateinit var insecure: MaterialSwitch
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        prefs = Prefs(this)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        urlLayout = findViewById(R.id.urlLayout)
        url = findViewById(R.id.url)
        token = findViewById(R.id.token)
        deviceName = findViewById(R.id.deviceName)
        insecure = findViewById(R.id.insecure)

        url.setText(prefs.serverUrl)
        token.setText(prefs.token)
        deviceName.setText(prefs.deviceName)
        insecure.isChecked = prefs.allowInsecureTls
        findViewById<TextView>(R.id.deviceId).text = prefs.deviceId
        findViewById<TextView>(R.id.version).text = "نسخه ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

        findViewById<MaterialButton>(R.id.save).setOnClickListener {
            if (save()) {
                toast("ذخیره شد")
                finish()
            }
        }
        findViewById<MaterialButton>(R.id.test).setOnClickListener { if (save()) test() }
        findViewById<MaterialButton>(R.id.permissions).setOnClickListener {
            if (Setup.missingPermissions(this).isEmpty()) toast("همه دسترسی‌ها داده شده") else Setup.requestPermissions(this)
        }
        findViewById<MaterialButton>(R.id.battery).setOnClickListener { Setup.requestBatteryExemption(this) }
        findViewById<MaterialButton>(R.id.appInfo).setOnClickListener { Setup.openAppInfo(this) }
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun save(): Boolean {
        val u = url.text.toString().trim()
        if (u.isNotEmpty() && !(u.startsWith("http://") || u.startsWith("https://"))) {
            urlLayout.error = "باید با http:// یا https:// شروع شود"
            return false
        }
        urlLayout.error = null
        prefs.serverUrl = u
        prefs.token = token.text.toString().removePrefix("Bearer ").trim()
        prefs.deviceName = deviceName.text.toString()
        prefs.allowInsecureTls = insecure.isChecked
        if (prefs.enabled) {
            Scheduler.ensurePeriodic(this)
            ForwarderService.start(this)
            Outbox.kick(this, force = true)
        }
        return true
    }

    private fun test() {
        if (!prefs.isConfigured) return toast("ابتدا آدرس را وارد کنید")
        toast("در حال ارسال…")
        io.execute {
            val msg = MainActivity.testSend(prefs)
            runOnUiThread {
                if (!isFinishing) MaterialAlertDialogBuilder(this).setMessage(msg).setPositiveButton("باشه", null).show()
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
