package com.fersaiyan.cyanbridge.shared.glasses

/** Why the glasses give no live video until the user does something about it; said and shown. */
enum class GlassesVideoRefusal(internal val translations: Map<String, String>) {
    /** [HeyCyanControlReply.isLowBattery]. */
    LOW_BATTERY(
        mapOf(
            "en" to "Your glasses' battery is too low for video. Please charge them.",
            "de" to "Der Akku deiner Brille ist zu schwach für Video. Bitte lade sie auf.",
            "es" to "La batería de tus gafas está demasiado baja para el vídeo. Cárgalas, por favor.",
            "fr" to "La batterie de vos lunettes est trop faible pour la vidéo. Veuillez les recharger.",
            "it" to "La batteria degli occhiali è troppo scarica per il video. Ricaricali, per favore.",
            "ko" to "안경 배터리가 부족해 영상을 사용할 수 없습니다. 안경을 충전해 주세요.",
            "pt" to "A bateria dos seus óculos está fraca demais para vídeo. Carregue-os, por favor.",
            "ru" to "Заряд очков слишком низкий для видео. Пожалуйста, зарядите их.",
            "zh" to "眼镜电量过低，无法使用视频。请给眼镜充电。",
        ),
    ),

    /** [HeyCyanLiveStart.NO_ANSWER]. */
    CAMERA_STUCK(
        mapOf(
            "en" to "Your glasses' camera does not answer. Please turn the glasses off and on.",
            "de" to "Die Kamera deiner Brille antwortet nicht. Bitte schalte die Brille aus und wieder ein.",
            "es" to "La cámara de tus gafas no responde. Apaga y vuelve a encender las gafas, por favor.",
            "fr" to "La caméra de vos lunettes ne répond pas. Veuillez éteindre puis rallumer les lunettes.",
            "it" to "La fotocamera degli occhiali non risponde. Spegni e riaccendi gli occhiali, per favore.",
            "ko" to "안경 카메라가 응답하지 않습니다. 안경을 껐다가 다시 켜 주세요.",
            "pt" to "A câmera dos seus óculos não responde. Desligue e ligue os óculos, por favor.",
            "ru" to "Камера очков не отвечает. Пожалуйста, выключите и снова включите очки.",
            "zh" to "眼镜的摄像头没有响应。请将眼镜关机后重新开机。",
        ),
    ),
    ;

    fun text(languageTag: String): String {
        val language = languageTag.substringBefore('-').substringBefore('_').lowercase()
        return translations[language] ?: translations.getValue("en")
    }
}
