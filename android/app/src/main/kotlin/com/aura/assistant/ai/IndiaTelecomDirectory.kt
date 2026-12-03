package com.aura.assistant.ai

/**
 * Offline Indian Department of Telecommunications (DoT) numbering plan & STD lookup.
 *
 * Identifies originally allotted telecom company and registered telecom circle/state
 * for +91 mobile numbers, 0-prefixed STD landlines, TRAI 140/160 DLT telemarketer ranges,
 * and 1800/1860 toll-free helplines in <1ms without network calls.
 *
 * Note: Because Mobile Number Portability (MNP) allows switching operators while retaining
 * the same number, mobile series lookups reflect the original DoT allocation unless a live
 * HLR/directory lookup verifies the current ported operator.
 */
object IndiaTelecomDirectory {

    data class TelecomPrefixInfo(
        val allottedOperator: String?,
        val registeredCircle: String?,
        val numberType: String,
        val isTelemarketer: Boolean = false,
        val isTollFree: Boolean = false,
        val isMnpCaveated: Boolean = true
    )

    private data class SeriesRule(
        val operator: String,
        val circle: String
    )

    // Well-established Indian DoT 4-digit MSC allocation prefixes (primarily historic & major
    // nationwide series). Prefix alone identifies original operator & registration circle.
    private val fourDigitSeries: Map<String, SeriesRule> = mapOf(
        // ── Delhi NCR ───────────────────────────────────────────────────────────
        "9810" to SeriesRule("Airtel", "Delhi NCR"),
        "9811" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9818" to SeriesRule("Airtel", "Delhi NCR"),
        "9868" to SeriesRule("MTNL", "Delhi NCR"),
        "9871" to SeriesRule("Airtel", "Delhi NCR"),
        "9873" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9891" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9899" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9910" to SeriesRule("Airtel", "Delhi NCR"),
        "9911" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9953" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9958" to SeriesRule("Airtel", "Delhi NCR"),
        "9968" to SeriesRule("MTNL", "Delhi NCR"),
        "9971" to SeriesRule("Airtel", "Delhi NCR"),
        "9990" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9999" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9711" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9716" to SeriesRule("Airtel", "Delhi NCR"),
        "9717" to SeriesRule("Airtel", "Delhi NCR"),
        "9718" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9650" to SeriesRule("Airtel", "Delhi NCR"),
        "9654" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9560" to SeriesRule("Airtel", "Delhi NCR"),
        "9582" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "9599" to SeriesRule("Airtel", "Delhi NCR"),
        "9310" to SeriesRule("Reliance Jio / RCom", "Delhi NCR"),
        "9311" to SeriesRule("Reliance Jio / RCom", "Delhi NCR"),
        "9312" to SeriesRule("Reliance Jio / RCom", "Delhi NCR"),
        "9313" to SeriesRule("Reliance Jio / RCom", "Delhi NCR"),
        "9350" to SeriesRule("Reliance Jio / RCom", "Delhi NCR"),
        "8800" to SeriesRule("Airtel", "Delhi NCR"),
        "8826" to SeriesRule("Airtel", "Delhi NCR"),
        "8527" to SeriesRule("Airtel", "Delhi NCR"),
        "8130" to SeriesRule("Airtel", "Delhi NCR"),
        "7838" to SeriesRule("Vi (Vodafone Idea)", "Delhi NCR"),
        "7042" to SeriesRule("Airtel", "Delhi NCR"),
        "7011" to SeriesRule("Reliance Jio", "Delhi NCR"),

        // ── Mumbai ──────────────────────────────────────────────────────────────
        "9819" to SeriesRule("Vi (Vodafone Idea)", "Mumbai"),
        "9820" to SeriesRule("Vi (Vodafone Idea)", "Mumbai"),
        "9821" to SeriesRule("Vi (Vodafone Idea)", "Mumbai"),
        "9833" to SeriesRule("Vi (Vodafone Idea)", "Mumbai"),
        "9867" to SeriesRule("Airtel", "Mumbai"),
        "9869" to SeriesRule("MTNL", "Mumbai"),
        "9892" to SeriesRule("Airtel", "Mumbai"),
        "9920" to SeriesRule("Vi (Vodafone Idea)", "Mumbai"),
        "9930" to SeriesRule("Vi (Vodafone Idea)", "Mumbai"),
        "9967" to SeriesRule("Airtel", "Mumbai"),
        "9969" to SeriesRule("MTNL", "Mumbai"),
        "9987" to SeriesRule("Airtel", "Mumbai"),
        "9769" to SeriesRule("Vi (Vodafone Idea)", "Mumbai"),
        "9619" to SeriesRule("Vi (Vodafone Idea)", "Mumbai"),
        "9320" to SeriesRule("Reliance Jio / RCom", "Mumbai"),
        "9321" to SeriesRule("Reliance Jio / RCom", "Mumbai"),
        "9322" to SeriesRule("Reliance Jio / RCom", "Mumbai"),
        "9323" to SeriesRule("Reliance Jio / RCom", "Mumbai"),
        "9324" to SeriesRule("Reliance Jio / RCom", "Mumbai"),
        "9004" to SeriesRule("Airtel", "Mumbai"),
        "8879" to SeriesRule("Vi (Vodafone Idea)", "Mumbai"),
        "7738" to SeriesRule("Reliance Jio", "Mumbai"),
        "7021" to SeriesRule("Reliance Jio", "Mumbai"),
        "7045" to SeriesRule("Reliance Jio", "Mumbai"),

        // ── Uttar Pradesh (East) ────────────────────────────────────────────────
        "9838" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9839" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9889" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9918" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9919" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9935" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "9936" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9956" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9984" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9721" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9792" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9793" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9794" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9795" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9616" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9621" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9628" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9648" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9651" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9670" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9695" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9696" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "9506" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9519" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9532" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "9554" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9559" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9565" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9580" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "9598" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9415" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "9450" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "9451" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "9452" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "9453" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "9454" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "9455" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "9305" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "9335" to SeriesRule("Reliance Jio / RCom", "Uttar Pradesh (East)"),
        "9336" to SeriesRule("Reliance Jio / RCom", "Uttar Pradesh (East)"),
        "9369" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "9235" to SeriesRule("Airtel (Tata DoCoMo)", "Uttar Pradesh (East)"),
        "9236" to SeriesRule("Airtel (Tata DoCoMo)", "Uttar Pradesh (East)"),
        "9125" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "9140" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "9161" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (East)"),
        "9198" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9005" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "9026" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "9044" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "8953" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "8957" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "8840" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "8853" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "8765" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "8707" to SeriesRule("Airtel (Telenor)", "Uttar Pradesh (East)"),
        "8604" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "8574" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "8400" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "8318" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "8115" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "8081" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "8090" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "8004" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "8005" to SeriesRule("BSNL", "Uttar Pradesh (East)"),
        "7905" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "7800" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "7755" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "7651" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "7376" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "7275" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "7007" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "6386" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "6390" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "6391" to SeriesRule("Airtel", "Uttar Pradesh (East)"),
        "6392" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "6393" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),
        "6394" to SeriesRule("Reliance Jio", "Uttar Pradesh (East)"),

