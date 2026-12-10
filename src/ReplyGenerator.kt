package com.autoreply.ai

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

object ReplyGenerator {

    // Pehla reply sirf "ji" se shuru hota hai.
    private const val FIRST_OPEN = "ji, "

    private const val SP = "autoreply_gen"

    // sender -> bucket -> recently used replies (repeat rokne ke liye)
    private val recent = HashMap<String, MutableList<String>>()
    private val recentAll = HashMap<String, MutableList<String>>()

    fun generate(
        context: Context,
        sender: String,
        screenLines: List<String>,
        newMessage: String
    ): String? {
        if (newMessage.isBlank()) return null
        val app = context.applicationContext

        // Pehla interaction - "ji" se shuru, one time only
        if (!firstDone(app, sender)) {
            markFirst(app, sender)
            val answer = localReply(sender, newMessage)
            return if (answer.isNotBlank()) FIRST_OPEN + answer else "ji bolo, kya baat karni hai"
        }

        val apiKey = Prefs.apiKey(context)
        if (apiKey.isNotBlank()) {
            try {
                val ai = sanitize(askOpenAI(context, apiKey, sender, screenLines, newMessage))
                val words = ai.split(Regex("\\s+")).count { it.isNotBlank() }
                val last = lastReply(sender)
                if (ai.isNotBlank() && words in 1..22 && !ai.equals(last, ignoreCase = true)) {
                    remember(sender, ai)
                    return ai
                }
            } catch (e: Exception) {
                // fail ho to templates
            }
        }
        return localReply(sender, newMessage)
    }

    // ---------- first reply flag ----------

    private fun firstDone(ctx: Context, sender: String): Boolean =
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
            .getBoolean("first_" + sender.hashCode(), false)

