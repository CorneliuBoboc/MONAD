package com.monad.diarix;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

final class MediaAudioDecoder {
    interface ProgressListener {
        void onProgress(int percent);
    }

    private MediaAudioDecoder() {
    }

    static void decodeToPcm16(
            Context context, Uri uri, File outputFile, ProgressListener listener) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        Pcm16Writer writer = null;
        boolean codecStarted = false;
        boolean writerFinished = false;
        try {
            extractor.setDataSource(context, uri, null);
            int audioTrack = -1;
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    inputFormat = format;
                    break;
                }
            }
            if (audioTrack < 0 || inputFormat == null) {
                throw new IOException("No audio track was found in the selected media.");
            }

            long durationUs = inputFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? inputFormat.getLong(MediaFormat.KEY_DURATION) : 0;
            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            if (mime == null) {
                throw new IOException("The audio format has no codec type.");
            }
            extractor.selectTrack(audioTrack);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(inputFormat, null, null, 0);
            codec.start();
            codecStarted = true;

            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            while (!outputDone) {
                if (!inputDone) {
                    int inputIndex = codec.dequeueInputBuffer(10_000);
                    if (inputIndex >= 0) {
                        ByteBuffer inputBuffer = codec.getInputBuffer(inputIndex);
                        if (inputBuffer == null) {
                            throw new IOException("Could not read the audio decoder input buffer.");
                        }
                        inputBuffer.clear();
                        int size = extractor.readSampleData(inputBuffer, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long sampleTime = extractor.getSampleTime();
                            codec.queueInputBuffer(inputIndex, 0, size, sampleTime, 0);
                            extractor.advance();
                            if (durationUs > 0) {
                                listener.onProgress((int) Math.min(100,
                                        sampleTime * 100 / durationUs));
                            }
                        }
                    }
                }

                int outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outputFormat = codec.getOutputFormat();
                    writer = createWriter(outputFile, writer, outputFormat);
                } else if (outputIndex >= 0) {
                    if (bufferInfo.size > 0) {
                        if (writer == null) {
                            writer = createWriter(outputFile, null, codec.getOutputFormat());
                        }
                        ByteBuffer outputBuffer = codec.getOutputBuffer(outputIndex);
                        if (outputBuffer == null) {
                            throw new IOException("Could not read the decoded audio buffer.");
                        }
                        writer.write(outputBuffer, bufferInfo.offset, bufferInfo.size);
                    }
                    boolean endOfStream = (bufferInfo.flags
                            & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(outputIndex, false);
                    if (endOfStream) {
                        outputDone = true;
                    }
                }
            }

            if (writer == null) {
                throw new IOException("The selected media contained no decodable audio.");
            }
            writer.finish();
            writerFinished = true;
            listener.onProgress(100);
        } finally {
            if (writer != null && !writerFinished) {
                writer.close();
            }
            if (codec != null) {
                if (codecStarted) {
                    try {
                        codec.stop();
                    } catch (IllegalStateException ignored) {
                    }
                }
                codec.release();
            }
            extractor.release();
        }
    }

    private static Pcm16Writer createWriter(
            File output, Pcm16Writer existing, MediaFormat format) throws IOException {
        int sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        int pcmEncoding = format.containsKey(MediaFormat.KEY_PCM_ENCODING)
                ? format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                : AudioFormat.ENCODING_PCM_16BIT;
        if (existing == null) {
            return new Pcm16Writer(output, sampleRate, channels, pcmEncoding);
        }
        existing.verifyFormat(sampleRate, channels, pcmEncoding);
        return existing;
    }

    private static final class Pcm16Writer {
        private final BufferedOutputStream output;
        private final int inputSampleRate;
        private final int channelCount;
        private final int pcmEncoding;
        private long inputFrameIndex;
        private long outputBucketIndex = -1;
        private double bucketSum;
        private int bucketCount;
        private float lastOutputSample;

        Pcm16Writer(File file, int sampleRate, int channels, int encoding) throws IOException {
            if (sampleRate <= 0 || channels <= 0) {
                throw new IOException("The audio decoder returned invalid format information.");
            }
            if (encoding != AudioFormat.ENCODING_PCM_16BIT
                    && encoding != AudioFormat.ENCODING_PCM_FLOAT) {
                throw new IOException("Unsupported decoded audio sample format.");
            }
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Could not create temporary audio directory.");
            }
            output = new BufferedOutputStream(new FileOutputStream(file));
            inputSampleRate = sampleRate;
            channelCount = channels;
            pcmEncoding = encoding;
        }

        void verifyFormat(int sampleRate, int channels, int encoding) throws IOException {
            if (sampleRate != inputSampleRate || channels != channelCount || encoding != pcmEncoding) {
                throw new IOException("The audio format changed unexpectedly during decoding.");
            }
        }

        void write(ByteBuffer source, int offset, int size) throws IOException {
            int bytesPerSample = pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT ? 4 : 2;
            int bytesPerFrame = bytesPerSample * channelCount;
            if (size % bytesPerFrame != 0) {
                throw new IOException("The audio decoder returned an incomplete sample frame.");
            }

            ByteBuffer samples = source.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            samples.position(offset);
            samples.limit(offset + size);
            while (samples.remaining() >= bytesPerFrame) {
                double mono = 0;
                for (int channel = 0; channel < channelCount; channel++) {
                    mono += pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT
                            ? samples.getFloat()
                            : samples.getShort() / 32768.0;
                }
                accept((float) (mono / channelCount));
            }
        }

        private void accept(float sample) throws IOException {
            long nextBucket = (long) Math.floor(
                    inputFrameIndex * (double) SherpaTranscriber.SAMPLE_RATE / inputSampleRate);
            if (outputBucketIndex < 0) {
                outputBucketIndex = nextBucket;
            } else if (nextBucket != outputBucketIndex) {
                flushBucket();
                while (outputBucketIndex + 1 < nextBucket) {
                    writeSample(lastOutputSample);
                    outputBucketIndex++;
                }
                outputBucketIndex = nextBucket;
                bucketSum = 0;
                bucketCount = 0;
            }
            bucketSum += sample;
            bucketCount++;
            inputFrameIndex++;
        }

        private void flushBucket() throws IOException {
            if (bucketCount == 0) {
                return;
            }
            lastOutputSample = (float) (bucketSum / bucketCount);
            writeSample(lastOutputSample);
            bucketSum = 0;
            bucketCount = 0;
        }

        private void writeSample(float sample) throws IOException {
            int value = Math.max(Short.MIN_VALUE,
                    Math.min(Short.MAX_VALUE, Math.round(sample * 32767)));
            output.write(value & 0xff);
            output.write((value >>> 8) & 0xff);
        }

        void finish() throws IOException {
            flushBucket();
            output.close();
        }

        void close() throws IOException {
            output.close();
        }
    }
}
