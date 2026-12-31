package com.jieli.jl_audio_decode.callback;

/** See {@link com.jieli.jl_audio_decode.opus.OpusManager}. */
public interface OnDecodeStreamCallback extends OnStateCallback {
    void onDecodeStream(byte[] data);
}
