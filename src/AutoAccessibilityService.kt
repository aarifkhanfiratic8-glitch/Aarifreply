package com.autoreply.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import kotlin.concurrent.thread

// [CORE] Ek hi kaam: target app ki chat list par unread rows upar se neeche
// kholo -> last msg ka reply bhejo -> list par wapas. App se bahar nahi jate.
// Multi-app: naya app add karne ke liye sirf SPECS me entry badalni hai.
class AutoAccessibilityService : AccessibilityService() {

    // ---------- APP SPECS (naya app = nayi entry, code same) ----------
    private class AppSpec(
        val entryIds: List<String>,
        val msgIds: List<String>,
        val sendIds: List<String>,
        val rowNameIds: List<String>,
        val unreadIds: List<String>,
        val unreadCd: List<String>,
        val listHints: List<String>,
        val profileHints: List<String>,
        val listTabs: List<String>
    )

    private val WA_SPEC = AppSpec(
        entryIds = listOf("entry"),
        msgIds = listOf("message_text"),
        sendIds = listOf("send"),
        rowNameIds = listOf("conversations_row_contact_name"),
        unreadIds = listOf("conversations_row_message_count"),
        unreadCd = listOf("unread"),
        listHints = listOf("search or start new chat", "new chat"),
        profileHints = listOf("contact info", "group info"),
        listTabs = listOf("Chats")
    )

    private val SPECS: Map<String, AppSpec> = mapOf(
        "com.whatsapp" to WA_SPEC,
        "com.whatsapp.w4b" to WA_SPEC,
        "com.instagram.android" to AppSpec(
            entryIds = listOf("row_thread_composer_edittext", "message_composer_text_input"),
            msgIds = listOf("message_text", "row_thread_composer_text_input"),
            sendIds = listOf("row_thread_composer_button_send"),
            rowNameIds = listOf("row_thread_text"),
            unreadIds = listOf("row_thread_unread", "unread_badge"),
            unreadCd = listOf("unread"),
            listHints = listOf("search", "your messages"),
            profileHints = emptyList(),
            listTabs = emptyList()
        ),
        "org.telegram.messenger" to AppSpec(
            entryIds = listOf("chat_edittext", "message_edittext"),
            msgIds = listOf("message_text"),
            sendIds = listOf("chat_send_button", "send_button"),
            rowNameIds = listOf("dialog_title"),
            unreadIds = listOf("dialog_unread_badge"),
            unreadCd = listOf("unread"),
            listHints = emptyList(),
            profileHints = emptyList(),
            listTabs = emptyList()
        ),
        "com.facebook.orca" to AppSpec(
            entryIds = listOf("message_text_input"),
            msgIds = listOf("message_text_view"),
            sendIds = listOf("send_button"),
            rowNameIds = listOf("conversation_title"),
            unreadIds = listOf("unread_badge"),
            unreadCd = listOf("unread"),
            listHints = emptyList(),
            profileHints = emptyList(),
            listTabs = emptyList()
        )
    )

    private fun specFor(pkg: String?): AppSpec? {
        if (pkg == null) return null
        return SPECS[pkg]
    }

