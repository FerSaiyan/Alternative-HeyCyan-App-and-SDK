package com.fersaiyan.cyanbridge.shared.devices

/**
 * Bluetooth-name prefixes the HeyCyan and AQC (Prism Pro) vendor apps list as their glasses, from the vendors'
 * server scan lists of 2026-12-02 (entries that also match unrelated devices, such as "Ai", "W6" or "My", left out).
 * The vendor lists change as models launch, so a match is only a hint: it may warn that glasses chosen as another
 * family look like HeyCyan-protocol glasses, never decide or block a connection.
 */
object HeyCyanNameHints {
    /** Case-sensitive prefixes, as the vendor apps match them. The server catalogue may replace these. */
    val BUILTIN: List<String> = listOf(
        "2502", "A06", "A07", "A08", "ABG-01", "AG-A1", "AG01", "AG08", "AG1", "AHENOD", "AI · Miku", "AI-G", "AI007", "AIG-0",
        "AIMB-G", "AIMB-G2pro", "AIRMARS-AI02-X01", "AITOPIA", "AIWOX", "AIWR", "AIigator G11", "AJ-DV01", "AJ02",
        "AM01", "AM18", "AR500", "ARMODD GL", "AUDGEAR", "AWEI GL3", "AX01", "AZBV", "Aimé G1", "Aligator", "Anko4",
        "Auriq", "BAQUEANO", "BE610", "BK-A", "BM001", "BOMANLON", "BRGAD0672", "BROOKLYN", "BV100", "BV200", "BV400",
        "BV500", "BW-AG1", "Blisbond", "Bohemic", "Bomanlon", "C06", "CACTUS", "CAM FIT 1", "CG01", "CHMU Y1",
        "CHMU-", "CL02", "CMG13", "CR-GA", "CRBT", "CS2503", "CT5", "CY 0", "CY0", "Cami X1", "CoMiGlass",
        "Coolpad-V52", "DEGQ03", "DEVIA Ultra1-M02S", "DJZ6", "DJZ663T", "DM-01", "DPVR", "Dash Glasses", "E01",
        "E20", "E22", "ELYNIX", "ER0S-MVY", "ER760", "ES-61", "Echolens", "EnergyCam", "EyeGo", "EyeX AI Vision",
        "F20", "FG0", "FREZZ", "FREZZ-FAIGM6", "Fabrika", "Fastrack", "Firelens", "G-TiDE", "G001A", "G02", "G03",
        "G100", "G14PRO", "G14Pro", "G200", "G29", "G6 Max", "GC01", "GKE01", "GL-SG", "GL01", "GLS100", "GM6", "GM8",
        "GP02", "GS100", "GS400", "GS5 Max", "GV3", "Gaia AI Glasses", "GigaPaket Brille", "Glasses-D16", "H01",
        "H03", "HB80", "HEXXA", "HQ508C", "HY-G16", "Hai01", "HeyCyan", "ID-17", "IK-G1", "IMIKI", "InnoMetrics",
        "Intellibud", "JG CODE", "JS-0", "JWD", "Jio AI glasses", "KA-9282", "KITS Pangolin", "KIikk", "KRETA",
        "KSIX", "Katlos", "L 80", "L01", "L80", "L809", "LC-Sport", "LEN.ZL02S.PC", "LG01", "LUULA", "LX03", "LY 03",
        "Lee Cooper", "Lenyes", "LifeVision", "M01", "M02", "M02C", "M02D", "M02F", "M02S", "M02T", "M03", "M08",
        "M08Pro", "M08T", "M10", "M14", "M16", "M20", "M21", "M23A", "MD02", "MEEEGOU", "MG01", "MH-02", "MOHAWK",
        "MTS02", "MXGAD0672", "Metaratus", "Miccell PGA05", "Microwear", "N10K", "NBM01", "NCX01", "NDSTPP116",
        "NEOSEE", "NHJ19", "NILOX", "NLB08", "NP ONE", "NewFarer", "NewGlasses", "Next Mind-E03", "OK JOYIA",
        "OWS-3016", "O_E02", "O_E03", "P02", "PBL See", "PBL SeeQ", "PFMC49 PRO", "PG01", "PJ14", "POV One", "PROCER",
        "PT-BRILLE", "PW-LOVANNI", "Pangolin 3", "Pow-AICM", "Procer", "Q01", "Q02", "QC0", "QGlasses", "QK-SG01",
        "QS-01", "R01 Pro", "RG-W92", "ROLBATCH", "RY-01", "RaySee", "Run-S1", "Ry-02", "Ry01", "S-10", "S0bast",
        "S10", "S11", "S336", "SA60", "SANVNET", "SC-601G", "SG02", "SKY A1", "SKY A2", "SKY AI", "SMARTVIEW", "SPT366", "SPYAIG",
        "ST-AG01", "STN STRIDE", "STP666", "SUNWE-V01", "SV400", "SVI01", "SZ-2502", "SZ2502", "SenseWear",
        "Sky AI", "Sky Smart Glass", "Sobast", "SpeakyAI", "Sportconnect", "T03", "TF-GL05", "TITMO", "TSÍ V",
        "Titan AI Vision", "Trusmi AG01-01", "U610", "UDOKI CA-610", "UG-C2 plus", "UNOKI", "V03", "V06", "V07",
        "VC01", "VETO", "VG08", "VIS0", "VIS06", "VK2049 Pro", "VOLT", "VS01", "VX2", "Valore", "Veyra",
        "Vi sion Armor", "Vision Pro M14", "Vizo", "W AI 3", "W01", "W610", "W610T", "W611Pro", "W630T", "W640T",
        "W650T", "W651T", "W653T", "W654T", "W800", "W93", "WAGA", "WD610 WANDERTH", "WK-A1", "WK107", "WL-02", "WL0",
        "Watchily", "X01", "X264", "XC0", "XC09L", "XC10 Pro", "XO-E17", "XR Loud", "XR3D", "XSD-0", "Y11", "Y15",
        "YCWH", "YE0", "YE1", "YJ02", "YT30", "YW610", "YZY008", "Yesido IO48", "Z01", "Z02", "Z05", "Z05 Pro", "Z06",
        "ZGSL", "ZIC-GLA-6100", "ZNP N10", "ZO1", "Zion-T1", "airyss", "cami vibe", "eyefone", "glaira", "hz-m3",
        "iDO", "lenyes", "lingque BSC01", "motiofit", "weariQ", "yzyoo8", "星闪AI眼镜", "曜 Max", "朗 Pro",
    )

}
