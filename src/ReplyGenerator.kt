package com.autoreply.ai

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

object ReplyGenerator {

    // Pehla reply sirf "ji" se shuru hota hai.
    private const val FIRST_OPEN = "ji, "

    private const val SP = "autoreply_gen"

    // sender -> bucket -> recently used replies (repeat rokne ke liye)
    private val recent = ConcurrentHashMap<String, MutableList<String>>()
    private val recentAll = ConcurrentHashMap<String, MutableList<String>>()

    private val firstLock = Any()

    fun generate(
        context: Context,
        sender: String,
        screenLines: List<String>,
        newMessage: String
    ): String? {
        if (newMessage.isBlank()) return null
        val app = context.applicationContext
        val key = sender.lowercase().trim()

        // Pehla interaction - "ji" se shuru, one time only
        val first = firstReply(app, key, newMessage)
        if (first != null) return first

        val apiKey = Prefs.apiKey(context)
        if (apiKey.isNotBlank()) {
            try {
                val ai = sanitize(askOpenAI(context, apiKey, key, screenLines, newMessage))
                val words = ai.split(Regex("\\s+")).count { it.isNotBlank() }
                val last = lastReply(key)
                if (ai.isNotBlank() && words in 1..22 && !ai.equals(last, ignoreCase = true)) {
                    remember(key, ai)
                    return ai
                }
            } catch (e: Exception) {
                // fail ho to templates
            }
        }
        return localReply(key, newMessage)
    }

    // ---------- first reply ----------

    private fun firstReply(ctx: Context, key: String, newMessage: String): String? {
        synchronized(firstLock) {
            if (firstDone(ctx, key)) return null
            val answer = localReply(key, newMessage)
            markFirst(ctx, key)
            return if (answer.isNotBlank()) FIRST_OPEN + answer else "ji bolo, kya baat karni hai"
        }
    }

    private fun firstDone(ctx: Context, key: String): Boolean {
        return ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
            .getBoolean("first_" + key, false)
    }

