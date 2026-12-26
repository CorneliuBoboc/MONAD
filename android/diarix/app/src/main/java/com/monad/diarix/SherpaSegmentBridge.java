package com.monad.diarix;

import com.k2fsa.sherpa.onnx.OfflineStream;

import java.io.IOException;

final class SherpaSegmentBridge {
    static {
        System.loadLibrary("diarix_sherpa_segment_bridge");
    }

    private SherpaSegmentBridge() {
    }

    static String resultJson(OfflineStream stream) throws IOException {
        String result = nativeResultJson(stream);
        if (result == null) {
            throw new IOException("sherpa-onnx returned no transcription result.");
        }
        return result;
    }

    private static native String nativeResultJson(OfflineStream stream);
}