        // ── Uttar Pradesh (West) & Uttarakhand ──────────────────────────────────
        "9837" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (West & Uttarakhand)"),
        "9897" to SeriesRule("Airtel", "Uttar Pradesh (West & Uttarakhand)"),
        "9917" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (West & Uttarakhand)"),
        "9927" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (West & Uttarakhand)"),
        "9997" to SeriesRule("Airtel", "Uttar Pradesh (West & Uttarakhand)"),
        "9719" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (West & Uttarakhand)"),
        "9756" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (West & Uttarakhand)"),
        "9758" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (West & Uttarakhand)"),
        "9759" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (West & Uttarakhand)"),
        "9760" to SeriesRule("Airtel", "Uttar Pradesh (West & Uttarakhand)"),
        "9761" to SeriesRule("Vi (Vodafone Idea)", "Uttar Pradesh (West & Uttarakhand)"),
        "9410" to SeriesRule("BSNL", "Uttar Pradesh (West & Uttarakhand)"),
        "9411" to SeriesRule("BSNL", "Uttar Pradesh (West & Uttarakhand)"),
        "9412" to SeriesRule("BSNL", "Uttar Pradesh (West & Uttarakhand)"),
        "9456" to SeriesRule("BSNL", "Uttar Pradesh (West & Uttarakhand)"),
        "9457" to SeriesRule("BSNL", "Uttar Pradesh (West & Uttarakhand)"),
        "9458" to SeriesRule("BSNL", "Uttar Pradesh (West & Uttarakhand)"),
        "9012" to SeriesRule("Airtel", "Uttar Pradesh (West & Uttarakhand)"),
        "8979" to SeriesRule("Airtel", "Uttar Pradesh (West & Uttarakhand)"),
        "8171" to SeriesRule("Airtel", "Uttar Pradesh (West & Uttarakhand)"),
        "7500" to SeriesRule("Airtel", "Uttar Pradesh (West & Uttarakhand)"),
        "7017" to SeriesRule("Reliance Jio", "Uttar Pradesh (West & Uttarakhand)"),

