package com.aura.assistant.brain

import java.util.Locale

/**
 * Phonetic, cross-script, and fuzzy typo correction engine for noisy ASR transcripts and broken Hinglish input.
 *
 * Designed to run fast on-device (<2ms) across:
 * 1. [IshaToolRouter] tool matching (so garbled/Devanagari/typo commands still receive the right tools)
 * 2. [OfflineReflexEngine] & [LocalCommandPlanner] deterministic execution
 * 3. [GeminiChatService] & [GeminiLiveClient] prompt/transcript repair and N-best ASR selection
 */
object IshaSpeechCorrector {

    private val MULTI_PHRASE_REPLACEMENTS: List<Pair<Regex, String>> = listOf(
        Regex("""(?i)\byou\s*tube\b|\bu\s*tube\b|यूट्यूब|युट्यूब|यू\s*ट्यूब|युटुब|यूटूब""") to "youtube",
        Regex("""(?i)\bwhat['’]?s\s*app\b|\bwhats\s*app\b|\bwts\s*app\b|वॉट्सएप|व्हाट्सएप|वाट्सएप|व्हाट्स\s*ऐप|वॉट्स\s*ऐप""") to "whatsapp",
        Regex("""(?i)\binsta\s*gram\b|इंस्टाग्राम|इंस्टा\s*ग्राम""") to "instagram",
        Regex("""(?i)\bsnap\s*chat\b|स्नैपचैट|स्नैप\s*चैट""") to "snapchat",
        Regex("""(?i)\bface\s*book\b|फेसबुक|फेस\s*बुक""") to "facebook",
        Regex("""(?i)\btele\s*gram\b|टेलीग्राम|टेली\s*ग्राम""") to "telegram",
        Regex("""(?i)\bblue\s*tooth\b|ब्लूटूथ|ब्लू\s*टूथ""") to "bluetooth",
        Regex("""(?i)\bflash\s*light\b|फ्लैशलाइट|फ्लैश\s*लाइट""") to "flashlight",
        Regex("""(?i)\bwi[\s-]*fi\b|वाई[\s-]*फाई|वाईफाई""") to "wifi",
        Regex("""(?i)\bhot\s*spot\b|हॉटस्पॉट|हॉट\s*स्पॉट""") to "hotspot",
        Regex("""(?i)\bscreen\s*shot\b|स्क्रीनशॉट|स्क्रीन\s*शॉट""") to "screenshot",
        Regex("""(?i)\bdo\s+not\s+disturb\b""") to "dnd",
        Regex("""(?i)\b(?:lga|laga)\s*do\b""") to "laga do",
        Regex("""(?i)\b(?:c\s*r\s*a\s*z\s*y|k\s*r\s*e\s*j\s*i|k\s*r\s*e\s*z\s*y)\s*(?:x\s*y\s*z|e\s*x\s*e\s*l\s*z|x\s*l\s*g|x\s*y\s*j)\b|क्रे[\s\u200c]*जी\s*एक्स[^\n.!?]{0,10}जी|क्रेजी\s*एक्स\s*वाई\s*जेड|क्रेज़ी\s*एक्सवाईजेड""") to "crazy xyz"
    )

