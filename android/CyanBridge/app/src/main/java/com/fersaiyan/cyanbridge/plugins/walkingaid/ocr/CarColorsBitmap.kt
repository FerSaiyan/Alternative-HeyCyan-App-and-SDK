package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import android.graphics.Bitmap
import android.graphics.Color
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.NormalizedBox

/** [CarColors.estimate] on a bitmap. */
fun CarColors.estimate(frame: Bitmap, box: NormalizedBox): CarColors.Family? =
    if (frame.isRecycled) null else estimate(frame.width, frame.height, box) { x, y, hsv -> Color.colorToHSV(frame.getPixel(x, y), hsv) }
