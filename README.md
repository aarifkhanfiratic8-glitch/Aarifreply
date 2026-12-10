Project: AutoReply AI — Android app (Kotlin, no external libs, minSdk 24, targetSdk 34).
Accessibility Service + Notification Listener se WhatsApp / Telegram / Instagram / Messenger / Toki par auto-reply bhejta hai.
Flow: notification ya queue -> chat kholta hai -> screen scrape karta hai -> ReplyGenerator se reply -> type + send -> "next unread".

Goal: replies 100% human jaisi hon. Answer-first. Khud ka sawaal sirf ~5% baar. Emoji bilkul nahi. "AI/bot" shabd kabhi nahi. Pehla reply "ji, ..." se shuru. Koi reply consecutive repeat na ho. Templates me 8-16 variants per branch.

Yahan changes kar sakte ho:
- src/ReplyGenerator.kt
- src/AutoAccessibilityService.kt
- src/ReplyService.kt
- src/Prefs.kt
- res/xml/accessibility_service_config.xml

Yahan mat karo:
- src/MainActivity.kt ka UI structure
- src/ChatHistory.kt ka public API
- build.gradle.kts, AndroidManifest.xml, CI workflow

Rules:
- Pure Kotlin/Android SDK, koi naya dependency nahi.
- Public signatures na todo: ReplyGenerator.generate(Context, String, List<String>, String), ReplyGenerator.recordChat(Context, String, List<Pair<String,Boolean>>), ChatHistory.* — service inhe call karti hai.
- Har change compile hona chahiye (gradle assembleDebug clean chale).
- Network call kabhi main thread par nahi.
- Accessibility config me canPerformGestures aur flagIncludeNotImportantViews rehne do.
- Overlay bubble, arc menu, macro recorder ka behaviour na badlo.
- Sirf wo code badlo jo zaroori hai, poora file rewrite mat karo.

Kaam:
1. ReplyGenerator ke templates me variety badhao, tone insaan jaisi rakho, repeat control strong karo.
2. looksLikeMeta ka over-filtering theek karo (chhote messages, "..." wale, "album"/"diamond"/"unlocked" wale real messages drop ho rahe hain).
3. greetFirst ko ReplyGenerator se jodo, hardcoded "aur batao, kaise ho?" hatao.
4. ReplyService me "them" message reply se pehle history me daalo aur per-chat 3s throttle lagao.
5. Main thread par chal rahe network / heavy kaam background me shift karo.
6. Prefs.queueIntervalMs ko heartbeat me use karo, warna UI ka Interval field bekar hai.

Har change ke baad batao: kaunsi file, kaunsi line, aur kyun.
