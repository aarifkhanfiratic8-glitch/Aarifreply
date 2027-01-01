package com.autoreply.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import java.util.Calendar
import kotlin.concurrent.thread

class AutoAccessibilityService : AccessibilityService() {

    // ============ BLOCK 1: LIFECYCLE + VARS ============
    companion object {
        var instance: AutoAccessibilityService? = null
        var recorder: MacroRecorder? = null
        @Volatile var queueActive: Boolean = false
        private val handler: Handler = Handler(Looper.getMainLooper())
        private val qHandler: Handler = Handler(Looper.getMainLooper())
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var expectingChat: Boolean = false
    private var lastSender: String = ""
    private var wm: WindowManager? = null
    private var overlayView: View? = null
    private var debugText: TextView? = null
    private var pauseBtn: Button? = null
    private var menuBg: View? = null
    private var bubbleView: TextView? = null
    private val menuButtons: ArrayList<Button> = ArrayList()
    private var wrongPkgCount: Int = 0
    private val lockAt: HashMap<String, Long> = HashMap()
    private val ourSent: HashMap<String, MutableList<String>> = HashMap()
    private val LOCK_MS: Long = 20 * 60 * 1000L
    private val MAX_SENDS: Int = 1

    @Volatile private var sending: Boolean = false
    @Volatile private var analyzing: Boolean = false
    private var analyzedKey: String = ""
    private var analyzedAt: Long = 0L
    private var pendingReply: String = ""

    private var openedAt: Long = 0L
    private var ourLastCount: Int = 0
    private var sentInChat: Int = 0
    private var profileBackCount: Int = 0

    // SEND ENGINE counters (mic/voice mode loop rokne ke liye)
    private var setTries = 0
    private var sendTries = 0
    private var backTries = 0
    private var voiceFixTries = 0

    // BRAIN: 1 min WAIT -> naqsh auto-play (msg aaya -> turant queue)
    private var observeMode: Boolean = false
    private var idleSince: Long = 0L
    private val OBSERVE_IDLE_MS: Long = 60000L

    // MENU: bubble tap -> arc menu, 5 sec baad khud hide
    private var menuVisible: Boolean = false
    private val menuHandler: Handler = Handler(Looper.getMainLooper())
    private val menuHideRunnable: Runnable = Runnable { hideMenu() }

    override fun onServiceConnected() {
        instance = this
        recorder = MacroRecorder(this)
        val info = AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        info.notificationTimeout = 100
        setServiceInfo(info)
        ObserverLog.log(this, "SERVICE CONNECTED")
        showOverlay()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopQueue()
        hideOverlay()
        recorder = null
        instance = null
        return super.onUnbind(intent)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopQueue()
        super.onTaskRemoved(rootIntent)
    }

    private fun dbg(msg: String) {
        handler.post {
            try { debugText?.text = msg } catch (e: Exception) { }
        }
    }

    private fun chatLocked(name: String): Boolean {
        val t = lockAt[name]
        if (t == null) return false
        return System.currentTimeMillis() - t < LOCK_MS
    }

    private fun rememberSent(key: String, text: String) {
        val l = ourSent.getOrPut(key) { ArrayList() }
        l.add(text.trim())
        if (l.size > 40) l.removeAt(0)
    }

    private fun isOurOwnText(key: String, text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        val l = ourSent[key]
        if (l != null) {
            for (m in l) {
                if (m.equals(t, ignoreCase = true)) return true
            }
        }
        return t.equals("aur batao, kaise ho?", ignoreCase = true)
    }

    private fun lockActive(key: String): Boolean {
        return analyzedKey == key &&
                System.currentTimeMillis() - analyzedAt < 5 * 60 * 1000L
    }

    private fun markAnalyzed(key: String) {
        analyzedKey = key
        analyzedAt = System.currentTimeMillis()
    }

    // ===== [WA] package + viewId helpers =====
    private fun pkgOf(n: AccessibilityNodeInfo?): String? {
        if (n == null) return null
        val p = n.packageName
        if (p == null) return null
        return p.toString()
    }

    private fun isWa(p: String?): Boolean = p == "com.whatsapp" || p == "com.whatsapp.w4b"

    private fun idOf(n: AccessibilityNodeInfo?): String {
        if (n == null) return ""
        val v = n.viewIdResourceName
        return v ?: ""
    }

    private fun findByIdSuffix(
        node: AccessibilityNodeInfo,
        suffix: String,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 18) return null
        if (idOf(node).endsWith("/" + suffix)) return node
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c == null) continue
            val f = findByIdSuffix(c, suffix, depth + 1)
            if (f != null) return f
        }
        return null
    }

    private fun collectByIdSuffix(
        node: AccessibilityNodeInfo,
        suffix: String,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 18) return
        if (idOf(node).endsWith("/" + suffix)) out.add(node)
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c == null) continue
            collectByIdSuffix(c, suffix, out, depth + 1)
        }
    }

    private fun collectByCd(
        node: AccessibilityNodeInfo,
        needle: String,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 18) return
        val cd = node.contentDescription?.toString()
        if (cd != null && cd.contains(needle, ignoreCase = true)) out.add(node)
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c == null) continue
            collectByCd(c, needle, out, depth + 1)
        }
    }

    private fun findExactText(
        node: AccessibilityNodeInfo,
        text: String,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 14) return null
        val t = node.text?.toString()
        if (t != null && t.trim().equals(text, ignoreCase = true)) return node
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c == null) continue
            val f = findExactText(c, text, depth + 1)
            if (f != null) return f
        }
        return null
    }

    private fun clickUp(node: AccessibilityNodeInfo?): Boolean {
        var t: AccessibilityNodeInfo? = node
        var steps = 0
        while (t != null && !t.isClickable && steps < 6) {
            t = t.parent
            steps++
        }
        if (t != null && t.isClickable) {
            return t.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        return false
    }

    // ============ BLOCK 2: RADIAL ARC MENU (bubble + arc buttons) ============
    private fun lighten(color: Int): Int {
        val a = Color.alpha(color)
        val r = (Color.red(color) * 0.65 + 255 * 0.35).toInt()
        val g = (Color.green(color) * 0.65 + 255 * 0.35).toInt()
        val b = (Color.blue(color) * 0.65 + 255 * 0.35).toInt()
        return Color.argb(a, r, g, b)
    }

    private fun bgCircle(color: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.OVAL
        d.setColor(color)
        return d
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun makeMenuButton(text: String, color: Int): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 9f
        b.setTextColor(0xFFFFFFFF.toInt())
        b.elevation = 16f
        b.minWidth = 0
        b.minimumWidth = 0
        b.minHeight = 0
        b.minimumHeight = 0
        b.setPadding(2, 2, 2, 2)
        b.background = bgCircle(color)
        return b
    }

    // tap = action, khinchna = pura overlay move
    private fun attachDragAndClick(v: View, action: () -> Unit) {
        v.setOnTouchListener(object : View.OnTouchListener {
            private var downX: Float = 0f
            private var downY: Float = 0f
            private var moved: Boolean = false
            override fun onTouch(view: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downX).toInt()
                        val dy = (event.rawY - downY).toInt()
                        if (!moved && kotlin.math.abs(dx) < 14 && kotlin.math.abs(dy) < 14) return true
                        moved = true
                        downX = event.rawX
                        downY = event.rawY
                        val lp = view.rootView.layoutParams as WindowManager.LayoutParams
                        lp.x = lp.x - dx
                        lp.y = lp.y + dy
                        wm?.updateViewLayout(view.rootView, lp)
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) action()
                        return true
                    }
                }
                return false
            }
        })
    }

    private fun shiftWindow(dx: Int, dy: Int) {
        val box = overlayView
        if (box == null) return
        try {
            val lp = box.layoutParams as WindowManager.LayoutParams
            lp.x += dx
            lp.y += dy
            wm?.updateViewLayout(box, lp)
        } catch (e: Exception) { }
    }

    private fun showMenu() {
        if (menuVisible) {
            menuHandler.removeCallbacks(menuHideRunnable)
            menuHandler.postDelayed(menuHideRunnable, 5000)
            return
        }
        // bubble ki absolute jagah same rahe, isliye window ko pehle upar-bayein shift
        shiftWindow(-dp(106), -dp(106))
        menuBg?.visibility = View.VISIBLE
        debugText?.visibility = View.VISIBLE
        for (b in menuButtons) b.visibility = View.VISIBLE
        menuVisible = true
        menuHandler.removeCallbacks(menuHideRunnable)
        menuHandler.postDelayed(menuHideRunnable, 5000)
    }

    private fun hideMenu() {
        if (!menuVisible) return
        menuBg?.visibility = View.GONE
        debugText?.visibility = View.GONE
        for (b in menuButtons) b.visibility = View.GONE
        shiftWindow(dp(106), dp(106))
        menuVisible = false
        menuHandler.removeCallbacks(menuHideRunnable)
    }

    private fun showOverlay() {
        if (overlayView != null) return
        try {
            wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

            val BOX = dp(260)
            val box = FrameLayout(this)
            box.clipChildren = false
            box.clipToPadding = false
            overlayView = box

            // bada dark circle (menu khulne pe dikhta hai) - reference image jaisa
            val bgc = View(this)
            bgc.background = bgCircle(0xE6263238.toInt())
            bgc.visibility = View.GONE
            menuBg = bgc
            val bgLp = FrameLayout.LayoutParams(dp(215), dp(215))
            bgLp.gravity = Gravity.CENTER
            box.addView(bgc, bgLp)

            // debug text - bubble ke upar
            val dt = TextView(this)
            dt.textSize = 9f
            dt.maxLines = 1
            dt.setTextColor(0xFFFFFFFF.toInt())
            dt.text = "AutoReply"
            dt.setPadding(10, 4, 10, 4)
            dt.setOnLongClickListener {
                val txt = ObserverLog.dump(this)
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("logs", txt))
                dbg("Log copied")
                true
            }
            dt.visibility = View.GONE
            debugText = dt
            val dtLp = FrameLayout.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            dtLp.gravity = Gravity.CENTER
            dtLp.topMargin = -dp(78)
            box.addView(dt, dtLp)

            // ---- BUBBLE (bich mein, hamesha dikhta hai) ----
            val bub = TextView(this)
            bub.text = "AI"
            bub.textSize = 15f
            bub.setTextColor(0xFFFFFFFF.toInt())
            bub.gravity = Gravity.CENTER
            bub.elevation = 18f
            bub.background = bgCircle(0xFF00695C.toInt())
            bubbleView = bub
            attachDragAndClick(bub) {
                if (menuVisible) hideMenu() else showMenu()
            }
            val bubLp = FrameLayout.LayoutParams(dp(48), dp(48))
            bubLp.gravity = Gravity.CENTER
            box.addView(bub, bubLp)

            // ---- ARC BUTTONS (reference image wali arc) ----
            val cx = BOX / 2
            val cy = BOX / 2
            val R = dp(88)
            val BSIZE = dp(40)

            fun arcBtn(text: String, color: Int, angleDeg: Double, action: () -> Unit): Button {
                val b = makeMenuButton(text, color)
                b.setOnClickListener {
                    showMenu()
                    action()
                }
                menuButtons.add(b)
                val rad = Math.toRadians(angleDeg)
                val lp = FrameLayout.LayoutParams(BSIZE, BSIZE)
                lp.leftMargin = cx + (R * Math.cos(rad)).toInt() - BSIZE / 2
                lp.topMargin = cy + (R * Math.sin(rad)).toInt() - BSIZE / 2
                b.visibility = View.GONE
                box.addView(b, lp)
                return b
            }

            pauseBtn = arcBtn("OFF", 0xFFC62828.toInt(), 200.0) {
                if (queueActive) stopQueue() else startQueue()
            }
            arcBtn("REC", 0xFF6A1B9A.toInt(), 245.0) { toggleRec() }
            arcBtn("PLAY", 0xFF2E7D32.toInt(), 290.0) { togglePlay() }
            arcBtn("X", 0xFF455A64.toInt(), 335.0) {
                stopQueue()
                hideMenu()
            }

            // [FIX] window sirf utna bada jitna visible (WRAP_CONTENT)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            )
            params.gravity = Gravity.TOP or Gravity.START
            params.x = 10
            params.y = 250
            wm?.addView(box, params)
        } catch (e: Exception) { }
    }

    private fun hideOverlay() {
        try {
            val v = overlayView
            if (v != null) wm?.removeView(v)
        } catch (e: Exception) { }
        overlayView = null
        debugText = null
        pauseBtn = null
        menuBg = null
        bubbleView = null
        menuButtons.clear()
        menuVisible = false
        menuHandler.removeCallbacks(menuHideRunnable)
    }

    private fun updatePauseBtn() {
        val b = pauseBtn
        if (b == null) return
        if (queueActive) {
            b.text = "ON"
            b.background = bgCircle(0xFF2E7D32.toInt())
        } else {
            b.text = "OFF"
            b.background = bgCircle(0xFFC62828.toInt())
        }
    }

    private fun toggleRec() {
        val r = recorder
        if (r == null) return
        val pkg = Prefs.queuePkg(this)
        if (r.isRecording) {
            val n = r.stopRecording("m1")
            dbg("Saved m1 (" + n + ")")
        } else {
            r.startRecording(pkg)
            dbg("REC...")
        }
    }

    private fun togglePlay() {
        val r = recorder
        if (r == null) return
        if (r.isPlaying) {
            r.stopPlay()
            dbg("Stop")
            return
        }
        val pkg = Prefs.queuePkg(this)
        r.play(pkg, "m1") { ok ->
            dbg(if (ok) "Done" else "REC pehle karo")
        }
    }

    private fun isInChat(root: AccessibilityNodeInfo): Boolean {
        if (isWa(pkgOf(root))) {
            if (findByIdSuffix(root, "entry", 0) != null) return true
        }
        val field = findInput(root)
        if (field == null) return false
        val r = Rect()
        field.getBoundsInScreen(r)
        val dh = resources.displayMetrics.heightPixels
        return r.top > dh * 0.55
    }

    private fun isOnList(root: AccessibilityNodeInfo): Boolean {
        if (isWa(pkgOf(root))) {
            if (findByIdSuffix(root, "conversations_row_contact_name", 0) != null) return true
            if (findNodeWithText(root, "search or start new chat", 0) != null) return true
            if (findNodeWithText(root, "new chat", 0) != null) return true
            return false
        }
        return findNodeWithText(root, "most chatted", 0) != null ||
                findNodeWithText(root, "unread", 0) != null
    }

    private fun isProfile(root: AccessibilityNodeInfo): Boolean {
        if (isWa(pkgOf(root))) {
            if (findByIdSuffix(root, "entry", 0) != null) return false
            return findNodeWithText(root, "contact info", 0) != null ||
                    findNodeWithText(root, "group info", 0) != null
        }
        return findNodeWithText(root, "private album", 0) != null ||
                findNodeWithText(root, "add voice intro", 0) != null ||
                findNodeWithText(root, "profile tags", 0) != null
    }

    // ============ BLOCK 3: BRAIN (QUEUE <-> NAQSH) ============
    private val heartbeatRunnable: Runnable = Runnable { heartbeatTick() }

    private fun heartbeatTick() {
        if (!queueActive) return
        process()
        qHandler.postDelayed(heartbeatRunnable, Prefs.queueIntervalMs(this))
    }

    private fun scheduleProcess(delayMs: Long) {
        qHandler.removeCallbacks(processRunnable)
        qHandler.postDelayed(processRunnable, delayMs)
    }

    private val processRunnable: Runnable = Runnable { process() }

    private fun process() {
        if (!queueActive) return
        if (!Prefs.masterEnabled(this)) return
        if (sending || analyzing) return
        val pkg = Prefs.queuePkg(this)
        val root = rootInActiveWindow
        if (root == null) return
        val currentPkg = pkgOf(root)
        if (currentPkg != null && currentPkg != pkg && currentPkg != packageName) {
            wrongPkgCount++
            if (wrongPkgCount >= 3) {
                dbg("PAUSED (other app)")
                return
            }
            return
        }
        wrongPkgCount = 0
        if (currentPkg != pkg) return

        if (recorder?.isPlaying == true) {
            checkPendingDuringObserve(root)
            dbg("OBSERVE run")
            return
        }

        val leaveDialog = findNodeWithText(root, "are you sure to leave", 0)
        if (leaveDialog != null) {
            dbg("Dialog: Cancel")
            val cancelBtn = findNodeWithText(root, "cancel", 0)
            if (cancelBtn != null) {
                cancelBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            return
        }

        if (isInChat(root)) {
            profileBackCount = 0
            if (expectingChat) {
                expectingChat = false
                sentInChat = 0
                openedAt = System.currentTimeMillis()
                dbg("Chat: " + lastSender)
                return
            }
            handleChat(root)
            return
        }
        expectingChat = false

        if (isProfile(root)) {
            profileBackCount++
            val wa = isWa(pkg)
            val chatBtn = if (wa) {
                findExactText(root, "Message", 0) ?: findExactText(root, "Chat", 0)
            } else {
                findNodeWithText(root, "chat", 0)
            }
            if (chatBtn != null) {
                dbg("Profile -> chat")
                if (wa) {
                    clickUp(chatBtn)
                } else {
                    chatBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                expectingChat = true
                return
            }
            dbg("Profile -> back")
            performGlobalAction(GLOBAL_ACTION_BACK)
            if (profileBackCount >= 2) {
                profileBackCount = 0
                handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, 800)
            }
            return
        }

        if (isOnList(root)) {
            val work2 = findWorkRows(root)
            val badgeSet = work2.filter { it.isBadge }.map { it.name }.toHashSet()
            val fresh2 = work2.filter { badgeSet.contains(it.name) || !chatLocked(it.name) }
            if (fresh2.isNotEmpty()) {
                idleSince = 0L
                openRow(fresh2[0])
                return
            }
            if (observeMode) return
            if (idleSince == 0L) idleSince = System.currentTimeMillis()
            val leftSec = (OBSERVE_IDLE_MS - (System.currentTimeMillis() - idleSince)) / 1000L
            if (leftSec <= 0L) {
                idleSince = 0L
                startObserve()
            } else {
                dbg("WAIT " + leftSec + "s")
            }
            return
        }

        dbg("Back")
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun startQueue() {
        queueActive = true
        expectingChat = false
        wrongPkgCount = 0
        sending = false
        analyzing = false
        observeMode = false
        idleSince = 0L
        ourLastCount = 0
        setTries = 0
        sendTries = 0
        backTries = 0
        voiceFixTries = 0
        qHandler.removeCallbacksAndMessages(null)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        try { wakeLock?.release() } catch (e: Exception) { }
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autoreply:queue")
        wl.acquire(60 * 60 * 1000L)
        wakeLock = wl
        showOverlay()
        updatePauseBtn()
        showMenu()
        dbg("Queue ON")
        ObserverLog.log(this, "QUEUE ON pkg=" + Prefs.queuePkg(this))
        scheduleProcess(500)
        qHandler.postDelayed(heartbeatRunnable, Prefs.queueIntervalMs(this))
    }

    fun stopQueue() {
        queueActive = false
        expectingChat = false
        sending = false
        analyzing = false
        observeMode = false
        idleSince = 0L
        recorder?.stopPlay()
        val rec = recorder
        if (rec != null && rec.isRecording) rec.stopRecording("m1")
        qHandler.removeCallbacksAndMessages(null)
        handler.removeCallbacksAndMessages(null)
        try { wakeLock?.release() } catch (e: Exception) { }
        wakeLock = null
        updatePauseBtn()
        dbg("OFF")
        ObserverLog.log(this, "QUEUE OFF")
    }

    private fun openRow(pick: WorkRow) {
        lastSender = pick.name
        sending = false
        analyzing = false
        ourLastCount = 0
        sentInChat = 0
        setTries = 0
        sendTries = 0
        backTries = 0
        voiceFixTries = 0
        dbg("Open: " + pick.name)
        ObserverLog.log(this, "OPEN " + pick.name + " badge=" + pick.isBadge)
        clickRowTextArea(pick.node, pick.name)
        expectingChat = true
    }

    private fun clickRowTextArea(row: AccessibilityNodeInfo, name: String) {
        if (isWa(pkgOf(row))) {
            val rr = Rect()
            row.getBoundsInScreen(rr)
            if (!rr.isEmpty) {
                tap(rr.left + rr.width() * 0.55f, (rr.top + rr.bottom) / 2f)
                ObserverLog.log(this, "ROW TAP " + name)
                return
            }
        }
        val nameNode = findLeafWithText(row, name, 0)
        var target: AccessibilityNodeInfo? = nameNode
        var steps = 0
        while (target != null && !target.isClickable && steps < 6) {
            target = target.parent
            steps++
        }
        if (target != null && target.isClickable) {
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ObserverLog.log(this, "ROW CLICK " + name)
            return
        }
        if (nameNode != null) {
            val r = Rect()
            nameNode.getBoundsInScreen(r)
            tap(((r.left + r.right) / 2).toFloat(), ((r.top + r.bottom) / 2).toFloat())
            return
        }
        val r2 = Rect()
        row.getBoundsInScreen(r2)
        tap((r2.left + r2.width() * 0.6f), ((r2.top + r2.bottom) / 2).toFloat())
    }

    // ---- NAQSH auto-play ----
    private fun startObserve() {
        val r = recorder
        if (r == null) return
        if (r.isPlaying) return
        observeMode = true
        dbg("OBSERVE on")
        ObserverLog.log(this, "OBSERVE START")
        r.play(Prefs.queuePkg(this), "m1", gate = { observeGate() }) { ok ->
            observeMode = false
            dbg(if (ok) "OBSERVE pura" else "OBSERVE ruka")
            scheduleProcess(700)
        }
    }

    private fun observeGate(): Boolean {
        if (!queueActive) return false
        val root = rootInActiveWindow
        if (root != null) {
            if (pkgOf(root) != Prefs.queuePkg(this)) return false
            checkPendingDuringObserve(root)
            if (recorder?.isPlaying != true) return false
        }
        return true
    }

    private fun checkPendingDuringObserve(root: AccessibilityNodeInfo) {
        if (!queueActive) return
        if (recorder?.isPlaying != true) return
        if (!isOnList(root)) return
        val work = findWorkRows(root)
        val badgeSet = work.filter { it.isBadge }.map { it.name }.toHashSet()
        val fresh = work.filter { badgeSet.contains(it.name) || !chatLocked(it.name) }
        if (fresh.isNotEmpty()) {
            recorder?.stopPlay()
            observeMode = false
            idleSince = 0L
            dbg("MSG! queue on")
            ObserverLog.log(this, "OBSERVE -> QUEUE")
            scheduleProcess(400)
        }
    }

    // ============ BLOCK 4: CHAT ENGINE ============
    private fun handleChat(root: AccessibilityNodeInfo) {
        if (System.currentTimeMillis() - openedAt < 2000) {
            dbg("Loading")
            scheduleProcess(1200)
            return
        }
        val key = lastSender
        val msgs = scrapeMessages(root)
        ObserverLog.log(this, "CHAT " + key + " msgs=" + msgs.size +
            " last=" + (msgs.lastOrNull()?.first ?: "-").take(20))

        // [SIMPLE RULE] red dot wali chat khuli = unka msg aaya hai
        // -> sirf usi ka jawab do. Unka msg nahi = seedha back, kuch mat bhejo.
        var lastTheirs: Pair<String, Boolean>? = null
        for (m in msgs) {
            if (m.second) continue
            if (isOurOwnText(key, m.first)) continue
            lastTheirs = m
        }

        if (sentInChat >= MAX_SENDS) {
            dbg("Sent 1 -> next")
            goNextOrBack()
            return
        }

        if (lastTheirs != null) {
            if (analyzing) return
            analyzing = true
            markAnalyzed(key)
            dbg("Reply -> " + lastTheirs.first.take(15))
            ObserverLog.log(this, "CHAT their: " + lastTheirs.first.take(30))
            handleTheirMessage(msgs, key)
            return
        }

        // [RULE] red dot wali chat hai par andar TEXT msg nahi mila
        // (photo/voice tha) -> SKIP NAHI karna. Khud hi/hello bhej do.
        if (!chatLocked(key)) {
            greetFirst(key)
            return
        }
        dbg("No msg from them -> back")
        goNextOrBack()
    }

    // Red dot chat mein msg na mile -> pehla msg hum bhejenge (skip nahi)
    private fun greetFirst(key: String) {
        val sp = getSharedPreferences("intro_flags", Context.MODE_PRIVATE)
        val done = sp.getBoolean("i_" + key.lowercase(), false)
        val text: String
        if (!done) {
            sp.edit().putBoolean("i_" + key.lowercase(), true).apply()
            text = "aur batao, kaise ho?"
        } else {
            val b = listOf("hii", "hello ji", "heyy", "hi", "namaste ji", "hii yrr")
            text = b[(Math.random() * b.size).toInt()]
        }
        markAnalyzed(key)
        dbg("Greet: " + text)
        ObserverLog.log(this, "GREET " + key + " -> " + text)
        typeAndSend(text)
    }

    private fun handleTheirMessage(msgs: List<Pair<String, Boolean>>, sender: String) {
        val recent = msgs.takeLast(8)
        val contextLines = recent.map {
            if (it.second) "You: " + it.first else "Them: " + it.first
        }
        var lastTheirs: Pair<String, Boolean>? = null
        for (m in msgs) {
            if (!m.second) lastTheirs = m
        }
        if (lastTheirs == null) return
        val newMsg = lastTheirs.first
        thread {
            var reply: String? = null
            try {
                reply = ReplyGenerator.generate(this, sender, contextLines, newMsg)
            } catch (e: Exception) {
                reply = null
            }
            analyzing = false
            if (reply.isNullOrBlank()) {
                dbg("No reply -> next")
                ObserverLog.log(this, "REPLY FAIL " + sender)
                handler.post { goNextOrBack() }
                return@thread
            }
            ChatHistory.add(this, sender, "them", newMsg)
            ChatHistory.add(this, sender, "me", reply)
            ObserverLog.log(this, "REPLY -> " + reply.take(40))
            handler.post { typeAndSend(reply) }
        }
    }

    private fun scrapeMessages(root: AccessibilityNodeInfo): List<Pair<String, Boolean>> {
        val out = ArrayList<Pair<String, Boolean>>()
        val dw = resources.displayMetrics.widthPixels
        val dh = resources.displayMetrics.heightPixels
        var inputTop = dh
        try {
            val f = findInput(root)
            if (f != null) {
                val fr = Rect()
                f.getBoundsInScreen(fr)
                if (!fr.isEmpty) inputTop = fr.top
            }
        } catch (e: Exception) { }
        if (inputTop >= dh) return emptyList()
        if (isWa(pkgOf(root))) {
            collectWaMessages(root, out, dw, dh, inputTop)
        }
        if (out.isEmpty()) {
            collectMessages(root, out, dw, dh, inputTop, 0)
        }
        var chatName = ""
        try { chatName = readChatName(root).trim().lowercase() } catch (e: Exception) { }
        return out.takeLast(12).filter { m ->
            val t = m.first.trim().lowercase()
            t.isNotEmpty() && t != chatName
        }
    }

    // [WA] sirf asli bubbles: viewId message_text. Side margin se, cx se nahi.
    private fun collectWaMessages(
        root: AccessibilityNodeInfo,
        out: ArrayList<Pair<String, Boolean>>,
        dw: Int,
        dh: Int,
        inputTop: Int
    ) {
        val nodes = ArrayList<AccessibilityNodeInfo>()
        collectByIdSuffix(root, "message_text", nodes, 0)
        for (n in nodes) {
            val raw = n.text?.toString()
            if (raw == null) continue
            val txt = raw.trim()
            if (txt.isEmpty()) continue
            if (looksLikeMeta(txt)) continue
            val r = Rect()
            n.getBoundsInScreen(r)
            if (r.isEmpty) continue
            if ((r.top + r.bottom) / 2 <= dh * 0.30) continue
            if (r.bottom > inputTop) continue
            // jis taraf ka gap chhota hai, usi ki bubble hai
            val ours = (dw - r.right) < r.left
            out.add(Pair(txt, ours))
        }
    }

    private fun hasTextChild(node: AccessibilityNodeInfo): Boolean {
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            val ct = c?.text?.toString()
            if (ct != null && ct.isNotEmpty()) return true
        }
        return false
    }

    private fun collectMessages(
        node: AccessibilityNodeInfo,
        out: ArrayList<Pair<String, Boolean>>,
        dw: Int,
        dh: Int,
        inputTop: Int,
        depth: Int
    ) {
        if (depth > 16) return
        if (!node.isEditable) {
            val raw = node.text?.toString()
            if (raw != null) {
                val t = raw.trim()
                if (t.isNotEmpty() && !hasTextChild(node)) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    if (!r.isEmpty) {
                        val cy = (r.top + r.bottom) / 2
                        val cx = (r.left + r.right) / 2
                        val tooCloseToInput = r.bottom > inputTop - dp(64)
                        if (cy > dh * 0.33 && !tooCloseToInput && !looksLikeMeta(t)) {
                            out.add(Pair(t, cx > dw / 2))
                        }
                    }
                }
            }
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c != null) collectMessages(c, out, dw, dh, inputTop, depth + 1)
        }
    }

    private fun looksLikeMeta(t: String): Boolean {
        if (t.length <= 1) return true
        if (Regex("^.{2,22}: .+").containsMatchIn(t)) return true
        val low = t.lowercase()
        if (t.matches(Regex("^\\d{1,3}$"))) return true
        if (low.matches(Regex("^vip\\d*$"))) return true
        if (t.matches(Regex("^\\d{1,2}:\\d{2}.*"))) return true
        if (t.matches(Regex("^\\d{4}/.*"))) return true
        if (t.matches(Regex("^\\d+/\\d+$"))) return true
        if (t.contains("/10")) return true
        if (low == "say something") return true
        if (t.endsWith("…") || t.endsWith("...")) return true
        if (low.contains("great fit")) return true
        if (low.contains("say hi now")) return true
        if (low.contains("no need to pay")) return true
        if (low.contains("the partner is online")) return true
        if (low.contains("go have a chat")) return true
        if (low.contains("congrats")) return true
        if (low.contains("streak")) return true
        if (low.contains("intimacy")) return true
        if (low.contains("restore")) return true
        if (low.contains("next unread")) return true
        if (low.contains("birthday") && low.contains("blessing")) return true
        if (low.contains("best wishes")) return true
        if (low.contains("replying to the other party")) return true
        if (low.contains("double the reward")) return true
        if (low.contains("disturbance")) return true
        if (low.contains("only 10 messages")) return true
        if (low.contains("mutual following")) return true
        if (low.contains("voice & video")) return true
        if (low.contains("unlocked")) return true
        if (low.contains("view now")) return true
        if (low.contains("reply earns")) return true
        if (low.contains("diamond")) return true
        if (low.contains("in voice chat")) return true
        if (low.contains("voice intro")) return true
        if (low.contains("album")) return true
        if (t == "View" || t == "New" || t == "Online") return true
        if (low == "online" || low.startsWith("online |")) return true
        if (low.endsWith("km") && t.length <= 20) return true
        if (low == "vip" || low.endsWith(" vip")) return true
        if (low.matches(Regex("^x\\d+$"))) return true
        // [WA] system chips / placeholders
        if (low == "today" || low == "yesterday" || low == "tomorrow") return true
        if (t.matches(Regex("^\\d{1,2}[/-]\\d{1,2}[/-]\\d{2,4}$"))) return true
        if (low.contains("end-to-end encrypted")) return true
        if (low.startsWith("tap to learn more")) return true
        if (low.contains("waiting for this message")) return true
        if (low.contains("missed voice call") || low.contains("missed video call")) return true
        if (low.contains("invite link")) return true
        if (low == "photo" || low == "video" || low == "audio" || low == "document" ||
            low == "sticker" || low == "gif" || low == "contact" || low == "location" ||
            low == "live location" || low == "voice message") return true
        if (low == "delivered" || low == "read") return true
        return false
    }

    private fun isSystemRow(name: String): Boolean {
        if (name.contains("TOKI TEAM", ignoreCase = true)) return true
        if (name == "My chat room") return true
        if (name == "Moments") return true
        if (name == "Contacts") return true
        if (name.contains("Join a family")) return true
        if (name.contains("Interaction notifications")) return true
        if (name == "Archived" || name == "Chats" || name == "Communities" ||
            name == "Channels" || name == "Meta AI" || name == "Settings") return true
        return false
    }

    private fun collectLeafTexts(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (depth > 9) return
        val t = node.text?.toString()
        if (t != null && t.trim().isNotEmpty() && node.childCount == 0) {
            out.add(t.trim())
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c != null) collectLeafTexts(c, out, depth + 1)
        }
    }

    private fun readChatName(root: AccessibilityNodeInfo): String {
        try {
            val dh = resources.displayMetrics.heightPixels
            val texts = ArrayList<String>()
            collectHeaderTexts(root, texts, dh, 0)
            for (x in texts) {
                if (x.length in 2..30 &&
                    !x.contains(":") &&
                    !x.startsWith("[") &&
                    !looksLikeMeta(x)
                ) {
                    return x
                }
            }
        } catch (e: Exception) { }
        return lastSender
    }

    private fun collectHeaderTexts(
        node: AccessibilityNodeInfo,
        out: ArrayList<String>,
        dh: Int,
        depth: Int
    ) {
        if (depth > 10) return
        val t = node.text?.toString()
        if (t != null && t.trim().isNotEmpty() && node.childCount == 0) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val cy = (r.top + r.bottom) / 2
            if (cy > dh * 0.04 && cy < dh * 0.16) {
                out.add(t.trim())
            }
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c != null) collectHeaderTexts(c, out, dh, depth + 1)
        }
    }

    private val recordHandler: Handler = Handler(Looper.getMainLooper())
    private val recordRunnable: Runnable = Runnable {
        try {
            val root = rootInActiveWindow
            if (root != null) {
                val pkg = pkgOf(root)
                if (pkg == Prefs.queuePkg(this) && isInChat(root)) {
                    val msgs = scrapeMessages(root)
                    if (msgs.size >= 2) {
                        val name = readChatName(root)
                        ReplyGenerator.recordChat(this, name, msgs)
                    }
                }
            }
        } catch (e: Exception) { }
    }

    private fun scheduleRecord() {
        recordHandler.removeCallbacks(recordRunnable)
        recordHandler.postDelayed(recordRunnable, 1500)
    }

    // ============ BLOCK 5: SEND + NAVIGATION + HELPERS ============

    // WA composer voice-note mode me chala jata hai kabhi kabhi.
    // Pehle usse cancel karo, warna text set nahi hota aur mic khula reh jata hai.
    private val TIMER_RE = Regex("^\\d{1,2}:\\d{2}$")

    private fun collectBottomLeaves(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        minTop: Int,
        depth: Int
    ) {
        if (depth > 18) return
        val t = node.text?.toString()
        val cd = node.contentDescription?.toString()
        if ((t != null && t.trim().isNotEmpty()) || (cd != null && cd.trim().isNotEmpty())) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (!r.isEmpty && r.top > minTop) out.add(node)
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c == null) continue
            collectBottomLeaves(c, out, minTop, depth + 1)
        }
    }

    private fun inVoiceMode(root: AccessibilityNodeInfo): Boolean {
        val dh = resources.displayMetrics.heightPixels
        val nodes = ArrayList<AccessibilityNodeInfo>()
        collectBottomLeaves(root, nodes, (dh * 0.62).toInt(), 0)
        for (n in nodes) {
            val t = n.text?.toString()?.trim() ?: ""
            val cd = n.contentDescription?.toString()?.trim() ?: ""
            if (TIMER_RE.matches(t)) return true
            if (cd.equals("pause", ignoreCase = true)) return true
            if (cd.equals("delete", ignoreCase = true)) return true
            if (t.equals("Pause", ignoreCase = true)) return true
        }
        return false
    }

    private fun exitVoiceMode(root: AccessibilityNodeInfo): Boolean {
        if (!inVoiceMode(root)) return false
        val dh = resources.displayMetrics.heightPixels
        val nodes = ArrayList<AccessibilityNodeInfo>()
        collectBottomLeaves(root, nodes, (dh * 0.62).toInt(), 0)
        // 1) trash / delete / cancel par click
        for (n in nodes) {
            val t = n.text?.toString()?.trim()?.lowercase() ?: ""
            val cd = n.contentDescription?.toString()?.trim()?.lowercase() ?: ""
            if (cd.contains("delete") || cd.contains("cancel") || cd.contains("discard") ||
                t.contains("delete") || t.contains("cancel")) {
                if (clickUp(n)) return true
            }
        }
        // 2) fallback: back = recording cancel (chat chhootega nahi)
        performGlobalAction(GLOBAL_ACTION_BACK)
        return true
    }

    private fun typeAndSend(reply: String) {
        if (sending) {
            dbg("Busy")
            return
        }
        sentInChat++
        rememberSent(lastSender, reply)
        lockAt[lastSender] = System.currentTimeMillis()
        sending = true
        pendingReply = reply
        setTries = 0
        sendTries = 0
        voiceFixTries = 0
        dbg("Type")
        // [FIX] koi tap nahi - tap mic par lag jata tha aur recording khul jati thi
        doSetText()
    }

    private fun doSetText() {
        if (!queueActive) { sending = false; return }
        if (setTries >= 8) { bailBack("TEXT FAIL"); return }
        setTries++
        val root = rootInActiveWindow
        if (root == null) {
            handler.postDelayed({ doSetText() }, 600)
            return
        }
        val pkg = pkgOf(root)
        if (pkg != Prefs.queuePkg(this)) {
            handler.postDelayed({ doSetText() }, 600)
            return
        }

        // recording chal rahi hai -> composer text nahi lega
        if (isWa(pkg) && voiceFixTries < 3 && inVoiceMode(root)) {
            voiceFixTries++
            dbg("Voice mode off")
            ObserverLog.log(this, "VOICE MODE -> cancel")
            exitVoiceMode(root)
            handler.postDelayed({ doSetText() }, 700)
            return
        }

        val field = findInput(root)
        if (field == null) {
            handler.postDelayed({ doSetText() }, 600)
            return
        }

        val args = Bundle()
        args.putCharSequence(
            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
            pendingReply
        )
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        dbg("Typing...")
        handler.postDelayed({
            if (!queueActive) { sending = false; return@postDelayed }
            val r2 = rootInActiveWindow
            if (r2 == null) {
                doSetText()
                return@postDelayed
            }
            val f2 = findInput(r2)
            val txt = f2?.text?.toString() ?: ""
            if (txt.contains(pendingReply)) {
                sendFlow()
            } else {
                doSetText()
            }
        }, 650)
    }

    private fun findSendNodeInRow(
        root: AccessibilityNodeInfo,
        fieldRect: Rect,
        dw: Int
    ): AccessibilityNodeInfo? {
        if (isWa(pkgOf(root))) {
            val s = findByIdSuffix(root, "send", 0)
            if (s != null) return s
        }
        val out = ArrayList<AccessibilityNodeInfo>()
        collectSendCandidates(root, fieldRect, dw, out, 0)
        for (c in out) {
            if (c.isClickable) return c
        }
        if (out.isEmpty()) return null
        return out[0]
    }

    private fun collectSendCandidates(
        node: AccessibilityNodeInfo,
        fieldRect: Rect,
        dw: Int,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 14) return
        val cd = node.contentDescription?.toString()
        val txt = node.text?.toString()
        var label = cd
        if (label == null) label = txt
        val id = idOf(node)
        var matched = false
        if (label != null && label.lowercase().contains("send")) matched = true
        if (id.endsWith("/send")) matched = true
        if (matched) {
            out.add(node)
        } else {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (!r.isEmpty) {
                val cy = (r.top + r.bottom) / 2
                val cx = (r.left + r.right) / 2
                val fieldCy = (fieldRect.top + fieldRect.bottom) / 2
                val sameRow = kotlin.math.abs(cy - fieldCy) <= fieldRect.height()
                val rightSide = cx > fieldRect.right - dp(8)
                val smallEnough = r.width() <= dw / 5
                if (sameRow && rightSide && smallEnough && (node.isClickable || node.childCount == 0)) {
                    out.add(node)
                }
            }
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c != null) collectSendCandidates(c, fieldRect, dw, out, depth + 1)
        }
    }

    private fun sendFlow() {
        if (!queueActive) { sending = false; return }
        if (sendTries >= 4) { bailBack("SEND FAIL"); return }
        val root = rootInActiveWindow
        if (root == null) {
            handler.postDelayed({ sendFlow() }, 600)
            return
        }
        val wa = isWa(pkgOf(root))

        // recording chal rahi hai -> text kha jayega, pehle cancel
        if (wa && inVoiceMode(root)) {
            dbg("Voice mode -> cancel")
            ObserverLog.log(this, "VOICE MODE cancel (send)")
            exitVoiceMode(root)
            handler.postDelayed({ doSetText() }, 700)
            return
        }

        val field = findInput(root)
        if (field == null) {
            sendTries++
            handler.postDelayed({ doSetText() }, 600)
            return
        }
        val current = field.text?.toString() ?: ""
        if (!current.contains(pendingReply)) {
            // text set nahi raha -> dobara type, send par blind tap nahi
            sendTries++
            doSetText()
            return
        }

        sendTries++
        val fr = Rect()
        field.getBoundsInScreen(fr)
        val dw = resources.displayMetrics.widthPixels
        var btn = findByIdSuffix(root, "send", 0)
        if (btn == null) btn = findSendNodeInRow(root, fr, dw)

        if (btn != null && sendTries == 1) {
            // pehli koshish: sirf ACTION_CLICK, koi coordinate tap nahi (mic safe)
            dbg("SEND click")
            btn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } else {
            // retry: pehle mic/send button ki asli jagah, phir node, phir kinara
            val mic = if (wa) findByIdSuffix(root, "voice_note_btn", 0) else null
            val mr = Rect()
            if (mic != null) mic.getBoundsInScreen(mr)
            if (!mr.isEmpty) {
                dbg("SEND tap btn")
                tap(((mr.left + mr.right) / 2).toFloat(), ((mr.top + mr.bottom) / 2).toFloat())
            } else if (btn != null) {
                val br = Rect()
                btn.getBoundsInScreen(br)
                if (!br.isEmpty) {
                    dbg("SEND tap node")
                    tap(((br.left + br.right) / 2).toFloat(), ((br.top + br.bottom) / 2).toFloat())
                } else {
                    dbg("SEND tap edge")
                    tap(dw - dp(24), ((fr.top + fr.bottom) / 2).toFloat())
                }
            } else {
                dbg("SEND tap edge")
                tap(dw - dp(24), ((fr.top + fr.bottom) / 2).toFloat())
            }
        }

        handler.postDelayed({
            if (!queueActive) { sending = false; return@postDelayed }
            val r2 = rootInActiveWindow
            if (r2 == null) {
                handler.postDelayed({ sendFlow() }, 600)
                return@postDelayed
            }
            val f2 = findInput(r2)
            val txt = (f2?.text?.toString() ?: "").trim()
            if (txt.contains(pendingReply)) {
                sendFlow()
            } else if (txt.isEmpty() || txt.equals("say something", ignoreCase = true)) {
                dbg("SENT!")
                sendTries = 0
                onSent()
            } else {
                sendTries = 0
                onSent()
            }
        }, 800)
    }

    private fun onSent() {
        sending = false
        handler.postDelayed({
            if (!queueActive) return@postDelayed
            try {
                val root = rootInActiveWindow
                if (root == null) {
                    goNextOrBack()
                    return@postDelayed
                }
                if (!isInChat(root)) {
                    goNextOrBack()
                    return@postDelayed
                }
                if (sentInChat >= MAX_SENDS) {
                    goNextOrBack()
                    return@postDelayed
                }
                val msgs = scrapeMessages(root)
                val last = msgs.lastOrNull()
                if (last != null && !last.second &&
                    !isOurOwnText(lastSender, last.first) &&
                    !looksLikeMeta(last.first)) {
                    analyzing = true
                    markAnalyzed(lastSender)
                    dbg("New msg -> reply")
                    handleTheirMessage(msgs, lastSender)
                    return@postDelayed
                }
            } catch (e: Exception) { }
            goNextOrBack()
        }, 600)
    }

    private fun bailBack(tag: String) {
        dbg(tag)
        ObserverLog.log(this, tag + " " + lastSender)
        sending = false
        analyzing = false
        setTries = 0
        sendTries = 0
        val root = rootInActiveWindow
        if (root != null && isWa(pkgOf(root)) && inVoiceMode(root)) {
            exitVoiceMode(root)
        }
        goNextOrBack()
    }

    private fun goNextOrBack() {
        if (!queueActive) return
        sending = false
        analyzing = false
        backTries = 0
        stepBack()
    }

    // back ko verify karke repeat karta hai: keyboard ya recording pehla
    // back kha jati hai, isliye ek back par rukna galat tha.
    private fun stepBack() {
        if (!queueActive) return
        if (backTries >= 3) {
            backTries = 0
            return
        }
        backTries++
        val root = rootInActiveWindow
        if (backTries == 1 && root != null) {
            val next = findNodeWithText(root, "next unread", 0)
            if (next != null && clickUp(next)) {
                dbg("Next unread")
                ObserverLog.log(this, "NEXT UNREAD")
                expectingChat = true
                sending = false
                analyzing = false
                ourLastCount = 0
                sentInChat = 0
                backTries = 0
                return
            }
        }
        dbg("Back " + backTries)
        ObserverLog.log(this, "BACK " + backTries)
        performGlobalAction(GLOBAL_ACTION_BACK)
        handler.postDelayed({
            if (!queueActive) return@postDelayed
            val r2 = rootInActiveWindow
            if (r2 == null) return@postDelayed
            val pkg = pkgOf(r2)
            if (pkg != Prefs.queuePkg(this)) {
                backTries = 0
                return@postDelayed
            }
            if (isInChat(r2)) {
                stepBack()
            } else {
                backTries = 0
                sentInChat = 0
                expectingChat = false
            }
        }, 600)
    }

    private fun findLeafWithText(
        node: AccessibilityNodeInfo,
        text: String,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 12) return null
        val t = node.text?.toString()
        if (t != null && t.trim() == text && node.childCount == 0) return node
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c != null) {
                val f = findLeafWithText(c, text, depth + 1)
                if (f != null) return f
            }
        }
        return null
    }

    private fun findNodeWithText(
        node: AccessibilityNodeInfo,
        text: String,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 14) return null
        val t = node.text?.toString()
        if (t != null && t.contains(text, ignoreCase = true)) return node
        val cd = node.contentDescription?.toString()
        if (cd != null && cd.contains(text, ignoreCase = true)) return node
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c != null) {
                val f = findNodeWithText(c, text, depth + 1)
                if (f != null) return f
            }
        }
        return null
    }

    private class WorkRow(
        var node: AccessibilityNodeInfo,
        var name: String,
        var top: Int,
        var isBadge: Boolean
    )

    private fun findWorkRows(root: AccessibilityNodeInfo): List<WorkRow> {
        if (isWa(pkgOf(root))) return findWaRows(root)
        val dw = resources.displayMetrics.widthPixels
        val found = ArrayList<WorkRow>()
        findSignalsIn(root, dw, found, 0)
        found.sortBy { it.top }
        val out = ArrayList<WorkRow>()
        val seen = HashSet<String>()
        for (t in found) {
            if (t.name !in seen) {
                seen.add(t.name)
                out.add(t)
            }
        }
        return out
    }

    // [WA] unread row = badge id ya cd "unread". Text regex nahi.
    private fun findWaRows(root: AccessibilityNodeInfo): List<WorkRow> {
        val dw = resources.displayMetrics.widthPixels
        val out = ArrayList<WorkRow>()
        val seen = HashSet<String>()
        val seeds = ArrayList<AccessibilityNodeInfo>()
        collectByIdSuffix(root, "conversations_row_message_count", seeds, 0)
        collectByCd(root, "unread", seeds, 0)
        for (s in seeds) {
            val row = findRowContainer(s, dw, 0)
            if (row == null) continue
            val name = waRowName(row, s)
            if (name == null || name.isEmpty()) continue
            if (isSystemRow(name)) continue
            if (!seen.add(name)) continue
            val r = Rect()
            row.getBoundsInScreen(r)
            if (r.isEmpty) continue
            out.add(WorkRow(row, name, r.top, true))
        }
        out.sortBy { it.top }
        return out
    }

    private fun waRowName(row: AccessibilityNodeInfo, seed: AccessibilityNodeInfo): String? {
        val n = findByIdSuffix(row, "conversations_row_contact_name", 0)
        if (n != null) {
            val t = n.text?.toString()
            if (t != null && t.trim().isNotEmpty()) return t.trim()
        }
        val cd = row.contentDescription?.toString()
        if (cd != null && cd.contains(",")) {
            val head = cd.substringBefore(",").trim()
            if (head.isNotEmpty() && head.length <= 40) return head
        }
        val cd2 = seed.contentDescription?.toString()
        if (cd2 != null && cd2.contains(",")) {
            val head2 = cd2.substringBefore(",").trim()
            if (head2.isNotEmpty() && head2.length <= 40) return head2
        }
        return null
    }

    private fun findSignalsIn(
        node: AccessibilityNodeInfo,
        dw: Int,
        out: MutableList<WorkRow>,
        depth: Int
    ) {
        if (depth > 18) return
        if (node.childCount == 0) {
            val t = node.text?.toString()
            val cd = node.contentDescription?.toString()
            var s = ""
            if (t != null && t.trim().isNotEmpty()) {
                s = t.trim()
            } else if (cd != null && cd.trim().isNotEmpty()) {
                s = cd.trim()
            }
            if (s.isNotEmpty()) {
                // [RULE] sirf RED DOT (badge) wali row khule. Time se nahi.
                val isBadge = s.matches(Regex("^\\d{1,2}$"))
                if (isBadge) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    if (((r.left + r.right) / 2) > dw * 0.60) {
                        val row = findRowContainer(node, dw, 0)
                        if (row != null) {
                            val texts = ArrayList<String>()
                            collectLeafTexts(row, texts, 0)
                            var name = "friend"
                            for (x in texts) {
                                if (x.length in 2..30 &&
                                    !x.contains(":") &&
                                    !x.startsWith("[Match]") &&
                                    !x.startsWith("[Online]") &&
                                    !x.matches(Regex("^\\d{1,2}(:\\d{2})?.*")) &&
                                    !isSystemRow(x)
                                ) {
                                    name = x
                                    break
                                }
                            }
                            if (!isSystemRow(name) && out.none { it.name == name }) {
                                out.add(WorkRow(row, name, r.top, isBadge))
                            }
                        }
                    }
                }
            }
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c != null) findSignalsIn(c, dw, out, depth + 1)
        }
    }

    private fun isNow(timeStr: String): Boolean {
        try {
            val parts = timeStr.split(":")
            val h = parts[0].toInt()
            val m = parts[1].toInt()
            val cal = Calendar.getInstance()
            val nowH = cal.get(Calendar.HOUR_OF_DAY)
            val nowM = cal.get(Calendar.MINUTE)
            val diff = kotlin.math.abs((h * 60 + m) - (nowH * 60 + nowM))
            return diff <= 2
        } catch (e: Exception) {
            return false
        }
    }

    private fun findRowContainer(
        node: AccessibilityNodeInfo,
        dw: Int,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 8) return null
        val p = node.parent
        if (p == null) return node
        val r = Rect()
        p.getBoundsInScreen(r)
        if (r.width() > dw * 0.5) return p
        return findRowContainer(p, dw, depth + 1)
    }

    private fun tap(x: Float, y: Float) {
        try {
            val p = Path()
            p.moveTo(x, y)
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p, 0, 80))
                .build()
            dispatchGesture(g, null, null)
        } catch (e: Exception) { }
    }

    private fun findInput(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (isWa(pkgOf(node))) {
            val e = findByIdSuffix(node, "entry", 0)
            if (e != null) return e
        }
        val all = ArrayList<AccessibilityNodeInfo>()
        collectEditables(node, all, 0)
        if (all.isEmpty()) return null
        // sabse neeche wala input (search box upar hota hai, chat input neeche)
        var best = all[0]
        var bestTop = Int.MIN_VALUE
        for (n in all) {
            val r = Rect()
            n.getBoundsInScreen(r)
            if (r.top > bestTop) {
                bestTop = r.top
                best = n
            }
        }
        return best
    }

    private fun collectEditables(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 16) return
        if (node.isEditable) out.add(node)
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c == null) continue
            collectEditables(c, out, depth + 1)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString()
        if (pkg == null) return
        if (pkg != Prefs.queuePkg(this)) return

        scheduleRecord()

        ObserverLog.log(this, "EVT " + pkg + " t=" + event.eventType)
        recorder?.onEvent(event)

        if (!queueActive) return
        if (recorder?.isPlaying == true && observeMode) {
            val r2 = rootInActiveWindow
            if (r2 != null) checkPendingDuringObserve(r2)
        }
        if (sending || analyzing) return
        scheduleProcess(600)
    }

    override fun onInterrupt() { }
}