        // ── Maharashtra & Goa ───────────────────────────────────────────────────
        "9822" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "9823" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "9850" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "9860" to SeriesRule("Airtel", "Maharashtra & Goa"),
        "9881" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "9890" to SeriesRule("Airtel", "Maharashtra & Goa"),
        "9921" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "9922" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "9923" to SeriesRule("Airtel", "Maharashtra & Goa"),
        "9960" to SeriesRule("Airtel", "Maharashtra & Goa"),
        "9970" to SeriesRule("Airtel", "Maharashtra & Goa"),
        "9975" to SeriesRule("Airtel", "Maharashtra & Goa"),
        "9763" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "9765" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "9766" to SeriesRule("Airtel", "Maharashtra & Goa"),
        "9420" to SeriesRule("BSNL", "Maharashtra & Goa"),
        "9421" to SeriesRule("BSNL", "Maharashtra & Goa"),
        "9422" to SeriesRule("BSNL", "Maharashtra & Goa"),
        "9423" to SeriesRule("BSNL", "Maharashtra & Goa"),
        "9011" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "9049" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "8888" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "7798" to SeriesRule("Vi (Vodafone Idea)", "Maharashtra & Goa"),
        "7020" to SeriesRule("Reliance Jio", "Maharashtra & Goa"),
        "7030" to SeriesRule("Reliance Jio", "Maharashtra & Goa"),

        // ── Karnataka ───────────────────────────────────────────────────────────
        "9844" to SeriesRule("Vi (Vodafone Idea)", "Karnataka"),
        "9845" to SeriesRule("Airtel", "Karnataka"),
        "9880" to SeriesRule("Airtel", "Karnataka"),
        "9886" to SeriesRule("Vi (Vodafone Idea)", "Karnataka"),
        "9900" to SeriesRule("Airtel", "Karnataka"),
        "9901" to SeriesRule("Airtel", "Karnataka"),
        "9902" to SeriesRule("Airtel", "Karnataka"),
        "9945" to SeriesRule("Airtel", "Karnataka"),
        "9972" to SeriesRule("Airtel", "Karnataka"),
        "9980" to SeriesRule("Airtel", "Karnataka"),
        "9986" to SeriesRule("Vi (Vodafone Idea)", "Karnataka"),
        "9740" to SeriesRule("Airtel", "Karnataka"),
        "9741" to SeriesRule("Airtel", "Karnataka"),
        "9448" to SeriesRule("BSNL", "Karnataka"),
        "9449" to SeriesRule("BSNL", "Karnataka"),
        "9480" to SeriesRule("BSNL", "Karnataka"),
        "9481" to SeriesRule("BSNL", "Karnataka"),
        "9611" to SeriesRule("Airtel", "Karnataka"),
        "8971" to SeriesRule("Airtel", "Karnataka"),
        "7019" to SeriesRule("Reliance Jio", "Karnataka"),
        "7022" to SeriesRule("Airtel", "Karnataka"),

        // ── Gujarat ─────────────────────────────────────────────────────────────
        "9824" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9825" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9879" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9898" to SeriesRule("Airtel", "Gujarat"),
        "9909" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9924" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9925" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9974" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9978" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9979" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9426" to SeriesRule("BSNL", "Gujarat"),
        "9427" to SeriesRule("BSNL", "Gujarat"),
        "9428" to SeriesRule("BSNL", "Gujarat"),
        "9429" to SeriesRule("BSNL", "Gujarat"),
        "9725" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9727" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9687" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "9099" to SeriesRule("Vi (Vodafone Idea)", "Gujarat"),
        "7043" to SeriesRule("Reliance Jio", "Gujarat"),