    private val DEVANAGARI_WORD_MAP: Map<String, String> = mapOf(
        "इंस्टा" to "insta",
        "टॉर्च" to "torch",
        "कैमरा" to "camera",
        "केमरा" to "camera",
        "क्रोम" to "chrome",
        "सेटिंग्स" to "settings",
        "सेटिंग" to "settings",
        "स्पॉटिफाई" to "spotify",
        "ट्विटर" to "twitter",
        "बैटरी" to "battery",
        "बैट्री" to "battery",
        "ब्राइटनेस" to "brightness",
        "रोशनी" to "brightness",
        "वॉल्यूम" to "volume",
        "आवाज़" to "volume",
        "आवाज" to "volume",
        "अलार्म" to "alarm",
        "अलारम" to "alarm",
        "टाइमर" to "timer",
        "टाइम" to "time",
        "समय" to "samay",
        "वीडियो" to "video",
        "विडियो" to "video",
        "गाना" to "gaana",
        "म्यूजिक" to "music",
        "सॉन्ग" to "song",
        "लेटेस्ट" to "latest",
        "लैटेस्ट" to "latest",
        "ताज़ा" to "taaza",
        "ताजा" to "taaza",
        "प्ले" to "play",
        "चलाओ" to "chalao",
        "चला" to "chala",
        "बजाओ" to "bajao",
        "खोलो" to "kholo",
        "खोल" to "khol",
        "भेजो" to "bhejo",
        "भेज" to "bhej",
        "करो" to "karo",
        "कर" to "kar",
        "करके" to "karke",
        "करदो" to "kardo",
        "देखो" to "dekho",
        "दिखाओ" to "dikhao",
        "बताओ" to "batao",
        "ऑन" to "on",
        "चालू" to "chalu",
        "जलाओ" to "jalao",
        "ऑफ" to "off",
        "बंद" to "band",
        "बुझाओ" to "bujhao",
        "कॉल" to "call",
        "फ़ोन" to "phone",
        "फोन" to "phone",
        "मैसेज" to "message",
        "मेसेज" to "message",
        "सर्च" to "search",
        "ढूंढो" to "dhoondo",
        "फॉलो" to "follow",
        "लाइक" to "like",
        "कमेंट" to "comment",
        "शेयर" to "share",
        "सेंड" to "send",
        "रील" to "reel",
        "रील्स" to "reels",
        "शॉर्ट्स" to "shorts",
        "स्टेटस" to "status",
        "स्क्रीन" to "screen",
        "नोटिफिकेशन" to "notification",
        "नोटिफिकेशंस" to "notifications",
        "ईयरबड्स" to "earbuds",
        "हेडसेट" to "headset",
        "असिस्टेंट" to "assistant",
        "मॉर्निंग" to "morning",
        "मौसम" to "mausam",
        "खबर" to "news",
        "समाचार" to "news",
        "न्यूज़" to "news",
        "रिमाइंडर" to "reminder",
        "कल" to "kal",
        "सुबह" to "subah",
        "शाम" to "shaam",
        "मिनट" to "minute",
        "सेकंड" to "second",
        "पे" to "pe",
        "पर" to "par",
        "में" to "mein",
        "को" to "ko",
        "का" to "ka",
        "की" to "ki",
        "के" to "ke",
        "और" to "aur",
        "फिर" to "phir",
        "दो" to "do",
        "एक" to "ek",
        "तीन" to "teen",
        "चार" to "char",
        "पांच" to "paanch",
        "पाँच" to "paanch",
        "छह" to "chhe",
        "सात" to "saat",
        "आठ" to "aath",
        "नौ" to "nau",
        "दस" to "das",
        "बजे" to "baje",
        "लगाओ" to "lagao"
    )

    private val DIRECT_ASCII_ALIASES: Map<String, String> = mapOf(
        "utube" to "youtube",
        "yotube" to "youtube",
        "yutube" to "youtube",
        "yutub" to "youtube",
        "ytube" to "youtube",
        "watsap" to "whatsapp",
        "watsapp" to "whatsapp",
        "whatsap" to "whatsapp",
        "whatspp" to "whatsapp",
        "whatapp" to "whatsapp",
        "wtsp" to "whatsapp",
        "whtsp" to "whatsapp",
        "instgram" to "instagram",
        "intsagram" to "instagram",
        "instagrm" to "instagram",
        "instagm" to "instagram",
        "blutooth" to "bluetooth",
        "blutoth" to "bluetooth",
        "blootooth" to "bluetooth",
        "bluethooth" to "bluetooth",
        "brihtness" to "brightness",
        "britness" to "brightness",
        "brightnes" to "brightness",
        "volum" to "volume",
        "volme" to "volume",
        "vollume" to "volume",
        "flashlite" to "flashlight",
        "flshlight" to "flashlight",
        "camra" to "camera",
        "cemra" to "camera",
        "cemera" to "camera",
        "mesage" to "message",
        "messege" to "message",
        "messag" to "message",
        "vdo" to "video",
        "vedio" to "video",
        "vedeo" to "video",
        "ple" to "play",
        "pley" to "play",
        "letest" to "latest",
        "latst" to "latest",
        "serch" to "search",
        "srch" to "search",
        "battry" to "battery",
        "bettery" to "battery",
        "alaram" to "alarm",
        "alram" to "alarm",
        "spotyfy" to "spotify",
        "snapcht" to "snapchat",
        "facebok" to "facebook",
        "facbook" to "facebook",
        "telegrame" to "telegram",
        "screnshot" to "screenshot",
        "screensht" to "screenshot",
        "mausm" to "mausam",
        "mosm" to "mausam",
        "wether" to "weather",
        "weathr" to "weather",
        "follw" to "follow",
        "follo" to "follow",
        "notificaton" to "notification",
        "alrm" to "alarm",
        "brihtnes" to "brightness",
        "britnes" to "brightness",
        "tarch" to "torch",
        "torc" to "torch",
        "intenet" to "internet",
        "intrnet" to "internet",
        "khlo" to "kholo",
        "chlao" to "chalao",
        "chla" to "chalao",
        "bje" to "baje",
        "lga" to "laga",
        "jla" to "jala",
        "krdo" to "kardo",
        "kro" to "karo",
        "btao" to "batao",
        "km" to "kam",
        "ful" to "full",
        "pr" to "par",
        "mseg" to "message",
        "mesg" to "message",
        "msj" to "message",
        "bhej" to "bhej",
        "bhjo" to "bhejo",
        "bnd" to "band",
        "bnad" to "band",
        "bnnd" to "band",
        "krd" to "kardo",
        "kdo" to "kardo",
        "krde" to "karde",
        "bujh" to "bujhao",
        "bjha" to "bujhao",
        "nyya" to "naya",
        "gnna" to "gaana",
        "gana" to "gaana",
        "ret" to "rate"
    )

