package com.autoreply.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

// [MACRO] Sirf UI compatibility ke liye. Core queue ise use nahi karta.
// REC ON -> sirf taps record. PLAY -> naqsh chalao.
class MacroRecorder(private val service: AccessibilityService) {

    private val PREFS = "macros"

    @Volatile var isRecording: Boolean = false
        private set
    @Volatile var isPlaying: Boolean = false
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var steps = JSONArray()
    private var lastAt: Long = 0L
    private var currentPkg: String = ""

    fun startRecording(pkg: String) {
        steps = JSONArray()
        lastAt = 0L
        currentPkg = pkg
        isRecording = true
        ObserverLog.log(service, "REC START " + pkg)
    }

    fun stopRecording(name: String): Int {
        isRecording = false
        val count = steps.length()
        if (count > 0 && name.isNotBlank()) {
            try {
                val sp = service.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                sp.edit()
                    .putString("macro_" + currentPkg + "_" + name, steps.toString())
                    .putString("macro_" + name, steps.toString())
                    .putString("macro_last_pkg", currentPkg)
                    .commit()
                ObserverLog.log(service, "REC SAVE " + name + " steps=" + count)
            } catch (e: Exception) {
                ObserverLog.log(service, "REC SAVE ERR " + e.message)
            }
        }
        return count
    }

    fun stepCount(): Int = steps.length()

    fun hasAnyMacro(): Boolean {
        val sp = service.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        for (k in sp.all.keys) {
            if (k.startsWith("macro_") && k != "macro_last_pkg") return true
        }
        return false
    }

    fun onEvent(event: AccessibilityEvent) {
        if (!isRecording) return
        if (isPlaying) return
        if (event.packageName?.toString() == service.packageName) return
        val src = event.source ?: return
        val now = System.currentTimeMillis()
        val gap = now - lastAt
        lastAt = now
        if (gap > 400 && steps.length() > 0) {
            steps.put(JSONObject().put("t", "wait").put("ms", gap))
        }
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val r = Rect()
            src.getBoundsInScreen(r)
            steps.put(
                JSONObject()
                    .put("t", "tap")
                    .put("x", (r.left + r.right) / 2)
                    .put("y", (r.top + r.bottom) / 2)
                    .put("desc", src.contentDescription?.toString() ?: "")
                    .put("text", src.text?.toString() ?: "")
            )
        }
    }

    fun play(
        pkg: String,
        name: String,
        gate: (() -> Boolean)? = null,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        if (isPlaying) return
        val sp = service.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var raw = sp.getString("macro_" + pkg + "_" + name, "") ?: ""
        if (raw.isBlank()) raw = sp.getString("macro_" + name, "") ?: ""
        if (raw.isBlank()) {
            onDone?.invoke(false)
            return
        }
        isPlaying = true
        runSteps(JSONArray(raw), 0, gate, onDone)
    }

    fun stopPlay() {
        isPlaying = false
    }

    private fun runSteps(
        arr: JSONArray,
        index: Int,
        gate: (() -> Boolean)?,
        onDone: ((Boolean) -> Unit)?
    ) {
        if (!isPlaying) {
            onDone?.invoke(false)
            return
        }
        if (gate != null) {
            val ok = try { gate() } catch (e: Exception) { false }
            if (!ok) {
                isPlaying = false
                onDone?.invoke(false)
                return
            }
        }
        if (index >= arr.length()) {
            isPlaying = false
            onDone?.invoke(true)
            return
        }
        val s = arr.getJSONObject(index)
        val type = s.optString("t")
        if (type == "wait") {
            val ms = s.optLong("ms", 500).coerceIn(100, 5000)
            handler.postDelayed({ runSteps(arr, index + 1, gate, onDone) }, ms)
        } else if (type == "tap") {
            tapStep(s)
            handler.postDelayed({ runSteps(arr, index + 1, gate, onDone) }, 450)
        } else {
            runSteps(arr, index + 1, gate, onDone)
        }
    }

    private fun tapStep(s: JSONObject) {
        try {
            val desc = s.optString("desc")
            val txt = s.optString("text")
            if (desc.isNotBlank() || txt.isNotBlank()) {
                val root = service.rootInActiveWindow
                if (root != null) {
                    val n = findMatch(root, desc, txt, 0)
                    if (n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                }
            }
        } catch (e: Exception) { }
        tap(s.optInt("x"), s.optInt("y"))
    }

    private fun findMatch(
        node: AccessibilityNodeInfo,
        desc: String,
        txt: String,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 16) return null
        try {
            if (desc.isNotBlank() && node.contentDescription?.toString() == desc) return node
            if (txt.isNotBlank() && node.text?.toString() == txt) return node
        } catch (e: Exception) { }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c == null) continue
            val f = findMatch(c, desc, txt, depth + 1)
            if (f != null) return f
        }
        return null
    }

    private fun tap(x: Int, y: Int) {
        try {
            val p = Path()
            p.moveTo(x.toFloat(), y.toFloat())
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p, 0, 80))
                .build()
            service.dispatchGesture(g, null, null)
        } catch (e: Exception) { }
    }
}
