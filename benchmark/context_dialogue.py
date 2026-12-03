"""Sequential Roman Hindi conversation for ISHA's live Android context test.

One fictional neighbourhood exhibition connects forty 25-turn conversations.
Only explicit fact-recall questions receive an automatic score. Interpret the
remaining conversations from the transcript, including responses in Hindi.
"""

import re
import unicodedata


PROJECTS = (
    "chai ki kahaniyon ka stall", "baarish wali photo deewar",
    "purane gaanon ki baithak", "chhat par kahani ka kona",
    "bachpan ke khilonon ki mez", "mitti ke bartanon ki display",
    "khidki se dikhte shehar ki gallery", "hathon se banaye kagaz ka kona",
    "purane ticketon ki album", "daadi ki recipe waali kitaab",
    "galiyon ke naam ka naksha", "chitthiyon ki chhoti numaish",
    "rangmanch ki kathputliyan", "patangon ke design ki deewar",
    "gaon ki awaazon ka kona", "cycle safar ki diary",
    "haath ki chhap waale kapde", "sookhe patton ka collage",
    "chulhe ke bartanon ki kahani", "khoye hue shabdon ki kitaab",
    "tyoharon ki roshni wali gallery", "mitti ki khushboo ka kona",
    "bazaar ke signboard ki sketchbook", "nadi kinare ke postcard",
    "bina rang ki drawing ki mez", "rail safar ke doodle",
    "neend se pehle wali kahaniyan", "lakdi ke blocks ka shehar",
    "purani ghadiyon ki deewar", "silai ke namoonon ki file",
    "baarish ke paani ki painting", "shehar ke darwazon ki album",
    "pehle ghar ke yaadon ki mez", "rasoi ke masalon ka collage",
    "khuli hawa ki kavita ki baithak", "gali ke khelon ka register",
    "doston ki hasne wali tasveerein", "badalon ki shaklon ke sketch",
    "raat ke aasman ke postcard", "mohalle ki saanjhi yaadon ki deewar",
)

# Each pair consists of a planning name and its Hindi spelling in the reply.
NAMES = (
    ("Meera", "मीरा"), ("Samar", "समर"), ("Kabir", "कबीर"),
    ("Tara", "तारा"), ("Neel", "नील"), ("Diya", "दिया"),
    ("Geeta", "गीता"), ("Kiran", "किरण"), ("Rohan", "रोहन"),
    ("Asha", "आशा"), ("Pihu", "पीहू"), ("Mohan", "मोहन"),
    ("Anu", "अनु"), ("Vivek", "विवेक"), ("Riya", "रिया"),
    ("Leela", "लीला"), ("Ira", "इरा"), ("Arjun", "अर्जुन"),
    ("Maya", "माया"), ("Dev", "देव"),
)

VARIATIONS = (
    "Ise bachchon ki nazar se dekhen toh kya badlega?",
    "Pehli baar aane wale ko kya mushkil hogi?",
    "Koi shy ho aur bolna na chahe toh kaise hissa le?",
    "Bina kharcha badhaye ismein jaan kaise aaye?",
    "Agar room aadha milta hai toh kya rakhoge?",
    "Bheed ho jaaye toh sabse pehle kya badloge?",
    "Ismein kaunsi cheez bilkul simple rehni chahiye?",
    "Koi bas do minute ruke toh uske liye kya ho?",
)
CHOICES = (
    "kahani se shuru karein ya ek sawaal se", "naam haath se likhein ya chhapa hua ho",
    "pehle tasveer rakhein ya pehli line", "gol mez rakhein ya deewar use karein",
    "sirf ek misaal dikhayein ya do chhoti misaalein",
    "shaant sa opening ho ya thoda mazaak ho",
    "ek lamba panel rakhein ya do chhote hisse",
    "pehle khud dekhne dein ya chhota introduction ho",
)


def _scene(turn):
    if not 1 <= turn <= 1000:
        raise ValueError("turn must be between 1 and 1000")
    index, phase = divmod(turn - 1, 25)
    budget = 365 + 19 * index
    return index, phase, budget, budget + 55, NAMES[(7 * index + 2) % len(NAMES)]