        // ── Rajasthan ───────────────────────────────────────────────────────────
        "9828" to SeriesRule("Vi (Vodafone Idea)", "Rajasthan"),
        "9829" to SeriesRule("Airtel", "Rajasthan"),
        "9887" to SeriesRule("Vi (Vodafone Idea)", "Rajasthan"),
        "9928" to SeriesRule("Airtel", "Rajasthan"),
        "9929" to SeriesRule("Airtel", "Rajasthan"),
        "9950" to SeriesRule("Airtel", "Rajasthan"),
        "9982" to SeriesRule("Vi (Vodafone Idea)", "Rajasthan"),
        "9983" to SeriesRule("Vi (Vodafone Idea)", "Rajasthan"),
        "9413" to SeriesRule("BSNL", "Rajasthan"),
        "9414" to SeriesRule("BSNL", "Rajasthan"),
        "9460" to SeriesRule("BSNL", "Rajasthan"),
        "9461" to SeriesRule("BSNL", "Rajasthan"),
        "9462" to SeriesRule("BSNL", "Rajasthan"),
        "9799" to SeriesRule("Airtel", "Rajasthan"),
        "7014" to SeriesRule("Reliance Jio", "Rajasthan"),

        // ── Bihar & Jharkhand ───────────────────────────────────────────────────
        "9835" to SeriesRule("Airtel", "Bihar & Jharkhand"),
        "9931" to SeriesRule("Airtel", "Bihar & Jharkhand"),
        "9934" to SeriesRule("Airtel", "Bihar & Jharkhand"),
        "9939" to SeriesRule("Airtel", "Bihar & Jharkhand"),
        "9955" to SeriesRule("Airtel", "Bihar & Jharkhand"),
        "9973" to SeriesRule("Airtel", "Bihar & Jharkhand"),
        "9430" to SeriesRule("BSNL", "Bihar & Jharkhand"),
        "9431" to SeriesRule("BSNL", "Bihar & Jharkhand"),
        "9470" to SeriesRule("BSNL", "Bihar & Jharkhand"),
        "9471" to SeriesRule("BSNL", "Bihar & Jharkhand"),
        "9771" to SeriesRule("Airtel", "Bihar & Jharkhand"),
        "9570" to SeriesRule("Airtel", "Bihar & Jharkhand"),
        "7004" to SeriesRule("Reliance Jio", "Bihar & Jharkhand"),
        "6200" to SeriesRule("Reliance Jio", "Bihar & Jharkhand"),

        // ── Madhya Pradesh & Chhattisgarh ───────────────────────────────────────
        "9826" to SeriesRule("Vi (Vodafone Idea)", "Madhya Pradesh & Chhattisgarh"),
        "9827" to SeriesRule("Reliance Jio / RCom", "Madhya Pradesh & Chhattisgarh"),
        "9893" to SeriesRule("Airtel", "Madhya Pradesh & Chhattisgarh"),
        "9926" to SeriesRule("Vi (Vodafone Idea)", "Madhya Pradesh & Chhattisgarh"),
        "9977" to SeriesRule("Vi (Vodafone Idea)", "Madhya Pradesh & Chhattisgarh"),
        "9981" to SeriesRule("Airtel", "Madhya Pradesh & Chhattisgarh"),
        "9993" to SeriesRule("Airtel", "Madhya Pradesh & Chhattisgarh"),
        "9424" to SeriesRule("BSNL", "Madhya Pradesh & Chhattisgarh"),
        "9425" to SeriesRule("BSNL", "Madhya Pradesh & Chhattisgarh"),
        "9752" to SeriesRule("Airtel", "Madhya Pradesh & Chhattisgarh"),
        "9755" to SeriesRule("Airtel", "Madhya Pradesh & Chhattisgarh"),
        "7000" to SeriesRule("Reliance Jio", "Madhya Pradesh & Chhattisgarh"),

        // ── Kolkata & West Bengal ───────────────────────────────────────────────
        "9830" to SeriesRule("Vi (Vodafone Idea)", "Kolkata"),
        "9831" to SeriesRule("Airtel", "Kolkata"),
        "9832" to SeriesRule("Reliance Jio / RCom", "West Bengal"),
        "9836" to SeriesRule("Vi (Vodafone Idea)", "Kolkata"),
        "9903" to SeriesRule("Airtel", "Kolkata"),
        "9932" to SeriesRule("Airtel", "West Bengal"),
        "9933" to SeriesRule("Airtel", "West Bengal"),
        "9432" to SeriesRule("BSNL", "Kolkata"),
        "9433" to SeriesRule("BSNL", "Kolkata"),
        "9434" to SeriesRule("BSNL", "West Bengal"),
        "9474" to SeriesRule("BSNL", "West Bengal"),
        "9748" to SeriesRule("Airtel", "Kolkata"),
        "7003" to SeriesRule("Reliance Jio", "Kolkata"),