    private val FUZZY_COMMAND_VOCAB: List<String> = listOf(
        "youtube", "whatsapp", "instagram", "snapchat", "facebook", "telegram", "spotify",
        "bluetooth", "brightness", "flashlight", "torch", "volume", "battery", "screenshot",
        "camera", "chrome", "settings", "hotspot", "assistant", "earbuds", "headset",
        "alarm", "timer", "reminder", "calendar", "weather", "search", "follow", "subscribe",
        "message", "notification", "youtube", "chalao", "kholo", "bhejo", "latest", "video",
        "record", "unlock"
    ).distinct()

    private val STOP_WORDS = setOf(
        "the", "this", "that", "with", "from", "your", "have", "what", "when", "where",
        "which", "their", "about", "there", "please", "hello", "good", "night", "today",
        "tomorrow", "yesterday", "right", "here", "make", "give", "take", "open", "play",
        "send", "call", "read", "show", "check", "turn", "start", "stop", "close", "like",
        "bhai", "dost", "yaar", "boss", "isha", "karo", "kardo", "karke", "mera", "meri",
        "mere", "apna", "apni", "apne", "kuch", "nahi", "haan", "achha", "thik", "abhi",
        "baad", "pehle", "kaun", "kaisa", "kaise", "kahan", "kitna", "kitni", "kitne",
        "wala", "wali", "wale", "liye", "saath", "bina", "rakho", "batao", "bolo",
        // Protect valid short words so fuzzy matching doesn't rewrite them into adjacent command words (e.g. "time" -> "timer", "touch" -> "torch")
        "time", "touch", "date", "news", "screen", "clock", "mail", "email", "file", "files",
        "note", "notes", "song", "songs", "maps", "apps", "phone", "mobile", "number",
        "status", "speed", "price", "gold", "silver", "space", "health", "samay", "tarikh", "tareekh"
    )

    private val SOUTH_INDIC_GLITCH_REGEX = Regex("""[\u0980-\u0D7F]+""")

