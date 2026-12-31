package com.jieli.jl_audio_decode.opus;

import com.jieli.jl_audio_decode.callback.OnDecodeStreamCallback;
import com.jieli.jl_audio_decode.exceptions.OpusException;

/**
 * Stand-in for the JieLi decoder the MoYoung SDK calls by name for every audio frame of the glasses. It hands the Opus
 * bytes on unchanged; the app decodes them with the decoder all glasses share
 * (com.fersaiyan.cyanbridge.devices.eyevue.EyevueBleMicrophone).
 */
public class OpusManager {
    private volatile OnDecodeStreamCallback callback;

    public OpusManager() throws OpusException {
    }

    public boolean isDecodeStream() {
        return callback != null;
    }

    public void startDecodeStream(OnDecodeStreamCallback next) {
        callback = next;
        if (next != null) next.onStart();
    }

    public void stopDecodeStream() {
        OnDecodeStreamCallback last = callback;
        callback = null;
        if (last != null) last.onComplete("");
    }

    public void writeAudioStream(byte[] data) {
        OnDecodeStreamCallback current = callback;
        if (current != null && data != null) current.onDecodeStream(data);
    }
}