        // ── Punjab & Haryana & HP & J&K ─────────────────────────────────────────
        "9814" to SeriesRule("Vi (Vodafone Idea)", "Punjab"),
        "9815" to SeriesRule("Airtel", "Punjab"),
        "9872" to SeriesRule("Airtel", "Punjab"),
        "9876" to SeriesRule("Airtel", "Punjab"),
        "9878" to SeriesRule("Airtel", "Punjab"),
        "9417" to SeriesRule("BSNL", "Punjab"),
        "9463" to SeriesRule("BSNL", "Punjab"),
        "9464" to SeriesRule("BSNL", "Punjab"),
        "9812" to SeriesRule("Vi (Vodafone Idea)", "Haryana"),
        "9813" to SeriesRule("Vi (Vodafone Idea)", "Haryana"),
        "9896" to SeriesRule("Airtel", "Haryana"),
        "9416" to SeriesRule("BSNL", "Haryana"),
        "9466" to SeriesRule("BSNL", "Haryana"),
        "9418" to SeriesRule("BSNL", "Himachal Pradesh"),
        "9419" to SeriesRule("BSNL", "Jammu & Kashmir"),
        "9906" to SeriesRule("Airtel", "Jammu & Kashmir"),

        // ── Tamil Nadu, Chennai, Kerala & Andhra Pradesh / Telangana ────────────
        "9840" to SeriesRule("Airtel", "Chennai"),
        "9841" to SeriesRule("Vi (Vodafone Idea)", "Chennai"),
        "9444" to SeriesRule("BSNL", "Chennai"),
        "9842" to SeriesRule("Vi (Vodafone Idea)", "Tamil Nadu"),
        "9843" to SeriesRule("Vi (Vodafone Idea)", "Tamil Nadu"),
        "9894" to SeriesRule("Airtel", "Tamil Nadu"),
        "9442" to SeriesRule("BSNL", "Tamil Nadu"),
        "9443" to SeriesRule("BSNL", "Tamil Nadu"),
        "9846" to SeriesRule("Vi (Vodafone Idea)", "Kerala"),
        "9847" to SeriesRule("Vi (Vodafone Idea)", "Kerala"),
        "9895" to SeriesRule("Airtel", "Kerala"),
        "9446" to SeriesRule("BSNL", "Kerala"),
        "9447" to SeriesRule("BSNL", "Kerala"),
        "9848" to SeriesRule("Vi (Vodafone Idea)", "Andhra Pradesh & Telangana"),
        "9849" to SeriesRule("Airtel", "Andhra Pradesh & Telangana"),
        "9866" to SeriesRule("Vi (Vodafone Idea)", "Andhra Pradesh & Telangana"),
        "9949" to SeriesRule("Airtel", "Andhra Pradesh & Telangana"),
        "9989" to SeriesRule("Airtel", "Andhra Pradesh & Telangana"),
        "9440" to SeriesRule("BSNL", "Andhra Pradesh & Telangana"),
        "9441" to SeriesRule("BSNL", "Andhra Pradesh & Telangana"),