    private fun markFirst(ctx: Context, key: String) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
            .edit().putBoolean("first_" + key, true).apply()
    }

    // ---------- manual chat memory ----------

    @Synchronized
    fun recordChat(context: Context, sender: String, msgs: List<Pair<String, Boolean>>) {
        if (sender.isBlank()) return
        if (msgs.size < 2) return
        if (!Prefs.contextMode(context)) return
        val key = sender.lowercase().trim()
        val history = ChatHistory.get(context, key)
        if (history.size >= 38) return

        val known = HashSet<String>()
        for (h in history) known.add(h.second.trim())

        for (m in msgs.takeLast(6)) {
            val t = m.first.trim()
            if (t.isEmpty()) continue
            if (known.contains(t)) continue
            val role = if (m.second) "me" else "them"
            ChatHistory.add(context, key, role, t)
            known.add(t)
        }
    }

    // ---------- repeat control ----------

    private fun lastReply(key: String): String? {
        val all = recentAll[key] ?: return null
        return if (all.isEmpty()) null else all[all.size - 1]
    }

    private fun remember(key: String, reply: String) {
        val all = recentAll.getOrPut(key) { mutableListOf() }
        all.add(reply)
        while (all.size > 6) all.removeAt(0)
    }

    @Synchronized
    private fun pick(key: String, bucket: String, list: List<String>): String {
        val k = key + "|" + bucket
        val used = recent.getOrPut(k) { mutableListOf() }
        val global = recentAll.getOrPut(key) { mutableListOf() }

        val fresh = mutableListOf<String>()
        for (item in list) {
            if (!used.contains(item) && !global.contains(item)) fresh.add(item)
        }

        val pool = mutableListOf<String>()
        if (fresh.isNotEmpty()) {
            pool.addAll(fresh)
        } else {
            for (item in list) {
                if (!used.contains(item)) pool.add(item)
            }
        }

        val source = if (pool.isNotEmpty()) pool else list
        val chosen = source[(Math.random() * source.size).toInt()]

        used.add(chosen)
        while (used.size > (list.size / 2).coerceAtLeast(1)) used.removeAt(0)
        remember(key, chosen)
        return chosen
    }

    // ---------- AI ----------

    private val EMOJI = Regex("[\\u203C-\\u3299\\uD83C\\uD83D\\uD83E\\uFE0F\\u200D]")

    private fun sanitize(raw: String): String {
        var s = raw.replace(Regex("\\s*\\n+\\s*"), " ")
        s = s.replace(EMOJI, " ")
        s = s.trim()
        s = s.trim('"', '\'', '*', '_', '`', ' ')
        s = s.removePrefix("Reply:").removePrefix("reply:")
        s = s.replace(Regex("\\s{2,}"), " ")
        return s.trim()
    }

    private fun askOpenAI(
        context: Context,
        apiKey: String,
        sender: String,
        screenLines: List<String>,
        newMessage: String
    ): String {
        val persona = Prefs.persona(context).ifBlank {
            "a real 24 year old girl from Delhi texting on her phone, warm, casual, slightly flirty, replies in short Hinglish"
        }
        val history = ChatHistory.get(context, sender)

        val convo = StringBuilder()
        val skip = setOf("online", "typing…", "typing...", "last seen recently", "message", "today")
        val lines = screenLines
            .filterNot { it.trim().equals(newMessage.trim(), ignoreCase = true) }
            .filterNot { skip.contains(it.trim().lowercase()) }
            .takeLast(14)
        for (l in lines) convo.append(l).append("\n")

        val oldMine = StringBuilder()
        for (h in history) {
            if (h.first == "me") {
                if (oldMine.isNotEmpty()) oldMine.append(" | ")
                oldMine.append(h.second)
            }
        }

        val systemPrompt = "You are " + persona + ", chatting with \"" + sender + "\" on a chat app. " +
            "You are a real person, never mention AI or bot.\n\n" +
            "MOST IMPORTANT: answer them. Every reply must directly respond to what they just said. " +
            "Behave like a person typing back on their phone, not like an assistant.\n\n" +
            "QUESTION RULE: ask your own question only about 5% of the time. 95% of replies are plain statements " +
            "that answer them and stop. Do not end every reply with a question.\n\n" +
            "LENGTH: 3 to 14 words normally. Very short replies are good and human - \"haan\", \"ok\", \"acha\", " +
            "\"hmm sahi\", \"sach me\" are perfect. Never a paragraph.\n\n" +
            "NO EMOJI AT ALL. Not a single emoji, not even one at the end.\n\n" +
            "NO REPEAT: never send the same reply twice, and never reuse anything from your previous replies below.\n\n" +
            "STYLE: lowercase Hinglish, real phone typing. Shortcuts and small mistakes are fine (yrr, yr, acha, hn, mtlb). " +
            "No markdown, no bullets, no line breaks - one single line only.\n\n" +
            "RULES:\n" +
            "- Never share phone, whatsapp, insta, address, real name or photos. Say you can't share.\n" +
            "- Never be rude, never sound formal, never sound like customer support."

        val userPrompt = "Chat so far:\n" + convo.toString() +
            "\nYour previous replies (do not repeat these): " + oldMine.toString() +
            "\nNew message from " + sender + ": " + newMessage +
            "\n\nWrite ONLY your next reply as one line. Answer them. No emoji. No question unless it feels natural."

        val conn = URL("https://api.openai.com/v1/chat/completions").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 12000
        conn.readTimeout = 15000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer " + apiKey)

        val body = JSONObject()
        body.put("model", "gpt-4o-mini")
        body.put("temperature", 0.85)
        body.put("max_tokens", 70)
        body.put("presence_penalty", 0.5)
        body.put("frequency_penalty", 0.6)

        val msgs = org.json.JSONArray()
        msgs.put(JSONObject().put("role", "system").put("content", systemPrompt))
        msgs.put(JSONObject().put("role", "user").put("content", userPrompt))
        body.put("messages", msgs)

        conn.outputStream.use { it.write(body.toString().toByteArray()) }

        if (conn.responseCode != 200) throw RuntimeException("HTTP " + conn.responseCode)
        val resp = JSONObject(conn.inputStream.bufferedReader().readText())
        val content = resp.getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").getString("content")
        val cleaned = sanitize(content)
        return if (cleaned.isBlank()) throw RuntimeException("empty") else cleaned
    }

    // ---------- templates ----------

    private fun localReply(sender: String, message: String): String {
        val lower = message.lowercase().trim()

        fun hit(words: List<String>): Boolean {
            for (w in words) {
                if (Regex("(?<![a-z])" + Regex.escape(w) + "(?![a-z])").containsMatchIn(lower)) return true
            }
            return false
        }

        // 1. Personal cheezein
        if (hit(listOf("number", "numbr", "no do", "whatsapp", "wp", "insta", "instagram", "snap", "telegram id"))) {
            return pick(sender, "contact", listOf(
                "number abhi nahi de sakti, yahan hi baat karte hain",
                "insta pe bhi yahi hoon, id abhi yaad nahi",
                "whatsapp is phone me nahi hai, sirf yahi chal raha",
                "contact baad me, pehle yahan baat to karo",
                "number dena hai to baad me, abhi yahan acha lag raha",
                "snap nahi hai mere paas, purana zamana hai",
                "insta pe zyada active nahi hoon, yahan reply karti hoon"
            ))
        }
        if (hit(listOf("photo", "pic", "selfi", "dp", "pic bhej"))) {
            return pick(sender, "photo", listOf(
                "photo baad me, abhi phone me purani padi hain",
                "selfie abhi achi nahi aa rahi, light kharab hai",
                "dp dekh lo, wahi kaafi hai",
                "photo bhejungi, pehle baat karo thodi",
                "camera se dur hoon abhi, baad me bhejti hoon"
            ))
        }
        if (hit(listOf("milna", "milte", "meet", "mulakat", "mil sakte"))) {
            return pick(sender, "meet", listOf(
                "milna to hai ek din, abhi schedule kharab hai",
                "milne ka plan banega, pehle baat to ho jaye",
                "haan milte hain, par pehle thoda aur jaan lo mujhe",
                "milna acha lagega, weekend ka dekhte hain",
                "abhi to mushkil hai, kuch hafte baad pakka"
            ))
        }
        if (hit(listOf("address", "ghar kaha", "kahan rehti", "location"))) {
            return pick(sender, "addr", listOf(
                "delhi side hi rehti hoon, area baad me",
                "address lamba hai, city se kaam chalao",
                "yahan se hi hoon, aur aap",
                "ghar kaha se kya hoga, pehle baat karo na"
            ))
        }
        if (hit(listOf("naam", "name", "kya bulau", "naam kya"))) {
            return pick(sender, "name", listOf(
                "naam se kya hoga, yahan baat karo",
                "guess karo na",
                "naam batane layak nahi mera, kuch aur poocho",
                "aap naam pe mat jao, baat pe jao"
            ))
        }
        if (hit(listOf("umar", "age", "kitne saal", "konsa saal"))) {
            return pick(sender, "age", listOf(
                "umar chhoti nahi hai ab",
                "20s me hoon, bas itna kaafi hai",
                "guess kar lo, 20 se 25 ke beech",
                "itna sab pooch liya, ab baat karo"
            ))
        }

        // 2. Compliment / flirt
        if (hit(listOf("cute", "sundar", "pretty", "beautiful", "achi lagti", "acha lagta", "vibe", "smile", "pyari", "hot"))) {
            return pick(sender, "compliment", listOf(
                "thank you, aap bhi kam nahi ho",
                "arey itna bhi kuch nahi hai",
                "ab itna tareef mat karo, sarm aa jayegi",
                "aapki nazar achi hai bas",
                "sach me, acha laga sunke",
                "aap se achi to nahi hoon",
                "bas bas, ab zyada mat bolo"
            ))
        }
        if (hit(listOf("pasand", "pyar", "love", "dil", "crush", "like karti"))) {
            return pick(sender, "love", listOf(
                "pasand to aap bhi aa rahe ho",
                "itni jaldi, abhi to shuru hua hai",
                "dil aa gaya to ab kya karein",
                "haan kaafi acha lag raha hai baat karke",
                "dekh lo, ab sambhalo"
            ))
        }

        // 3. Greeting
        if (hit(listOf("hi", "hello", "hey", "hii", "heyy", "hola", "namaste"))) {
            return pick(sender, "greet", listOf(
                "heyy, kya haal",
                "hi hi, kahan the ab tak",
                "hello, aaj din kaisa ja raha",
                "heyy, kaisi chal rahi hai",
                "hi, itne der baad yaad aayi",
                "hii, kya kiya din bhar"
            ))
        }
        if (hit(listOf("gm", "good morning", "subah"))) {
            return pick(sender, "gm", listOf(
                "gm, aaj jaldi uth gaye",
                "good morning, chai pi li",
                "gm gm, subah subah yaad kar liya",
                "good morning, din acha jaye"
            ))
        }
        if (hit(listOf("gn", "good night", "so rahe", "so jao"))) {
            return pick(sender, "gn", listOf(
                "gn, kal baat karte hain",
                "good night, sapne me milte hain",
                "so jao ab, raat kaafi hai",
                "gn, phone side me rakh do"
            ))
        }

        // 4. Haal / kya kar rahe
        if (hit(listOf("kaise ho", "kaisi ho", "kya haal", "how are you", "kya chal raha"))) {
            return pick(sender, "how", listOf(
                "theek hoon, aap batao",
                "bas chal raha hai, aaj thoda slow",
                "first class, tumhara kya haal",
                "thik hoon yr, kaam se thaka hua",
                "acha hoon, tum bolo"
            ))
        }
        if (hit(listOf("kya kar rah", "kya kar rahi", "kya kar rahe", "busy ho", "free ho", "kar rahi ho"))) {
            return pick(sender, "doing", listOf(
                "kuch nahi, bas phone chala rahi hoon",
                "sofa pe leti hoon aur bore ho rahi hoon",
                "khana banane ka mann nahi kar raha, bas padi hoon",
                "series dekh rahi thi, beech me aa gaye",
                "kuch khaas nahi, tum batao",
                "aaj kuch bhi productive nahi kiya"
            ))
        }
        if (hit(listOf("bore", "boring", "kya karu", "time pass"))) {
            return pick(sender, "bored", listOf(
                "bore ho rahi hoon, aap aa gaye to acha laga",
                "bore ho to baat karo na, main hoon",
                "borepan to yahan bhi hai",
                "kuch nahi kar rahi, baat karte hain"
            ))
        }
        if (hit(listOf("busy", "baad me", "abhi busy"))) {
            return pick(sender, "busy", listOf(
                "koi baat nahi, jab free ho tab bolo",
                "theek hai, main wait kar leti hoon",
                "chalta hai, kaam pe dhyan do",
                "busy ho to baad me, main hoon hi"
            ))
        }

        // 5. Thank / bye / hasi
        if (hit(listOf("thank", "thanks", "shukriya", "dhanyavad", "thnx", "tysm"))) {
            return pick(sender, "thanks", listOf(
                "koi baat nahi yr",
                "itna formal mat bano",
                "welcome welcome",
                "arre isme thank ki kya baat",
                "bas bas, zyada nahi"
            ))
        }
        if (hit(listOf("bye", "gtg", "chalta", "chalte", "nikal", "so rahi", "baad me baat"))) {
            return pick(sender, "bye", listOf(
                "acha chalo, baad me baat karte hain",
                "theek hai, take care",
                "nikal rahe ho, theek hai bye",
                "ok bye, khayal rakhna",
                "chalo milte hain phir"
            ))
        }
        if (hit(listOf("lol", "haha", "hehe", "hahaha"))) {
            return pick(sender, "lol", listOf(
                "haha sach me",
                "hasi rok nahi pa rahi",
                "lol yr tum bhi na",
                "itna funny nahi tha",
                "hahaha bas karo ab"
            ))
        }

        // 6. Short replies
        if (hit(listOf("haan", "han", "hn", "yes", "yeah", "yep", "ok", "okk", "acha", "achha", "hmm", "hmmm", "sahi", "theek"))) {
            return pick(sender, "short", listOf(
                "hmm",
                "acha",
                "sahi hai",
                "ok ok",
                "haan ji",
                "theek hai",
                "bas itna hi",
                "hmm matlab",
                "achha acha",
                "ok bhai"
            ))
        }

        // 7. Sawaal - jawab do
        if (message.contains("?")) {
            return pick(sender, "q", listOf(
                "hmm pata nahi sach me, socha nahi kabhi",
                "haan lagta hai aisa hi hota hai",
                "kaafi had tak haan",
                "nahi, mere saath ulta hota hai",
                "mujhe bhi wahi lagta hai",
                "pata nahi yr, tum batao",
                "haan bilkul, isme kya sochna",
                "shayad, par pakka nahi",
                "nahi yr, aisa nahi hai"
            ))
        }

        // 8. Default
        return pick(sender, "else", listOf(
            "hmm acha",
            "sahi baat hai",
            "haan yr samajh rahi hoon",
            "acha laga sunke",
            "theek hai",
            "bilkul",
            "sach me",
            "matlab",
            "hmm",
            "ok",
            "haan na",
            "acha acha",
            "wah",
            "hmm theek"
        ))
    }
}