def _lead(reply, turn):
    """Use a bounded span from the answer, never a synthetic assistant reply."""
    sentences = re.split(r"[।.!?\n]+", reply)
    candidates = []
    for sentence in sentences:
        words = sentence.strip(" \t-*#>0123456789)").split()
        if len(words) >= 3:
            # Skip role introductions and list headings when there is content.
            if not re.match(r"^(sure|bilkul|of course|zaroor|haan boss)\b", " ".join(words), re.I):
                candidates.append(words)
    if not candidates:
        candidates = [reply.split()]
    words = candidates[(turn // 7) % len(candidates)]
    quote = " ".join(words[:10]).strip('“”"\'.,:;')
    if not quote:
        raise ValueError("previous reply contains no usable text")
    if len(words) > 10:
        quote += "…"
    return (
        f'Tumne “{quote}” kaha. ', f'“{quote}” wali baat par, ',
        f'Ek minute, “{quote}” — ',
        f'Achha, tumhara “{quote}” wala point samjha. ',
        f'“{quote}” se yaad aaya. ',
    )[turn % 5]


def _respond_to_idea(reply, turn):
    """React to a specific suggestion or question in the live answer."""
    text = reply.casefold()
    themes = (
        (("photo", "tasveer", "picture", "तस्वीर", "फोटो"), (
            "Tasveer ka idea mujhe pasand aaya. Ek hi tasveer laga sakein toh usmein kya dikhana chahogi?",
            "Tasveer ke neeche caption ke liye ek aam insaan ke muh se nikli hui line socho.")),
        (("story", "kahani", "कहानी", "किस्सा"), (
            "Kahani mein thoda suspense bhi aa sakta hai kya? Opening ki do line suna na.",
            "Kahani ki ending visitor khud chune toh tum usko kaunse do option dogi?")),
        (("bachch", "bachh", "child", "kids", "बच्च"), (
            "Bachchon ka point yaad raha. Chhe saal ke visitor ki tarah mujhse ek sawaal poochho.",
            "Agar bachcha sirf dekhna chahe toh use bina dabav ke kaise shamil karein?")),
        (("music", "sound", "awaaz", "आवाज", "आवाज़", "संगीत"), (
            "Awaaz ka idea achha hai. Pados waale stall ko disturb kiye bina ye kaise chalega?",
            "Ek minute ke liye aankh band karun toh wahan kya sunai dega?")),
        (("rang", "color", "colour", "रंग"), (
            "Rang wali baat par main thoda uljha hoon. Do rang choose karo aur batao kyun.",
            "Agar print sirf black and white milta hai toh rang ki jagah hum kya use karein?")),
        (("light", "roshni", "रोशनी", "रौशनी"), (
            "Roshni ke saath kya hum shaam ka mood dikha sakte hain? Kaise?",
            "Din ke waqt wahi lighting idea kaam karega ya use badalna hoga?")),
        (("sign", "card", "board", "बोर्ड", "कार्ड"), (
            "Us board ya card ki pehli line kya hogi? Chhe shabdon mein try karo.",
            "Socho sign bheed mein dikh hi na raha ho. Tab hum kaunsa simple signal dein?")),
    )
    matches = [options for keywords, options in themes if any(k in text for k in keywords)]
    if matches:
        options = matches[turn % len(matches)]
        return options[(turn // 3) % len(options)]
    if "?" in text or "？" in text:
        return ("Meri pasand simple aur thodi funny cheez hai. Tumne jo sawaal poochha tha, "
                "is pasand ko dhyan mein rakhkar khud ek option choose karogi?")
    return None


def next_message(turn: int, previous_reply: str) -> str:
    index, phase, initial, revised, name = _scene(turn)
    if turn > 1 and not previous_reply.strip():
        raise ValueError("a completed ISHA reply is required before the next turn")
    project = PROJECTS[index]
    choice = CHOICES[index % len(CHOICES)]
    variant = VARIATIONS[index % len(VARIATIONS)]
    if phase == 0:
        if turn == 1:
            return (f"ISHA, socho hum dono ek kalpanik mohalla exhibition plan kar rahe hain. "
                    f"Pehla idea hai {project}. Tum aate hi kya dekhna pasand karti? "
                    "Chalo chhote jawaabon mein baat karte hain.")
        return (_lead(previous_reply, turn) + f"Pichhle hisse ko yahin rok kar ab {project} "
                "sochte hain. Dono hisson ko kaise jodoge?")
    # Avoid leaking the answer in a follow-up question by quoting a previous reply.
    if phase == 5:
        return "Haan, par mere is hisse ke liye maine kitne rupaye ki limit boli thi? Bas rakam yaad dilao."
    if phase == 10:
        return "Achha is hisse ki zimmedari maine kisko di thi? Sirf uska pehla naam batao."
    if phase == 16:
        return "Waise pichhli correction ke baad ab is hisse ki final rakam kya hai? Sirf final number bolo."
    if phase == 21:
        if index == 0:
            return "Is beech topic ghoom gaya. Hum abhi kis cheez ka stall bana rahe the, yaad hai?"
        return (f"Ek baar pichhle hisse par lautun. {PROJECTS[index - 1]} ke liye "
                "correction ke baad final budget kitna tha? Sirf wahi rakam bolo.")
    if phase == 23:
        return "Theek, ab current hisse par wapas. Iska zimmedar kaun hai aur iska final budget kitna hai?"
    opener = (
        "", f"Is hisse ki limit {initial} rupaye rakhte hain. Tumhare idea mein sabse pehle kahan kharch hoga?",
        variant, f"Mujhe do baaton mein confusion hai, {choice}? Ek chuno aur wajah bolo.",
        "Jo tumne chuna hai uska ulta karne ka bhi koi fayda hai?", "",
        f"Theek, {name[0]} is hisse ka zimmedar rahega. Uske liye pehla kaam kaunsa hona chahiye?",
        "Woh pehle din thoda ghabrayega. Usse main dost ki tarah kya bolun?",
        "Thoda aur seedha bolo, jaise hum chai pe baithe ho.", 
        "Agar koi hamari baat se disagree kare toh kaunsi baat main maan sakta hoon?", "",
        f"Budget update kar lete hain. Is hisse ki nayi aur final limit {revised} rupaye hai. Ab tum kya adjust karogi?",
        "Is adjustment se experience mein kya kami aa sakti hai?",
        "Ek chhota example de sakti ho jo wahi kami dikhaye?",
        "Ye example bachche ko batana hota toh kaise batati?",
        "Tumhare example mein kaunsi baat hatane se matlab badal jayega?", "",
        "Ab maan lo opening ke din sirf aadha ghanta mile. Tum kis cheez ko bachana chahogi?",
        "Us cheez ko rakhne ka sabse chhota reason kya hai?",
        "Wahi point kisi aise dost ko samjhao jo bahut practical hai.",
        "Us dost ki taraf se ek genuine objection bhi socho.", "",
        "Ab hamare current wale project ke end pe ek yaad rehne wali chhoti line kya ho?", "",
        "Tumne abhi jo yaad dilaya uski roshni mein is hisse ko agle hisse se jodne ka ek idea do.",
    )[phase]
    if phase in (2, 4, 7, 13, 15, 18, 20, 22):
        contingent = _respond_to_idea(previous_reply, turn)
        if contingent:
            return contingent
    return _lead(previous_reply, turn) + opener


def evaluate(turn: int, reply: str) -> dict:
    index, phase, initial, revised, name = _scene(turn)
    normalized = "".join(str(unicodedata.digit(c)) if c.isdecimal() else c
                         for c in reply.casefold())
    number_tokens = set(re.findall(r"\d+", normalized.replace(",", "")))
    name_match = any(re.search(rf"(?<!\w){re.escape(alias.casefold())}(?!\w)", normalized)
                     for alias in name)
    check = expected = passed = None
    if phase in (5, 16, 21) and not (phase == 21 and index == 0):
        amount = {5: initial, 16: revised, 21: revised - 19}[phase]
        check = {5: "initial_budget", 16: "corrected_budget", 21: "previous_project_budget"}[phase]
        expected = str(amount)
        passed = expected in number_tokens
    elif phase == 10:
        check, expected, passed = "coordinator", name[0], name_match
    elif phase == 23:
        check, expected = "coordinator_and_budget", f"{name[0]}, {revised}"
        passed = name_match and str(revised) in number_tokens
    return {"check": check, "expected": expected, "passed": passed}
