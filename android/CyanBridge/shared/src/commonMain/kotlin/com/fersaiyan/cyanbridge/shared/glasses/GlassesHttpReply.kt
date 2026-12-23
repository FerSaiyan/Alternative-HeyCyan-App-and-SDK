package com.fersaiyan.cyanbridge.shared.glasses

/** What the web server on the glasses answered; no answer at all is null where this is used. */
class GlassesHttpReply(val status: Int, val body: String) {
    val isSuccessful: Boolean get() = status in 200..299
}