        // ── Odisha, Assam & North East ──────────────────────────────────────────
        "9437" to SeriesRule("BSNL", "Odisha"),
        "9438" to SeriesRule("BSNL", "Odisha"),
        "9937" to SeriesRule("Airtel", "Odisha"),
        "9938" to SeriesRule("Airtel", "Odisha"),
        "9435" to SeriesRule("BSNL", "Assam"),
        "9436" to SeriesRule("BSNL", "North East"),
        "9954" to SeriesRule("Airtel", "Assam")
    )

    // Broad 2-digit prefix operator families for unmapped modern 6xxx/7xxx/8xxx/9xxx numbers
    // so ISHA can note operator family safely when exact 4-digit circle isn't mapped.
    private val stdCodes: Map<String, String> = mapOf(
        "11" to "Delhi NCR",
        "22" to "Mumbai (Maharashtra)",
        "33" to "Kolkata (West Bengal)",
        "44" to "Chennai (Tamil Nadu)",
        "80" to "Bengaluru (Karnataka)",
        "40" to "Hyderabad (Telangana)",
        "20" to "Pune (Maharashtra)",
        "79" to "Ahmedabad (Gujarat)",
        "141" to "Jaipur (Rajasthan)",
        "522" to "Lucknow (UP East)",
        "512" to "Kanpur (UP East)",
        "542" to "Varanasi (UP East)",
        "532" to "Prayagraj (UP East)",
        "562" to "Agra (UP West)",
        "120" to "Noida / Ghaziabad (UP West / NCR)",
        "124" to "Gurugram (Haryana / NCR)",
        "172" to "Chandigarh / Mohali (Punjab)",
        "612" to "Patna (Bihar)",
        "755" to "Bhopal (Madhya Pradesh)",
        "731" to "Indore (Madhya Pradesh)",
        "674" to "Bhubaneswar (Odisha)",
        "361" to "Guwahati (Assam)",
        "484" to "Kochi (Kerala)",
        "471" to "Thiruvananthapuram (Kerala)",
        "712" to "Nagpur (Maharashtra)"
    )

    fun lookup(normalizedOrRaw: String): TelecomPrefixInfo {
        val compact = normalizedOrRaw.trim().filterNot { it.isWhitespace() || it in "()-" }
        val digits = compact.filter(Char::isDigit)

        if (compact.startsWith("+911800") || compact.startsWith("1800") ||
            compact.startsWith("+911860") || compact.startsWith("1860")
        ) {
            return TelecomPrefixInfo(
                allottedOperator = "Indian Enterprise Toll-Free / Shared-Cost",
                registeredCircle = "Pan-India",
                numberType = "Toll-Free / Helpline",
                isTollFree = true,
                isMnpCaveated = false
            )
        }

        if (compact.startsWith("+91140") || compact.startsWith("140") ||
            compact.startsWith("+91160") || compact.startsWith("160")
        ) {
            val circleDigit = when {
                compact.startsWith("+91") -> compact.drop(3).getOrNull(3)
                else -> compact.getOrNull(3)
            }
            val dltOperator = when (circleDigit) {
                '0' -> "BSNL / MTNL DLT"
                '1', '2' -> "Airtel / Tata DLT"
                '3', '4' -> "Reliance Jio DLT"
                '5', '6' -> "Vi (Vodafone Idea) DLT"
                else -> "TRAI Registered DLT Telemarketer"
            }
            return TelecomPrefixInfo(
                allottedOperator = dltOperator,
                registeredCircle = "Pan-India (TRAI DLT Commercial/Transactional)",
                numberType = if (compact.contains("140")) "Promotional Telemarketer (140)" else "Service / Bank / Transactional (160)",
                isTelemarketer = true,
                isMnpCaveated = false
            )
        }

        // Standard Indian 10-digit mobile number (+91[6-9]xxxxxxxxx)
        if (compact.matches(Regex("""\+91[6-9][0-9]{9}"""))) {
            val national = compact.removePrefix("+91")
            val prefix4 = national.take(4)
            val rule = fourDigitSeries[prefix4]
            if (rule != null) {
                return TelecomPrefixInfo(
                    allottedOperator = rule.operator,
                    registeredCircle = rule.circle,
                    numberType = "Mobile (+91)",
                    isMnpCaveated = true
                )
            }

            // Partial prefix fallback when exact 4-digit circle isn't in static DoT table
            val broadOperator = when {
                national.startsWith("94") -> "BSNL"
                national.startsWith("63") || national.startsWith("70") -> "Reliance Jio / DoT 6xxx-7xxx Series"
                else -> null
            }
            return TelecomPrefixInfo(
                allottedOperator = broadOperator,
                registeredCircle = null,
                numberType = "Mobile (India +91)",
                isMnpCaveated = true
            )
        }

        // Indian Landline STD check (+91 + 2/3-digit STD + subscriber, or 0 + STD + subscriber)
        val landlineDigits = when {
            compact.startsWith("+91") && digits.length in 10..12 -> digits.drop(2)
            compact.startsWith("0") && digits.length in 9..11 -> digits.drop(1)
            else -> ""
        }
        if (landlineDigits.isNotEmpty() && landlineDigits.first() in '1'..'5') {
            val stdMatch = listOf(3, 2).firstNotNullOfOrNull { len ->
                val code = landlineDigits.take(len)
                stdCodes[code]?.let { city -> code to city }
            }
            if (stdMatch != null) {
                return TelecomPrefixInfo(
                    allottedOperator = "Fixed-Line / Landline (STD 0${stdMatch.first})",
                    registeredCircle = stdMatch.second,
                    numberType = "Landline (India)",
                    isMnpCaveated = false
                )
            }
        }

        return TelecomPrefixInfo(
            allottedOperator = null,
            registeredCircle = null,
            numberType = if (compact.startsWith("+")) "International ($compact)" else "Unknown",
            isMnpCaveated = false
        )
    }
}