    companion object {
        var instance: AutoAccessibilityService? = null
        var recorder: MacroRecorder? = null   // MainActivity/UI compatibility
        @Volatile var queueActive: Boolean = false
        private val handler: Handler = Handler(Looper.getMainLooper())
        private val qHandler: Handler = Handler(Looper.getMainLooper())
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var expectingChat: Boolean = false
    private var lastSender: String = ""
    private var wm: WindowManager? = null
    private var overlayView: View? = null
    private var statusText: TextView? = null
    private var bubbleView: TextView? = null
    private var wrongPkgCount: Int = 0
    private val lockAt: HashMap<String, Long> = HashMap()
    private val ourSent: HashMap<String, MutableList<String>> = HashMap()
    private val LOCK_MS: Long = 2 * 60 * 1000L
    private val MAX_SENDS: Int = 1

    @Volatile private var sending: Boolean = false
    @Volatile private var analyzing: Boolean = false
    private var pendingReply: String = ""

    private var openedAt: Long = 0L
    private var sentInChat: Int = 0
    private var profileBackCount: Int = 0

    private var setTries = 0
    private var sendTries = 0
    private var backTries = 0
    private var voiceFixTries = 0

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

    // ===== MAINACTIVITY COMPAT (purana public API wapas) =====

    var observeMode: Boolean = false
    private var idleSince: Long = 0L
    private var ourLastCount: Int = 0
    private var analyzedKey: String = ""
    private var analyzedAt: Long = 0L
    private var menuVisible: Boolean = false
    private var debugText: TextView? = null
    private var pauseBtn: Button? = null
    private var menuBg: View? = null
    private val menuButtons: ArrayList<View> = ArrayList()

    fun toggleRec() {
        val r = recorder ?: return
        if (r.isRecording) {
            r.stopRecording("m1")
            dbg("Saved m1")
        } else {
            r.startRecording(Prefs.queuePkg(this))
            dbg("REC...")
        }
    }

    fun togglePlay() {
        val r = recorder ?: return
        if (r.isPlaying) {
            r.stopPlay()
            dbg("Stop")
            return
        }
        r.play(Prefs.queuePkg(this), "m1", null) { ok ->
            dbg(if (ok) "Done" else "REC pehle karo")
        }
    }

    fun showMenu() { menuVisible = true }

    fun hideMenu() { menuVisible = false }

    private fun markAnalyzed(key: String) {
        analyzedKey = key
        analyzedAt = System.currentTimeMillis()
    }

    private fun lockActive(key: String): Boolean =
        analyzedKey == key && System.currentTimeMillis() - analyzedAt < 5 * 60 * 1000L

    fun isWa(p: String?): Boolean = p == "com.whatsapp" || p == "com.whatsapp.w4b"

    // ===== COMPAT END =====

    // ================= OVERLAY: bubble (tap = ON/OFF, drag = move) =================

    private fun dbg(msg: String) {
        handler.post {
            try { statusText?.text = msg } catch (e: Exception) { }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun bgCircle(color: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.OVAL
        d.setColor(color)
        return d
    }

    private fun showOverlay() {
        if (overlayView != null) return
        try {
            wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val box = FrameLayout(this)
            box.clipChildren = false
            box.clipToPadding = false
            overlayView = box

            val st = TextView(this)
            st.textSize = 9f
            st.maxLines = 1
            st.setTextColor(0xFFFFFFFF.toInt())
            st.text = "AutoReply"
            st.setPadding(10, 4, 10, 4)
            st.setOnLongClickListener {
                val txt = ObserverLog.dump(this)
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("logs", txt))
                dbg("Log copied")
                true
            }
            statusText = st
            debugText = st
            val stLp = FrameLayout.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            stLp.gravity = Gravity.CENTER
            stLp.topMargin = -dp(40)
            box.addView(st, stLp)

            val bub = TextView(this)
            bub.text = "OFF"
            bub.textSize = 11f
            bub.setTextColor(0xFFFFFFFF.toInt())
            bub.gravity = Gravity.CENTER
            bub.elevation = 18f
            bub.background = bgCircle(0xFFC62828.toInt())
            bubbleView = bub
            attachDragAndTap(bub) {
                if (queueActive) stopQueue() else startQueue()
            }
            val bubLp = FrameLayout.LayoutParams(dp(48), dp(48))
            bubLp.gravity = Gravity.CENTER
            box.addView(bub, bubLp)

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
        statusText = null
        debugText = null
        bubbleView = null
        pauseBtn = null
        menuBg = null
        menuButtons.clear()
        menuVisible = false
    }

    private fun attachDragAndTap(v: View, action: () -> Unit) {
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
                        try {
                            val lp = view.rootView.layoutParams as WindowManager.LayoutParams
                            lp.x = lp.x - dx
                            lp.y = lp.y + dy
                            wm?.updateViewLayout(view.rootView, lp)
                        } catch (e: Exception) { }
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

    private fun updateBubble() {
        val b = bubbleView
        if (b == null) return
        if (queueActive) {
            b.text = "ON"
            b.background = bgCircle(0xFF2E7D32.toInt())
        } else {
            b.text = "OFF"
            b.background = bgCircle(0xFFC62828.toInt())
        }
    }

    private fun updatePauseBtn() {
        updateBubble()
    }

    // ================= QUEUE =================

    fun startQueue() {
        queueActive = true
        expectingChat = false
        wrongPkgCount = 0
        sending = false
        analyzing = false
        observeMode = false
        idleSince = 0L
        ourLastCount = 0
        sentInChat = 0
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
        updateBubble()
        updatePauseBtn()
        dbg("ON")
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
        val rec = recorder
        if (rec != null) {
            rec.stopPlay()
            if (rec.isRecording) rec.stopRecording("m1")
        }
        qHandler.removeCallbacksAndMessages(null)
        handler.removeCallbacksAndMessages(null)
        try { wakeLock?.release() } catch (e: Exception) { }
        wakeLock = null
        updateBubble()
        updatePauseBtn()
        dbg("OFF")
        ObserverLog.log(this, "QUEUE OFF")
    }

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

    // ================= BRAIN =================

    private fun process() {
        if (!queueActive) return
        if (!Prefs.masterEnabled(this)) return
        if (sending || analyzing) return
        val pkg = Prefs.queuePkg(this)
        val spec = specFor(pkg)
        val root = rootInActiveWindow
        if (root == null) return

        // target app ke bahar -> chup chap wait
        if (pkgOf(root) != pkg) {
            wrongPkgCount++
            if (wrongPkgCount == 3) dbg("App kholo")
            return
        }
        wrongPkgCount = 0

        if (findNodeWithText(root, "are you sure to leave", 0) != null) {
            val cancelBtn = findNodeWithText(root, "cancel", 0)
            if (cancelBtn != null) {
                dbg("Dialog: Cancel")
                cancelBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            return
        }

        if (isInChat(root, spec)) {
            profileBackCount = 0
            if (expectingChat) {
                expectingChat = false
                sentInChat = 0
                openedAt = System.currentTimeMillis()
                dbg("Chat: " + lastSender)
                return
            }
            handleChat(root, spec)
            return
        }
        expectingChat = false

        if (isProfile(root, spec)) {
            profileBackCount++
            val chatBtn = findExactText(root, "Message", 0) ?: findExactText(root, "Chat", 0)
            if (chatBtn != null) {
                dbg("Profile -> chat")
                clickUp(chatBtn)
                expectingChat = true
                return
            }
            if (profileBackCount >= 2) {
                profileBackCount = 0
                dbg("Profile -> back")
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            return
        }

        if (isOnList(root, spec)) {
            val rows = findUnreadRows(root, spec)
            if (rows.isEmpty()) {
                dbg("Koi unread nahi")
                return
            }
            var pick: WorkRow? = null
            for (r in rows) {
                if (chatLocked(r.name)) continue
                pick = r
                break
            }
            if (pick == null) {
                dbg("Sab locked, wait")
                return
            }
            openRow(pick)
            return
        }

        // koi aur screen -> list tab par wapas (WhatsApp/IG me tabs)
        if (spec != null) {
            for (tab in spec.listTabs) {
                val n = findExactText(root, tab, 0)
                if (n != null && clickUp(n)) {
                    dbg("Tab: " + tab)
                    return
                }
            }
        }
        dbg("Idle")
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
        ObserverLog.log(this, "OPEN " + pick.name)
        tapRow(pick.node, pick.name)
        expectingChat = true
    }

    private fun tapRow(row: AccessibilityNodeInfo, name: String) {
        // row ke text area par tap (avatar/checkbox se bachne ke liye)
        val rr = Rect()
        row.getBoundsInScreen(rr)
        if (!rr.isEmpty) {
            tap(rr.left + rr.width() * 0.55f, (rr.top + rr.bottom) / 2f)
            return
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
            return
        }
        if (nameNode != null) {
            val r = Rect()
            nameNode.getBoundsInScreen(r)
            tap(((r.left + r.right) / 2).toFloat(), ((r.top + r.bottom) / 2).toFloat())
        }
    }

    // ================= CHAT =================

    private fun handleChat(root: AccessibilityNodeInfo, spec: AppSpec?) {
        if (System.currentTimeMillis() - openedAt < 2000) {
            dbg("Loading")
            scheduleProcess(1200)
            return
        }
        val key = lastSender
        val msgs = scrapeMessages(root, spec)
        ObserverLog.log(this, "CHAT " + key + " msgs=" + msgs.size)

        if (sentInChat >= MAX_SENDS) {
            dbg("Ho gaya -> list")
            goBackToList()
            return
        }

        var lastTheirs: Pair<String, Boolean>? = null
        for (m in msgs) {
            if (m.second) continue
            if (isOurOwnText(key, m.first)) continue
            lastTheirs = m
        }

        if (lastTheirs != null) {
            if (analyzing) return
            analyzing = true
            markAnalyzed(key)
            dbg("Reply -> " + lastTheirs.first.take(14))
            ObserverLog.log(this, "CHAT their: " + lastTheirs.first.take(30))
            replyTo(msgs, key)
            return
        }

        if (!chatLocked(key)) {
            greetFirst(key)
            return
        }
        dbg("Kuch nahi -> list")
        goBackToList()
    }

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

    private fun replyTo(msgs: List<Pair<String, Boolean>>, sender: String) {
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
                dbg("Reply fail -> list")
                ObserverLog.log(this, "REPLY FAIL " + sender)
                handler.post { goBackToList() }
                return@thread
            }
            ChatHistory.add(this, sender, "them", newMsg)
            ChatHistory.add(this, sender, "me", reply)
            ObserverLog.log(this, "REPLY -> " + reply.take(40))
            handler.post { typeAndSend(reply) }
        }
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

    private fun rememberSent(key: String, text: String) {
        val l = ourSent.getOrPut(key) { ArrayList() }
        l.add(text.trim())
        if (l.size > 40) l.removeAt(0)
    }

    private fun chatLocked(name: String): Boolean {
        val t = lockAt[name]
        if (t == null) return false
        return System.currentTimeMillis() - t < LOCK_MS
    }

    // ================= SEND =================

    private fun typeAndSend(reply: String) {
        if (sending) { dbg("Busy"); return }
        sentInChat++
        rememberSent(lastSender, reply)
        lockAt[lastSender] = System.currentTimeMillis()
        sending = true
        pendingReply = reply
        setTries = 0
        sendTries = 0
        voiceFixTries = 0
        dbg("Type")
        doSetText()
    }

    private fun doSetText() {
        if (!queueActive) { sending = false; return }
        if (setTries >= 8) { failBack("TEXT FAIL"); return }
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
        val spec = specFor(pkg)

        if (voiceFixTries < 3 && inVoiceMode(root)) {
            voiceFixTries++
            dbg("Voice mode off")
            ObserverLog.log(this, "VOICE MODE -> cancel")
            exitVoiceMode(root)
            handler.postDelayed({ doSetText() }, 700)
            return
        }

        val field = findInput(root, spec)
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
            val f2 = findInput(r2, specFor(pkgOf(r2)))
            val txt = f2?.text?.toString() ?: ""
            if (txt.contains(pendingReply)) sendNow() else doSetText()
        }, 650)
    }

    private fun sendNow() {
        if (!queueActive) { sending = false; return }
        if (sendTries >= 4) { failBack("SEND FAIL"); return }
        val root = rootInActiveWindow
        if (root == null) {
            handler.postDelayed({ sendNow() }, 600)
            return
        }
        val pkg = pkgOf(root)
        val spec = specFor(pkg)
        if (inVoiceMode(root)) {
            dbg("Voice mode -> cancel")
            exitVoiceMode(root)
            handler.postDelayed({ doSetText() }, 700)
            return
        }
        val field = findInput(root, spec)
        if (field == null) {
            sendTries++
            handler.postDelayed({ doSetText() }, 600)
            return
        }
        val current = field.text?.toString() ?: ""
        if (!current.contains(pendingReply)) {
            sendTries++
            doSetText()
            return
        }

        sendTries++
        val fr = Rect()
        field.getBoundsInScreen(fr)
        val dw = resources.displayMetrics.widthPixels
        var btn: AccessibilityNodeInfo? = null
        if (spec != null) btn = findAnyById(root, spec.sendIds)
        if (btn == null) btn = findSendButton(root, fr, dw, spec)

        if (btn != null && sendTries == 1) {
            dbg("SEND click")
            btn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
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

        handler.postDelayed({
            if (!queueActive) { sending = false; return@postDelayed }
            val r2 = rootInActiveWindow
            if (r2 == null) {
                handler.postDelayed({ sendNow() }, 600)
                return@postDelayed
            }
            val f2 = findInput(r2, specFor(pkgOf(r2)))
            val txt = (f2?.text?.toString() ?: "").trim()
            if (txt.contains(pendingReply)) {
                sendNow()
            } else {
                dbg("SENT!")
                sendTries = 0
                handler.postDelayed({ goBackToList() }, 700)
            }
        }, 800)
    }

    private fun failBack(tag: String) {
        dbg(tag)
        ObserverLog.log(this, tag + " " + lastSender)
        sending = false
        analyzing = false
        setTries = 0
        sendTries = 0
        val root = rootInActiveWindow
        if (root != null && inVoiceMode(root)) exitVoiceMode(root)
        handler.postDelayed({ goBackToList() }, 400)
    }

    // ================= BACK (sirf target app ke andar) =================

    private fun goBackToList() {
        if (!queueActive) return
        sending = false
        analyzing = false
        backTries = 0
        stepBack()
    }

    private fun stepBack() {
        if (!queueActive) return
        val root = rootInActiveWindow
        if (root == null) return
        val pkg = pkgOf(root)
        if (pkg != Prefs.queuePkg(this)) return

        if (isOnList(root, specFor(pkg))) {
            backTries = 0
            sentInChat = 0
            expectingChat = false
            dbg("List par")
            return
        }
        if (backTries >= 3) {
            backTries = 0
            return
        }
        backTries++
        dbg("Back " + backTries)
        ObserverLog.log(this, "BACK " + backTries)
        performGlobalAction(GLOBAL_ACTION_BACK)
        handler.postDelayed({ if (queueActive) stepBack() }, 600)
    }

    // ================= UNREAD ROWS =================

    private class WorkRow(var node: AccessibilityNodeInfo, var name: String, var top: Int)

    private fun findUnreadRows(root: AccessibilityNodeInfo, spec: AppSpec?): List<WorkRow> {
        val dw = resources.displayMetrics.widthPixels
        val out = ArrayList<WorkRow>()
        val seen = HashSet<String>()
        val seeds = ArrayList<AccessibilityNodeInfo>()
        if (spec != null) {
            for (id in spec.unreadIds) collectByIdSuffix(root, id, seeds, 0)
            for (cd in spec.unreadCd) collectByCd(root, cd, seeds, 0)
        } else {
            collectByCd(root, "unread", seeds, 0)
        }
        for (s in seeds) {
            val row = findRowContainer(s, dw, 0)
            if (row == null) continue
            val name = rowName(row, s, spec)
            if (name == null || name.isEmpty()) continue
            if (isSystemRow(name)) continue
            if (!seen.add(name)) continue
            val r = Rect()
            row.getBoundsInScreen(r)
            if (r.isEmpty) continue
            out.add(WorkRow(row, name, r.top))
        }
        if (out.isEmpty() && spec == null) {
            findSignalsIn(root, dw, out, seen, 0)
        }
        out.sortBy { it.top }
        return out
    }

    private fun rowName(row: AccessibilityNodeInfo, seed: AccessibilityNodeInfo, spec: AppSpec?): String? {
        if (spec != null) {
            val n = findAnyById(row, spec.rowNameIds)
            if (n != null) {
                val t = n.text?.toString()
                if (t != null && t.trim().isNotEmpty()) return t.trim()
            }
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

    // generic fallback: right side ka chhota digit = unread badge
    private fun findSignalsIn(
        node: AccessibilityNodeInfo,
        dw: Int,
        out: MutableList<WorkRow>,
        seen: HashSet<String>,
        depth: Int
    ) {
        if (depth > 18) return
        if (node.childCount == 0) {
            val t = node.text?.toString()?.trim()
            if (t != null && t.matches(Regex("^\\d{1,2}$"))) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (!r.isEmpty && ((r.left + r.right) / 2) > dw * 0.60) {
                    val row = findRowContainer(node, dw, 0)
                    if (row != null) {
                        val texts = ArrayList<String>()
                        collectLeafTexts(row, texts, 0)
                        for (x in texts) {
                            if (x.length in 2..30 &&
                                !x.contains(":") &&
                                !x.matches(Regex("^\\d{1,2}(:\\d{2})?.*")) &&
                                !isSystemRow(x)
                            ) {
                                if (seen.add(x)) out.add(WorkRow(row, x, r.top))
                                break
                            }
                        }
                    }
                }
            }
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c != null) findSignalsIn(c, dw, out, seen, depth + 1)
        }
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

    // ================= SCREEN HELPERS =================

    private fun pkgOf(n: AccessibilityNodeInfo?): String? {
        if (n == null) return null
        val p = n.packageName
        if (p == null) return null
        return p.toString()
    }

    private fun idOf(n: AccessibilityNodeInfo?): String {
        if (n == null) return ""
        val v = n.viewIdResourceName
        return v ?: ""
    }

    private fun findAnyById(node: AccessibilityNodeInfo, suffixes: List<String>): AccessibilityNodeInfo? {
        for (s in suffixes) {
            val f = findByIdSuffix(node, s, 0)
            if (f != null) return f
        }
        return null
    }

    private fun isInChat(root: AccessibilityNodeInfo, spec: AppSpec?): Boolean {
        if (spec != null) {
            if (findAnyById(root, spec.entryIds) != null) return true
        }
        val field = findInput(root, spec)
        if (field == null) return false
        val r = Rect()
        field.getBoundsInScreen(r)
        val dh = resources.displayMetrics.heightPixels
        return r.top > dh * 0.55
    }

    private fun isOnList(root: AccessibilityNodeInfo, spec: AppSpec?): Boolean {
        if (spec != null) {
            if (findAnyById(root, spec.rowNameIds) != null) return true
            for (h in spec.listHints) {
                if (findNodeWithText(root, h, 0) != null) return true
            }
            return false
        }
        if (findNodeWithText(root, "search", 0) != null) return true
        return findNodeWithText(root, "unread", 0) != null
    }

    private fun isProfile(root: AccessibilityNodeInfo, spec: AppSpec?): Boolean {
        if (spec != null) {
            if (findAnyById(root, spec.entryIds) != null) return false
            for (h in spec.profileHints) {
                if (findNodeWithText(root, h, 0) != null) return true
            }
            return false
        }
        return findNodeWithText(root, "private album", 0) != null ||
                findNodeWithText(root, "profile", 0) != null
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
            if (c == null) continue
            val f = findNodeWithText(c, text, depth + 1)
            if (f != null) return f
        }
        return null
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
            if (c == null) continue
            val f = findLeafWithText(c, text, depth + 1)
            if (f != null) return f
        }
        return null
    }

    private fun collectLeafTexts(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (depth > 9) return
        val t = node.text?.toString()
        if (t != null && t.trim().isNotEmpty() && node.childCount == 0) out.add(t.trim())
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c != null) collectLeafTexts(c, out, depth + 1)
        }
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

    private fun findInput(node: AccessibilityNodeInfo, spec: AppSpec?): AccessibilityNodeInfo? {
        if (spec != null) {
            val e = findAnyById(node, spec.entryIds)
            if (e != null) return e
        }
        val all = ArrayList<AccessibilityNodeInfo>()
        collectEditables(node, all, 0)
        if (all.isEmpty()) return null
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

    private fun findSendButton(
        root: AccessibilityNodeInfo,
        fieldRect: Rect,
        dw: Int,
        spec: AppSpec?
    ): AccessibilityNodeInfo? {
        val out = ArrayList<AccessibilityNodeInfo>()
        collectSendCandidates(root, fieldRect, dw, out, 0)
        for (c in out) {
            if (c.isClickable) return c
        }
        if (spec != null) {
            val n = findAnyById(root, spec.sendIds)
            if (n != null) return n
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
        if ((label != null && label.lowercase().contains("send")) ||
            idOf(node).endsWith("/send")) {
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

    // ================= MESSAGE SCRAPE =================

    private fun scrapeMessages(root: AccessibilityNodeInfo, spec: AppSpec?): List<Pair<String, Boolean>> {
        val out = ArrayList<Pair<String, Boolean>>()
        val dw = resources.displayMetrics.widthPixels
        val dh = resources.displayMetrics.heightPixels
        var inputTop = dh
        val f = findInput(root, spec)
        if (f != null) {
            val fr = Rect()
            f.getBoundsInScreen(fr)
            if (!fr.isEmpty) inputTop = fr.top
        }
        if (inputTop >= dh) return emptyList()
        if (spec != null) collectByIds(root, spec.msgIds, out, dw, dh, inputTop)
        if (out.isEmpty()) collectMessages(root, out, dw, dh, inputTop, 0)
        var chatName = ""
        try { chatName = readChatName(root).trim().lowercase() } catch (e: Exception) { }
        return out.takeLast(12).filter { m ->
            val t = m.first.trim().lowercase()
            t.isNotEmpty() && t != chatName
        }
    }

    private fun collectByIds(
        root: AccessibilityNodeInfo,
        ids: List<String>,
        out: ArrayList<Pair<String, Boolean>>,
        dw: Int,
        dh: Int,
        inputTop: Int
    ) {
        val nodes = ArrayList<AccessibilityNodeInfo>()
        for (id in ids) collectByIdSuffix(root, id, nodes, 0)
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
            val ours = (dw - r.right) < r.left
            out.add(Pair(txt, ours))
        }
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
            if (raw != null && !hasTextChild(node)) {
                val t = raw.trim()
                if (t.isNotEmpty() && !looksLikeMeta(t)) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    if (!r.isEmpty) {
                        val cy = (r.top + r.bottom) / 2
                        val cx = (r.left + r.right) / 2
                        val tooClose = r.bottom > inputTop - dp(64)
                        if (cy > dh * 0.33 && !tooClose) out.add(Pair(t, cx > dw / 2))
                    }
                }
            }
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c != null) collectMessages(c, out, dw, dh, inputTop, depth + 1)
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

    private fun readChatName(root: AccessibilityNodeInfo): String {
        val dh = resources.displayMetrics.heightPixels
        val texts = ArrayList<String>()
        collectHeaderTexts(root, texts, dh, 0)
        for (x in texts) {
            if (x.length in 2..30 && !x.contains(":") && !x.startsWith("[") && !looksLikeMeta(x)) {
                return x
            }
        }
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
            if (cy > dh * 0.04 && cy < dh * 0.16) out.add(t.trim())
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            if (c != null) collectHeaderTexts(c, out, dh, depth + 1)
        }
    }

    private fun looksLikeMeta(t: String): Boolean {
        if (t.length <= 1) return true
        if (Regex("^.{2,22}: .+").containsMatchIn(t)) return true
        val low = t.lowercase()
        if (t.matches(Regex("^\\d{1,3}$"))) return true
        if (t.matches(Regex("^\\d{1,2}:\\d{2}.*"))) return true
        if (t.matches(Regex("^\\d{4}/.*"))) return true
        if (t.matches(Regex("^\\d+/\\d+$"))) return true
        if (t.matches(Regex("^\\d{1,2}[/-]\\d{1,2}[/-]\\d{2,4}$"))) return true
        if (low == "say something") return true
        if (t.endsWith("…") || t.endsWith("...")) return true
        if (low == "today" || low == "yesterday" || low == "tomorrow") return true
        if (low.contains("end-to-end encrypted")) return true
        if (low.startsWith("tap to learn more")) return true
        if (low.contains("waiting for this message")) return true
        if (low.contains("missed voice call") || low.contains("missed video call")) return true
        if (low == "online" || low.startsWith("online |")) return true
        if (low == "delivered" || low == "read") return true
        if (low == "photo" || low == "video" || low == "audio" || low == "document" ||
            low == "sticker" || low == "gif" || low == "contact" || low == "location" ||
            low == "live location" || low == "voice message") return true
        if (low == "unread" || low.contains("unread message")) return true
        if (low == "next unread") return true
        return false
    }

    // ================= VOICE MODE GUARD =================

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

    private fun exitVoiceMode(root: AccessibilityNodeInfo) {
        val dh = resources.displayMetrics.heightPixels
        val nodes = ArrayList<AccessibilityNodeInfo>()
        collectBottomLeaves(root, nodes, (dh * 0.62).toInt(), 0)
        for (n in nodes) {
            val t = n.text?.toString()?.trim()?.lowercase() ?: ""
            val cd = n.contentDescription?.toString()?.trim()?.lowercase() ?: ""
            if (cd.contains("delete") || cd.contains("cancel") || cd.contains("discard") ||
                t.contains("delete") || t.contains("cancel")) {
                if (clickUp(n)) return
            }
        }
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    // ================= HISTORY RECORD =================

    private val recordHandler: Handler = Handler(Looper.getMainLooper())
    private val recordRunnable: Runnable = Runnable {
        try {
            val root = rootInActiveWindow
            if (root != null && pkgOf(root) == Prefs.queuePkg(this) && isInChat(root, specFor(pkgOf(root)))) {
                val msgs = scrapeMessages(root, specFor(pkgOf(root)))
                if (msgs.size >= 2) {
                    ReplyGenerator.recordChat(this, readChatName(root), msgs)
                }
            }
        } catch (e: Exception) { }
    }

    private fun scheduleRecord() {
        recordHandler.removeCallbacks(recordRunnable)
        recordHandler.postDelayed(recordRunnable, 1500)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString()
        if (pkg == null) return
        if (pkg != Prefs.queuePkg(this)) return
        scheduleRecord()
        recorder?.onEvent(event)
        if (!queueActive) return
        if (sending || analyzing) return
        scheduleProcess(600)
    }

    override fun onInterrupt() { }
}
