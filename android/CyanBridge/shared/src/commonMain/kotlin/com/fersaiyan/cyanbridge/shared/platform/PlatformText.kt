package com.fersaiyan.cyanbridge.shared.platform

/** [text] in Unicode's canonical decomposition (NFD): "é" becomes "e" and a separate accent mark. */
expect fun platformDecomposeAccents(text: String): String
