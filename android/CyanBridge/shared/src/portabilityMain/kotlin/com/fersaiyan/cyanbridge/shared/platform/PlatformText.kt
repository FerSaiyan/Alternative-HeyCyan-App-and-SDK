package com.fersaiyan.cyanbridge.shared.platform

import java.text.Normalizer

actual fun platformDecomposeAccents(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)
