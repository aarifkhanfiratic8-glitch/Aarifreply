package com.autoreply.ai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView

    private fun sp() = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun label(t: String): TextView {
        val tv = TextView(this)
        tv.text = t
        tv.textSize = 13f
        tv.setPadding(0, dp(10), 0, dp(4))
        return tv
    }

    private fun head(t: String): TextView {
        val tv = TextView(this)
        tv.text = t
        tv.textSize = 15f
        tv.setPadding(0, dp(18), 0, dp(6))
        return tv
    }

    private fun field(hint: String, value: String, numeric: Boolean): EditText {
        val e = EditText(this)
        e.hint = hint
        e.setText(value)
        e.textSize = 13f
        if (numeric) e.inputType = InputType.TYPE_CLASS_NUMBER
        return e
    }

    private fun toggle(title: String, key: String, def: Boolean): Switch {
        val s = Switch(this)
        s.text = title
        s.textSize = 13f
        s.isChecked = sp().getBoolean(key, def)
        s.setOnCheckedChangeListener { _, v -> sp().edit().putBoolean(key, v).apply() }
        return s
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(18), dp(24), dp(18), dp(24))

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)

        root.addView(head("AutoReply AI"))

        status = TextView(this)
        status.textSize = 12f
        status.setPadding(0, dp(6), 0, dp(6))
        root.addView(status)

        // ---------- permissions ----------
        root.addView(head("Permissions"))

        val accBtn = Button(this)
        accBtn.text = "Accessibility ON karo"
        accBtn.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                toast("Settings kholo")
            }
        }
        root.addView(accBtn)

        val notifBtn = Button(this)
        notifBtn.text = "Notification access do"
        notifBtn.setOnClickListener {
            try {
                val i = if (Build.VERSION.SDK_INT >= 22) {
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                } else {
                    Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                }
                startActivity(i)
            } catch (e: Exception) {
                toast("Settings kholo")
            }
        }
        root.addView(notifBtn)

        val battBtn = Button(this)
        battBtn.text = "Battery optimization band karo"
        battBtn.setOnClickListener {
            try {
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                i.data = Uri.parse("package:$packageName")
                startActivity(i)
            } catch (e: Exception) {
                toast("Settings kholo")
            }
        }
        root.addView(battBtn)

        if (Build.VERSION.SDK_INT >= 33) {
            try {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            } catch (e: Exception) { }
        }

        // ---------- master ----------
        root.addView(head("Control"))
        root.addView(toggle("Master ON", "master", true))

        val queuePkg = Prefs.queuePkg(this)

        val onBtn = Button(this)
        onBtn.text = "Queue START"
        onBtn.setOnClickListener {
            val svc = AutoAccessibilityService.instance
            if (svc == null) {
                toast("Pehle accessibility ON karo")
                return@setOnClickListener
            }
            svc.startQueue()
            refresh()
        }
        root.addView(onBtn)

        val offBtn = Button(this)
        offBtn.text = "Queue STOP"
        offBtn.setOnClickListener {
            AutoAccessibilityService.instance?.stopQueue()
            refresh()
        }
        root.addView(offBtn)

        val recBtn = Button(this)
        recBtn.text = "REC / STOP"
        recBtn.setOnClickListener { AutoAccessibilityService.instance?.toggleRec() }
        root.addView(recBtn)

        val playBtn = Button(this)
        playBtn.text = "PLAY macro"
        playBtn.setOnClickListener { AutoAccessibilityService.instance?.togglePlay() }
        root.addView(playBtn)

        // ---------- apps ----------
        root.addView(head("Apps"))

        val appsBox = LinearLayout(this)
        appsBox.orientation = LinearLayout.VERTICAL
        root.addView(appsBox)

        val enabledApps = sp().getStringSet("apps", setOf("com.whatsapp"))?.toMutableSet()
            ?: mutableSetOf("com.whatsapp")

        for ((pkg, name) in Prefs.SUPPORTED) {
            val cb = CheckBox(this)
            cb.text = name
            cb.textSize = 13f
            cb.isChecked = enabledApps.contains(pkg)
            cb.setOnCheckedChangeListener { _, v ->
                if (v) enabledApps.add(pkg) else enabledApps.remove(pkg)
                sp().edit().putStringSet("apps", enabledApps).apply()
            }
            appsBox.addView(cb)
        }

        root.addView(label("Queue kis app par chalega (package name)"))
        val queueField = field("com.whatsapp", queuePkg, false)
        queueField.setOnFocusChangeListener { _, has ->
            if (!has) sp().edit().putString("queuePkg", queueField.text.toString().trim()).apply()
        }
        root.addView(queueField)

        // ---------- timing ----------
        root.addView(head("Timing"))
        root.addView(toggle("Human delay", "human", true))

        root.addView(label("Min delay (ms)"))
        val minF = field("2000", sp().getInt("minDelay", 2000).toString(), true)
        minF.setOnFocusChangeListener { _, has ->
            if (!has) sp().edit().putInt("minDelay", minF.text.toString().toIntOrNull() ?: 2000).apply()
        }
        root.addView(minF)

        root.addView(label("Max delay (ms)"))
        val maxF = field("8000", sp().getInt("maxDelay", 8000).toString(), true)
        maxF.setOnFocusChangeListener { _, has ->
            if (!has) sp().edit().putInt("maxDelay", maxF.text.toString().toIntOrNull() ?: 8000).apply()
        }
        root.addView(maxF)

        root.addView(label("Queue interval (sec, min 5)"))
        val intF = field("12", sp().getInt("queueSec", 12).toString(), true)
        intF.setOnFocusChangeListener { _, has ->
            if (!has) sp().edit().putInt("queueSec", intF.text.toString().toIntOrNull() ?: 12).apply()
        }
        root.addView(intF)

        // ---------- brain ----------
        root.addView(head("Persona"))
        root.addView(toggle("Context memory", "context", true))
        root.addView(toggle("Nudge", "nudge", true))

        root.addView(label("API key (khali = templates)"))
        val keyF = field("sk-...", Prefs.apiKey(this), false)
        keyF.setOnFocusChangeListener { _, has ->
            if (!has) sp().edit().putString("apiKey", keyF.text.toString().trim()).apply()
        }
        root.addView(keyF)

        root.addView(label("Persona text"))
        val perF = EditText(this)
        perF.setText(Prefs.persona(this))
        perF.textSize = 13f
        perF.minLines = 3
        perF.gravity = android.view.Gravity.TOP
        perF.setOnFocusChangeListener { _, has ->
            if (!has) sp().edit().putString("persona", perF.text.toString()).apply()
        }
        root.addView(perF)

        // ---------- logs ----------
        root.addView(head("Debug"))
        val logBtn = Button(this)
        logBtn.text = "Log copy karo"
        logBtn.setOnClickListener {
            val txt = ObserverLog.dump(this)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("logs", txt))
            toast("Copied")
        }
        root.addView(logBtn)

        val clrBtn = Button(this)
        clrBtn.text = "Log clear"
        clrBtn.setOnClickListener { ObserverLog.clear(this) }
        root.addView(clrBtn)

        refresh()
    }

    private fun toast(m: String) {
        Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
    }

    private fun refresh() {
        val svc = AutoAccessibilityService.instance
        val on = svc != null && AutoAccessibilityService.queueActive
        status.text = when {
            svc == null -> "Service OFF — accessibility ON karo"
            on -> "Queue ON — " + Prefs.queuePkg(this)
            else -> "Service ready — queue OFF"
        }
    }

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized) refresh()
    }
}
