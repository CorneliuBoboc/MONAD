package com.monad.diarix;

import com.k2fsa.sherpa.onnx.FastClusteringConfig;
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization;
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig;
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationSegment;
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig;
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

final class SherpaDiarizer {
    interface ProgressListener {
        void onProgress(int percent);
    }

    static final class SpeakerTurn {
        final long startMillis;
        final long endMillis;
        final int speakerId;

        SpeakerTurn(long startMillis, long endMillis, int speakerId) {
            this.startMillis = startMillis;
            this.endMillis = endMillis;
            this.speakerId = speakerId;
        }
    }

    private static final long HEAP_RESERVE_BYTES = 64L * 1024 * 1024;
    private static final String SEGMENTATION_MODEL = "pyannote-segmentation-3-0.onnx";
    private static final String EMBEDDING_MODEL =
            "3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx";

    private SherpaDiarizer() {
    }

    static List<SpeakerTurn> diarize(
            File pcmFile, File modelDirectory, ProgressListener listener) throws IOException {
        long pcmBytes = pcmFile.length();
        if ((pcmBytes & 1) != 0) {
            throw new IOException("Decoded audio ended in the middle of a sample.");
        }
        long sampleCount = pcmBytes / 2;
        if (sampleCount > Integer.MAX_VALUE) {
            throw new IOException("Audio is too long to diarize in one pass on this device.");
        }
        checkHeapCapacity(sampleCount);

        int threadCount = Math.max(
                1, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
        OfflineSpeakerSegmentationPyannoteModelConfig pyannote =
                new OfflineSpeakerSegmentationPyannoteModelConfig();
        pyannote.setModel(new File(modelDirectory, SEGMENTATION_MODEL).getAbsolutePath());
        pyannote.setWindowShiftRatio(0.1f);

        OfflineSpeakerSegmentationModelConfig segmentation =
                new OfflineSpeakerSegmentationModelConfig();
        segmentation.setPyannote(pyannote);
        segmentation.setNumThreads(threadCount);
        segmentation.setDebug(false);

        SpeakerEmbeddingExtractorConfig embedding = new SpeakerEmbeddingExtractorConfig(
                new File(modelDirectory, EMBEDDING_MODEL).getAbsolutePath(),
                threadCount, false, "cpu");

        FastClusteringConfig clustering = new FastClusteringConfig();
        clustering.setNumClusters(-1);
        clustering.setThreshold(0.5f);
        clustering.setComputeConfidence(true);

        OfflineSpeakerDiarizationConfig config = new OfflineSpeakerDiarizationConfig();
        config.setSegmentation(segmentation);
        config.setEmbedding(embedding);
        config.setClustering(clustering);
        config.setMinDurationOn(0.2f);
        config.setMinDurationOff(0.5f);

        float[] samples = readPcm16(pcmFile, (int) sampleCount);
        OfflineSpeakerDiarization diarizer = new OfflineSpeakerDiarization(null, config);
        try {
            if (diarizer.sampleRate() != SherpaTranscriber.SAMPLE_RATE) {
                throw new IOException("The diarization model expects an unsupported sample rate.");
            }
            OfflineSpeakerDiarizationSegment[] nativeSegments =
                    diarizer.processWithCallback(samples, (processed, total, unused) -> {
                        int percent = total <= 0 ? 0
                                : (int) Math.min(100, processed * 100L / total);
                        listener.onProgress(percent);
                        return 0;
                    }, 0);
            if (nativeSegments == null) {
                throw new IOException("The diarization model returned no speaker results.");
            }

            long durationMillis = sampleCount * 1000 / SherpaTranscriber.SAMPLE_RATE;
            List<SpeakerTurn> turns = new ArrayList<>();
            for (OfflineSpeakerDiarizationSegment segment : nativeSegments) {
                float start = segment.getStart();
                float end = segment.getEnd();
                int speakerId = segment.getSpeaker();
                if (!Float.isFinite(start) || !Float.isFinite(end) || start < 0
                        || end <= start || speakerId < 0) {
                    continue;
                }
                long startMillis = Math.min(durationMillis, Math.round(start * 1000));
                long endMillis = Math.min(durationMillis, Math.round(end * 1000));
                if (endMillis > startMillis) {
                    turns.add(new SpeakerTurn(startMillis, endMillis, speakerId));
                }
            }
            return turns;
        } finally {
            diarizer.release();
        }
    }

    static int speakerFor(
            long startMillis, long endMillis, List<SpeakerTurn> turns) {
        int bestSpeaker = -1;
        long bestOverlap = 0;
        for (SpeakerTurn turn : turns) {
            long overlap = Math.min(endMillis, turn.endMillis)
                    - Math.max(startMillis, turn.startMillis);
            if (overlap > bestOverlap) {
                bestOverlap = overlap;
                bestSpeaker = turn.speakerId;
            }
        }
        return bestSpeaker;
    }

    private static void checkHeapCapacity(long sampleCount) throws IOException {
        Runtime runtime = Runtime.getRuntime();
        long requiredBytes = sampleCount * Float.BYTES;
        long availableBytes = runtime.maxMemory()
                - (runtime.totalMemory() - runtime.freeMemory());
        long safeBytes = Math.min(runtime.maxMemory() / 2,
                availableBytes - HEAP_RESERVE_BYTES);
        if (requiredBytes > safeBytes) {
            throw new IOException("This audio is too long to diarize safely with the "
                    + "available memory. Shorten it or turn off speaker labeling.");
        }
    }

    private static float[] readPcm16(File pcmFile, int sampleCount) throws IOException {
        float[] samples = new float[sampleCount];
        byte[] buffer = new byte[64 * 1024];
        int sampleIndex = 0;
        int pendingLowByte = -1;
        try (InputStream input = new BufferedInputStream(new FileInputStream(pcmFile))) {
            int byteCount;
            while ((byteCount = input.read(buffer)) >= 0) {
                int index = 0;
                if (pendingLowByte >= 0 && byteCount > 0) {
                    samples[sampleIndex++] = pcmSample(pendingLowByte, buffer[index++] & 0xff);
                    pendingLowByte = -1;
                }
                while (index + 1 < byteCount) {
                    samples[sampleIndex++] = pcmSample(
                            buffer[index++] & 0xff, buffer[index++] & 0xff);
                }
                if (index < byteCount) {
                    pendingLowByte = buffer[index] & 0xff;
                }
            }
        }
        if (sampleIndex != sampleCount || pendingLowByte >= 0) {
            throw new IOException("Could not read all decoded audio samples for diarization.");
        }
        return samples;
    }

    private static float pcmSample(int lowByte, int highByte) {
        return (short) ((highByte << 8) | lowByte) / 32768.0f;
    }
}