    private fun markFirst(ctx: Context, sender: String) {
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE)
            .edit().putBoolean("first_" + sender.hashCode(), true).apply()
    }

    // ---------- repeat control ----------

    private fun lastReply(sender: String): String? =
        recentAll[sender]?.lastOrNull()

    private fun remember(sender: String, reply: String) {
        val all = recentAll.getOrPut(sender) { mutableListOf() }
        all.add(reply)
        while (all.size > 6) all.removeAt(0)
    }

    private fun pick(sender: String, bucket: String, list: List<String>): String {
        val key = sender + "|" + bucket
        val used = recent.getOrPut(key) { mutableListOf() }
        val global = recentAll.getOrPut(sender) { mutableListOf() }

        val fresh = list.filter { it !in used && it !in global }
        val pool = if (fresh.isNotEmpty()) fresh else list.filter { it !in used }
        val chosen = (if (pool.isNotEmpty()) pool else list).random()

        used.add(chosen)
        while (used.size > (list.size / 2).coerceAtLeast(1)) used.removeAt(0)
        remember(sender, chosen)
        return chosen
    }

    // ---------- AI ----------

    private val EMOJI = Regex(
        "[\\u2190-\\u21FF\\u2300-\\u23FF\\u2600-\\u27BF\\u2B00-\\u2BFF\\uFE0F\\u200D]" +
            "|\\uD83C[\\uDF00-\\uDFFF]|\\uD83D[\\uDC00-\\uDE4F]|\\uD83E[\\uDD00-\\uDDFF]"
    )

    private fun sanitize(raw: String): String {
        var s = raw.replace(Regex("\\s*\\n+\\s*"), " ").trim()
        s = s.replace(EMOJI, " ")
        s = s.trim('"', '\'', '*', '_', '`', ' ')
        s = s.removePrefix("Reply:").removePrefix("reply:").trim()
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
        screenLines
            .filterNot { it.trim().equals(newMessage.trim(), ignoreCase = true) }
            .filterNot { it.trim().lowercase() in setOf("online", "typing…", "typing...", "last seen recently", "message", "today") }
            .takeLast(14)
            .forEach { convo.append(it).append("\n") }

        val myOld = history.filter { it.first == "me" }.takeLast(8)
            .joinToString(" | ") { it.second }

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

        val userPrompt = "Chat so far:\n" + convo +
            "\nYour previous replies (do not repeat these): " + myOld +
            "\nNew message from " + sender + ": " + newMessage +
            "\n\nWrite ONLY your next reply as one line. Answer them. No emoji. No question unless it feels natural."

        val conn = URL("https://api.openai.com/v1/chat/completions").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 12000
        conn.readTimeout = 15000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Authorization", "Bearer " + apiKey)

        val body = JSONObject().apply {
            put("model", "gpt-4o-mini")
            put("temperature", 0.85)
            put("max_tokens", 70)
            put("presence_penalty", 0.5)
            put("frequency_penalty", 0.6)
            put("messages", org.json.JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", systemPrompt))
                put(JSONObject().put("role", "user").put("content", userPrompt))
            })
        }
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

        fun List<String>.hits(text: String) = any {
            Regex("(?<![a-z])" + Regex.escape(it) + "(?![a-z])").containsMatchIn(text)
        }

        // 1. Personal cheezein - seedha mana, par conversation chalu rakho
        if (listOf("number", "numbr", "no do", "whatsapp", "wp", "insta", "instagram", "snap", "telegram id").hits(lower)) {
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
        if (listOf("photo", "pic", "selfi", "dp", "pic bhej").hits(lower)) {
            return pick(sender, "photo", listOf(
                "photo baad me, abhi phone me purani padi hain",
                "selfie abhi achi nahi aa rahi, light kharab hai",
                "dp dekh lo, wahi kaafi hai",
                "photo bhejungi, pehle baat karo thodi",
                "camera se dur hoon abhi, baad me bhejti hoon"
            ))
        }
        if (listOf("milna", "milte", "meet", "mulakat", "mil sakte").hits(lower)) {
            return pick(sender, "meet", listOf(
                "milna to hai ek din, abhi schedule kharab hai",
                "milne ka plan banega, pehle baat to ho jaye",
                "haan milte hain, par pehle thoda aur jaan lo mujhe",
                "milna acha lagega, weekend ka dekhte hain",
                "abhi to mushkil hai, kuch hafte baad pakka"
            ))
        }
        if (listOf("address", "ghar kaha", "kahan rehti", "location").hits(lower)) {
            return pick(sender, "addr", listOf(
                "delhi side hi rehti hoon, area baad me",
                "address lamba hai, city se kaam chalao",
                "yahan se hi hoon, aur aap",
                "ghar kaha se kya hoga, pehle baat karo na"
            ))
        }
        if (listOf("naam", "name", "kya bulau", "naam kya").hits(lower)) {
            return pick(sender, "name", listOf(
                "naam se kya hoga, yahan baat karo",
                "guess karo na",
                "naam batane layak nahi mera, kuch aur poocho",
                "aap naam pe mat jao, baat pe jao"
            ))
        }
        if (listOf("umar", "age", "kitne saal", "konsa saal").hits(lower)) {
            return pick(sender, "age", listOf(
                "umar chhoti nahi hai ab",
                "20s me hoon, bas itna kaafi hai",
                "guess kar lo, 20 se 25 ke beech",
                "itna sab pooch liya, ab baat karo"
            ))
        }

        // 2. Compliment / flirt
        if (listOf("cute", "sundar", "pretty", "beautiful", "achi lagti", "acha lagta", "vibe", "smile", "pyari", "hot").hits(lower)) {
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
        if (listOf("pasand", "pyar", "love", "dil", "crush", "like karti").hits(lower)) {
            return pick(sender, "love", listOf(
                "pasand to aap bhi aa rahe ho",
                "itni jaldi, abhi to shuru hua hai",
                "dil aa gaya to ab kya karein",
                "haan kaafi acha lag raha hai baat karke",
                "dekh lo, ab sambhalo"
            ))
        }

        // 3. Greeting
        if (listOf("hi", "hello", "hey", "hii", "heyy", "hola", "namaste").hits(lower)) {
            return pick(sender, "greet", listOf(
                "heyy, kya haal",
                "hi hi, kahan the ab tak",
                "hello, aaj din kaisa ja raha",
                "heyy, kaisi chal rahi hai",
                "hi, itne der baad yaad aayi",
                "hii, kya kiya din bhar"
            ))
        }
        if (listOf("gm", "good morning", "subah").hits(lower)) {
            return pick(sender, "gm", listOf(
                "gm, aaj jaldi uth gaye",
                "good morning, chai pi li",
                "gm gm, subah subah yaad kar liya",
                "good morning, din acha jaye"
            ))
        }
        if (listOf("gn", "good night", "so rahe", "so jao").hits(lower)) {
            return pick(sender, "gn", listOf(
                "gn, kal baat karte hain",
                "good night, sapne me milte hain",
                "so jao ab, raat kaafi hai",
                "gn, phone side me rakh do"
            ))
        }

        // 4. Haal / kya kar rahe
        if (listOf("kaise ho", "kaisi ho", "kya haal", "how are you", "kya chal raha").hits(lower)) {
            return pick(sender, "how", listOf(
                "theek hoon, aap batao",
                "bas chal raha hai, aaj thoda slow",
                "first class, tumhara kya haal",
                "thik hoon yr, kaam se thaka hua",
                "acha hoon, tum bolo"
            ))
        }
        if (listOf("kya kar rah", "kya kar rahi", "kya kar rahe", "busy ho", "free ho", "kar rahi ho").hits(lower)) {
            return pick(sender, "doing", listOf(
                "kuch nahi, bas phone chala rahi hoon",
                "sofa pe leti hoon aur bore ho rahi hoon",
                "khana banane ka mann nahi kar raha, bas padi hoon",
                "series dekh rahi thi, beech me aa gaye",
                "kuch khaas nahi, tum batao",
                "aaj kuch bhi productive nahi kiya"
            ))
        }
        if (listOf("bore", "boring", "kya karu", "time pass").hits(lower)) {
            return pick(sender, "bored", listOf(
                "bore ho rahi hoon, aap aa gaye to acha laga",
                "bore ho to baat karo na, main hoon",
                "borepan to yahan bhi hai",
                "kuch nahi kar rahi, baat karte hain"
            ))
        }
        if (listOf("busy", "baad me", "abhi busy").hits(lower)) {
            return pick(sender, "busy", listOf(
                "koi baat nahi, jab free ho tab bolo",
                "theek hai, main wait kar leti hoon",
                "chalta hai, kaam pe dhyan do",
                "busy ho to baad me, main hoon hi"
            ))
        }

        // 5. Thank / bye / hasi
        if (listOf("thank", "thanks", "shukriya", "dhanyavad", "thnx", "tysm").hits(lower)) {
            return pick(sender, "thanks", listOf(
                "koi baat nahi yr",
                "itna formal mat bano",
                "welcome welcome",
                "arre isme thank ki kya baat",
                "bas bas, zyada nahi"
            ))
        }
        if (listOf("bye", "gtg", "chalta", "chalte", "nikal", "so rahi", "baad me baat").hits(lower)) {
            return pick(sender, "bye", listOf(
                "acha chalo, baad me baat karte hain",
                "theek hai, take care",
                "nikal rahe ho, theek hai bye",
                "ok bye, khayal rakhna",
                "chalo milte hain phir"
            ))
        }
        if (listOf("lol", "haha", "hehe", "hahaha").hits(lower)) {
            return pick(sender, "lol", listOf(
                "haha sach me",
                "hasi rok nahi pa rahi",
                "lol yr tum bhi na",
                "itna funny nahi tha",
                "hahaha bas karo ab"
            ))
        }

        // 6. Short replies
        if (listOf("haan", "han", "hn", "yes", "yeah", "yep", "ok", "okk", "acha", "achha", "hmm", "hmmm", "sahi", "theek").hits(lower)) {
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
