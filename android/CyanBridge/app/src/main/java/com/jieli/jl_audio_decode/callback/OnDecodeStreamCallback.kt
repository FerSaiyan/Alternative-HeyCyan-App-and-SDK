package com.jieli.jl_audio_decode.callback

/** The MoYoung SDK implements this; see [com.jieli.jl_audio_decode.opus.OpusManager]. */
interface OnDecodeStreamCallback {
    fun onDecodeStream(data: ByteArray)

    fun onStart()

    fun onComplete(result: String)

    fun onError(code: Int, message: String)
}