    // Compact phonetic map for Telugu (0x0C00-0x0C7F) + shared Brahmic offsets to recover mis-scripted Hinglish
    private val TELUGU_CHAR_MAP: Map<Char, String> = mapOf(
        'అ' to "a", 'ఆ' to "aa", 'ఇ' to "i", 'ఈ' to "ee", 'ఉ' to "u", 'ఊ' to "oo", 'ఎ' to "e", 'ఏ' to "e", 'ఐ' to "ai", 'ఒ' to "o", 'ఓ' to "o", 'ఔ' to "au",
        'క' to "k", 'ఖ' to "kh", 'గ' to "g", 'ఘ' to "gh", 'చ' to "ch", 'ఛ' to "chh", 'జ' to "j", 'ఝ' to "jh",
        'ట' to "t", 'ఠ' to "th", 'డ' to "d", 'ఢ' to "dh", 'ణ' to "n", 'త' to "t", 'థ' to "th", 'ద' to "d", 'ధ' to "dh", 'న' to "n",
        'ప' to "p", 'ఫ' to "ph", 'బ' to "b", 'భ' to "bh", 'మ' to "m",
        'య' to "y", 'ర' to "r", 'ల' to "l", 'ళ' to "l", 'వ' to "v", 'శ' to "sh", 'ష' to "sh", 'స' to "s", 'హ' to "h",
        'ా' to "a", 'ి' to "i", 'ీ' to "i", 'ు' to "u", 'ూ' to "u", 'ె' to "e", 'ే' to "e", 'ై' to "ai", 'ొ' to "o", 'ో' to "o", 'ౌ' to "au",
        'ం' to "m", 'ః' to "h", '్' to ""
    )

