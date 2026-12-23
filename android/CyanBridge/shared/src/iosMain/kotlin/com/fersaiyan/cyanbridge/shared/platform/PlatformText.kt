package com.fersaiyan.cyanbridge.shared.platform

import platform.Foundation.NSString
import platform.Foundation.decomposedStringWithCanonicalMapping

@Suppress("CAST_NEVER_SUCCEEDS")
actual fun platformDecomposeAccents(text: String): String = (text as NSString).decomposedStringWithCanonicalMapping
