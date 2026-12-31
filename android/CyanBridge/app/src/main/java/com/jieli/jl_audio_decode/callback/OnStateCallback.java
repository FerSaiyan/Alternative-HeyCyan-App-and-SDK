package com.jieli.jl_audio_decode.callback;

/** See {@link com.jieli.jl_audio_decode.opus.OpusManager}. */
public interface OnStateCallback {
    void onStart();

    void onComplete(String path);

    void onError(int code, String message);
}