    /**
     * Normalizes noisy / multi-script / misspelled text into clean ASCII command keywords
     * for [IshaToolRouter], [OfflineReflexEngine], and [LocalCommandPlanner].
     */
    fun normalizeForRouting(input: String): String {
        val raw = input.trim()
        if (raw.isEmpty()) return ""

        var text = transliterateStrayIndicScripts(raw)
        for ((pattern, replacement) in MULTI_PHRASE_REPLACEMENTS) {
            text = pattern.replace(text, " $replacement ")
        }

        val tokens = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        val normalizedTokens = tokens.map { token ->
            val clauseSep = when {
                token.endsWith(",") -> ","
                token.endsWith(";") -> ";"
                else -> ""
            }
            val trimmedPunct = token.trim(',', '.', '!', '?', '।', ';', ':', '"', '\'')
            if (trimmedPunct.isEmpty()) return@map token
            // Preserve URLs, @handles, hashtags, and pure numbers
            if (trimmedPunct.startsWith("http", ignoreCase = true) ||
                trimmedPunct.startsWith("@") ||
                trimmedPunct.startsWith("#") ||
                trimmedPunct.any { it.isDigit() }
            ) {
                return@map "$trimmedPunct$clauseSep"
            }

            DEVANAGARI_WORD_MAP[trimmedPunct]?.let { return@map "$it$clauseSep" }

            val lower = trimmedPunct.lowercase(Locale.ROOT)
            DIRECT_ASCII_ALIASES[lower]?.let { return@map "$it$clauseSep" }

            val mapped = if (lower.all { it in 'a'..'z' }) {
                fuzzyMatchCommandWord(lower) ?: lower
            } else {
                // Unknown Devanagari word: recover rough phonetic form if applicable
                val phonetic = transliterateDevanagariWord(trimmedPunct)
                if (phonetic.isNotBlank() && phonetic != trimmedPunct) {
                    DIRECT_ASCII_ALIASES[phonetic] ?: fuzzyMatchCommandWord(phonetic) ?: phonetic
                } else {
                    lower
                }
            }
            "$mapped$clauseSep"
        }
        return normalizedTokens.joinToString(" ").replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Performs safe, user-facing repair for display/LLM input when clear phonetic or wrong-script glitches appear.
     */
    fun repairSpeechTranscript(input: String, recentTopics: List<String> = emptyList()): String {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return ""

        var repaired = transliterateStrayIndicScripts(trimmed)
        repaired = repaired
            .replace(Regex("""(?i)\byou\s+tube\b"""), "YouTube")
            .replace(Regex("""(?i)\butube\b|\byotube\b|\byutube\b"""), "YouTube")
            .replace(Regex("""(?i)\bwatsap+\b|\bwhatsap\b|\bwhatspp\b|\bwtsp\b"""), "WhatsApp")
            .replace(Regex("""(?i)\bblutooth\b|\bblutoth\b|\bblootooth\b|\bblu\s+tuth\b"""), "Bluetooth")
            .replace(Regex("""(?i)\binstgram\b|\bintsagram\b|\binstagrm\b"""), "Instagram")
            .replace(Regex("""(?i)\bsnapcht\b"""), "Snapchat")
            .replace(Regex("""(?i)\bfacebok\b|\bfacbook\b"""), "Facebook")
            .replace(Regex("""(?i)\bspotfy\b|\bspotifi\b"""), "Spotify")
            .replace(Regex("""(?i)\bcamra\b|\bcemera\b"""), "camera")
            .replace(Regex("""(?i)\bbrihtness\b|\bbritness\b|\bbrighness\b|\bbrghtness\b"""), "brightness")
            .replace(Regex("""(?i)\bvolum\b|\bvolumn\b|\bvalume\b"""), "volume")
            .replace(Regex("""(?i)\bflashlite\b|\btoruch\b"""), "flashlight")
            .replace(Regex("""(?i)\bscrenshot\b|\bscreensht\b"""), "screenshot")
            .replace(Regex("""(?i)\bweathr\b|\bwether\b|\bwheather\b|\bwaether\b"""), "weather")
            .replace(Regex("""(?i)\bmausm\b|\bmosm\b"""), "mausam")
            .replace(Regex("""(?i)\btemprature\b|\btempratur\b"""), "temperature")
            .replace(Regex("""(?i)\blucknw\b|\bluknow\b|\bluckno\b"""), "Lucknow")
            .replace(Regex("""(?i)\bkanpr\b"""), "Kanpur")
            .replace(Regex("""(?i)\bdelh\b|\bdilli\b"""), "Delhi")
            .replace(Regex("""(?i)\bmumbay\b|\bbombay\b"""), "Mumbai")
            .replace(Regex("""(?i)\bnws\b|\bneuz\b|\bnewz\b"""), "news")
            .replace(Regex("""(?i)\bsamachr\b|\bkhabr\b"""), "khabar")
            .replace(Regex("""(?i)\bsrch\b|\bserch\b"""), "search")
            .replace(Regex("""(?i)\bsummrize\b|\bsumrize\b|\bsumry\b"""), "summarize")
            .replace(Regex("""(?i)\bbatery\b|\bbatry\b"""), "battery")
            .replace(Regex("""(?i)\bnotifcation\b|\bnotificaton\b"""), "notification")
            .replace(Regex("""(?i)\bcalender\b"""), "calendar")
            .replace(Regex("""(?i)\btimr\b|\btaimer\b"""), "timer")
            .replace(Regex("""(?i)\balrm\b|\balarmm\b"""), "alarm")
            .replace(Regex("""(?i)\bremndr\b|\bremider\b"""), "reminder")
            .replace(Regex("""(?i)\bmesage\b|\bmesg\b|\bmessge\b"""), "message")
            .replace(Regex("""(?i)\btmrw\b|\btomorow\b"""), "tomorrow")
            .replace(Regex("""(?i)\byestrday\b"""), "yesterday")
            .replace(Regex("""(?i)क्रे[\s\u200c]*जी\s*एक्स[\s\S]{0,10}जी"""), "Crazy XYZ")

        val topicJoined = recentTopics.joinToString(" ").lowercase(Locale.ROOT)
        if ((topicJoined.contains("youtube") || topicJoined.contains("video") || topicJoined.contains("crazy")) &&
            repaired.contains(Regex("""क्वेश्चन\s*एक्स\s*वाई\s*जेड|question\s*x\s*y\s*z""", RegexOption.IGNORE_CASE))
        ) {
            repaired = repaired.replace(
                Regex("""क्वेश्चन\s*एक्स\s*वाई\s*जेड(?:\s*का)?|question\s*x\s*y\s*z""", RegexOption.IGNORE_CASE),
                "Crazy XYZ ka"
            )
        }

        // Clean stray South-Indic post-transliteration word "ple" -> "play" when preceded/followed by action verbs
        repaired = repaired.replace(Regex("""(?i)\bkaro\s+ple\s+ke\b"""), "karo play")
            .replace(Regex("""(?i)\bple\s+(karo|kardo|kr)\b"""), "play $1")
            .replace(Regex("""(?i)\b(karo|chalo)\s+ple\b"""), "$1 play")

        return repaired.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Picks the strongest candidate from SpeechRecognizer N-best results using normalized intent coverage.
     */
    fun selectBestRecognitionCandidate(candidates: List<String>, recentTopics: List<String> = emptyList()): String {
        val cleaned = candidates.map { it.trim() }.filter { it.isNotBlank() }
        if (cleaned.isEmpty()) return ""
        if (cleaned.size == 1) return repairSpeechTranscript(cleaned.first(), recentTopics)

        val best = cleaned.maxByOrNull { candidate ->
            val norm = normalizeForRouting(candidate)
            val normTokens = norm.split(Regex("\\s+"))
            val cmdHits = normTokens.count { it in FUZZY_COMMAND_VOCAB || it in setOf("call", "open", "play", "send", "on", "off") }
            val hasGlitchScript = SOUTH_INDIC_GLITCH_REGEX.containsMatchIn(candidate)
            val repairedBonus = if (repairSpeechTranscript(candidate, recentTopics).lowercase(Locale.ROOT)
                    .containsAnyOf("youtube", "whatsapp", "instagram", "bluetooth", "crazy xyz")
            ) 3 else 0
            (cmdHits * 4) + repairedBonus - (if (hasGlitchScript) 5 else 0)
        } ?: cleaned.first()

        return repairSpeechTranscript(best, recentTopics)
    }

    internal fun transliterateStrayIndicScripts(text: String): String {
        if (!SOUTH_INDIC_GLITCH_REGEX.containsMatchIn(text)) return text
        val out = StringBuilder(text.length + 8)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val mapped = TELUGU_CHAR_MAP[ch]
            if (mapped != null) {
                out.append(mapped)
                // Add inherent 'a' after Telugu consonant unless followed by vowel sign, virama, or whitespace/end
                val isConsonant = ch in 'క'..'హ'
                if (isConsonant) {
                    val next = text.getOrNull(i + 1)
                    val nextSuppressesInherent = next == null || next.isWhitespace() ||
                        next in 'ా'..'ౌ' || next == '్' || next == 'ం' || next == 'ః'
                    if (!nextSuppressesInherent) {
                        out.append('a')
                    }
                }
            } else {
                out.append(ch)
            }
            i++
        }
        return out.toString()
    }

    private fun transliterateDevanagariWord(word: String): String {
        val map = mapOf(
            'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee", 'उ' to "u", 'ऊ' to "oo",
            'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au",
            'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh",
            'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n", 'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
            'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
            'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v", 'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h",
            'ा' to "a", 'ि' to "i", 'ी' to "i", 'ु' to "u", 'ू' to "u", 'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au",
            'ं' to "n", 'ँ' to "n", '्' to "", '़' to ""
        )
        var hasDevanagari = false
        val sb = StringBuilder()
        for (idx in word.indices) {
            val ch = word[idx]
            if (ch in '\u0900'..'\u097F') hasDevanagari = true
            val mapped = map[ch]
            if (mapped != null) {
                sb.append(mapped)
                if (ch in 'क'..'ह') {
                    val next = word.getOrNull(idx + 1)
                    val suppresses = next == null || next in 'ा'..'ौ' || next == '्' || next == 'ं' || next == 'ँ' || next == '़'
                    if (!suppresses) sb.append('a')
                }
            } else if (ch in 'a'..'z' || ch in 'A'..'Z') {
                sb.append(ch.lowercaseChar())
            }
        }
        return if (hasDevanagari) sb.toString() else word.lowercase(Locale.ROOT)
    }

    private fun fuzzyMatchCommandWord(token: String): String? {
        if (token.length < 4 || token in STOP_WORDS || token in FUZZY_COMMAND_VOCAB) return null
        val maxDist = if (token.length >= 7) 2 else 1
        var bestWord: String? = null
        var bestDist = Int.MAX_VALUE
        for (candidate in FUZZY_COMMAND_VOCAB) {
            if (kotlin.math.abs(candidate.length - token.length) > maxDist) continue
            if (candidate.first() != token.first()) continue
            val dist = damerauLevenshtein(token, candidate)
            if (dist <= maxDist && dist < bestDist) {
                bestDist = dist
                bestWord = candidate
            }
        }
        return bestWord
    }

    private fun damerauLevenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in 0..m) dp[i][0] = i
        for (j in 0..n) dp[0][j] = j
        for (i in 1..m) {
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var d = minOf(dp[i - 1][j] + 1, dp[i][j - 1] + 1, dp[i - 1][j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    d = minOf(d, dp[i - 2][j - 2] + cost)
                }
                dp[i][j] = d
            }
        }
        return dp[m][n]
    }

    private fun String.containsAnyOf(vararg needles: String): Boolean = needles.any { this.contains(it) }
}
