package com.monad.diarix;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

final class ModelManager {
    private static final String HUGGING_FACE =
            "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-";
    private static final String DIARIZATION_SEGMENTATION_URL =
            "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/resolve/main/";
    private static final String DIARIZATION_EMBEDDING_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
                    + "speaker-recongition-models/";
    private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
    private static final ModelFile[] DIARIZATION_FILES = {
            new ModelFile("pyannote-segmentation-3-0.onnx", "model.onnx", 5_992_913L,
                    "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079",
                    DIARIZATION_SEGMENTATION_URL),
            new ModelFile("3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx",
                    "3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx",
                    39_593_762L,
                    "f1ee61be04000b50392a63442e5dd9feaea7e81dddd494d3647cf1c3d88a1498",
                    DIARIZATION_EMBEDDING_URL)
    };

    enum Variant {
        TINY("tiny", "Tiny (about 103 MB)", new ModelFile[]{
                new ModelFile("tiny-encoder.int8.onnx", 12_937_772L,
                        "d24fb083ae3b1041fc24e97971d60e280c9342201fbb67b0ab428a8b4a51a434"),
                new ModelFile("tiny-decoder.int8.onnx", 89_855_401L,
                        "d2fece8dd42771f1df975c6c0445770d0c292bf7547c2cae04a6c0cc57540925"),
                new ModelFile("tiny-tokens.txt", 816_730L,
                        "a4edf0b719c10d28cd83f8c294449f99ff5d5dc0")
        }),
        BASE("base", "Base (about 161 MB)", new ModelFile[]{
                new ModelFile("base-encoder.int8.onnx", 29_120_534L,
                        "0b8fb1304b6109976038efff5ace81720e00386f3ff6b54ee8c75291ca0a1e11"),
                new ModelFile("base-decoder.int8.onnx", 130_672_026L,
                        "9759d217388a01b3a4c7c15533201067b48ae819c4daafc8624e64b9409dc02d"),
                new ModelFile("base-tokens.txt", 816_730L,
                        "a4edf0b719c10d28cd83f8c294449f99ff5d5dc0")
        }),
        MEDIUM("medium", "Medium int8 (about 946 MB)", new ModelFile[]{
                new ModelFile("medium-encoder.int8.onnx", 374_196_283L,
                        "1c54582b4d829de0089f6cb63bbbdb3bf7555398bacaf855fbecf1a84dfd193e"),
                new ModelFile("medium-decoder.int8.onnx", 571_059_257L,
                        "595d00a338a365a7bfa0ca7f296cabc639583bef770ab6130df90f49a6412747"),
                new ModelFile("medium-tokens.txt", 816_730L,
                        "a4edf0b719c10d28cd83f8c294449f99ff5d5dc0")
        }),
        LARGE_V3("large-v3", "Large-v3 int8 (about 1.78 GB)", new ModelFile[]{
                new ModelFile("large-v3-encoder.int8.onnx", 766_671_985L,
                        "d531cf17248acc43e8c09b472a0877055e770877857a5332fc1304b36534ec85"),
                new ModelFile("large-v3-decoder.int8.onnx", 1_008_265_203L,
                        "ebc6bfd88e162a46cb3edee8a7e727e1dcbc65cabecb19e2573695e4d495e1af"),
                new ModelFile("large-v3-tokens.txt", 816_730L,
                        "a4edf0b719c10d28cd83f8c294449f99ff5d5dc0")
        });

        final String id;
        final String label;
        final ModelFile[] files;

        Variant(String id, String label, ModelFile[] files) {
            this.id = id;
            this.label = label;
            this.files = files;
        }

        long pendingDownloadBytes(Context context) {
            long bytes = 0;
            File directory = modelDirectory(context, this);
            for (ModelFile modelFile : files) {
                File file = new File(directory, modelFile.name);
                if (file.isFile() && file.length() == modelFile.size) {
                    continue;
                }
                File partial = new File(directory, modelFile.name + ".part");
                long partialBytes = partial.isFile() ? partial.length() : 0;
                bytes += partialBytes < modelFile.size
                        ? modelFile.size - partialBytes : modelFile.size;
            }
            return bytes;
        }

        boolean hasPartialDownload(Context context) {
            File directory = modelDirectory(context, this);
            for (ModelFile modelFile : files) {
                File partial = new File(directory, modelFile.name + ".part");
                if (partial.isFile() && partial.length() > 0) {
                    return true;
                }
            }
            return false;
        }
    }

    static final long STORAGE_RESERVE_BYTES = 100L * 1024 * 1024;

    interface ProgressListener {
        void onProgress(int percent, String message);
    }

    static final class DownloadControl {
        private volatile boolean cancelled;
        private volatile HttpURLConnection connection;

        void cancel() {
            cancelled = true;
            HttpURLConnection activeConnection = connection;
            if (activeConnection != null) {
                activeConnection.disconnect();
            }
        }

        boolean isCancelled() {
            return cancelled;
        }

        void checkCancelled() throws DownloadCancelledException {
            if (cancelled) {
                throw new DownloadCancelledException();
            }
        }

        void attach(HttpURLConnection activeConnection) throws DownloadCancelledException {
            connection = activeConnection;
            checkCancelled();
        }

        void detach(HttpURLConnection activeConnection) {
            if (connection == activeConnection) {
                connection = null;
            }
        }
    }

    static final class DownloadCancelledException extends IOException {
        DownloadCancelledException() {
            super("Model download canceled.");
        }
    }

    private static final class ModelFile {
        final String name;
        final String remoteName;
        final long size;
        final String digest;
        final String urlPrefix;

        ModelFile(String name, long size, String digest) {
            this(name, name, size, digest, null);
        }

        ModelFile(String name, String remoteName, long size, String digest) {
            this(name, remoteName, size, digest, null);
        }

        ModelFile(String name, long size, String digest, String urlPrefix) {
            this(name, name, size, digest, urlPrefix);
        }

        ModelFile(String name, String remoteName, long size, String digest, String urlPrefix) {
            this.name = name;
            this.remoteName = remoteName;
            this.size = size;
            this.digest = digest;
            this.urlPrefix = urlPrefix;
        }

        boolean usesGitSha1() {
            return digest.length() == 40;
        }
    }

    private ModelManager() {
    }

    static File modelDirectory(Context context, Variant variant) {
        return new File(new File(context.getFilesDir(), "models"), variant.id);
    }

    static File diarizationModelDirectory(Context context) {
        return new File(new File(context.getFilesDir(), "models"), "diarization");
    }

    static boolean isInstalled(Context context, Variant variant) {
        return areInstalled(modelDirectory(context, variant), variant.files);
    }

    static boolean areDiarizationModelsInstalled(Context context) {
        return areInstalled(diarizationModelDirectory(context), DIARIZATION_FILES);
    }

    private static boolean areInstalled(File directory, ModelFile[] files) {
        for (ModelFile modelFile : files) {
            File file = new File(directory, modelFile.name);
            if (!file.isFile() || file.length() != modelFile.size) {
                return false;
            }
        }
        return true;
    }

    static void download(
            Context context,
            Variant variant,
            ProgressListener listener,
            DownloadControl control) throws IOException {
        downloadFiles(context, modelDirectory(context, variant), variant.files,
                HUGGING_FACE + variant.id + "/resolve/main/", listener, control);
    }

    static long pendingDiarizationDownloadBytes(Context context) {
        return pendingDownloadBytes(diarizationModelDirectory(context), DIARIZATION_FILES);
    }

    static boolean hasPartialDiarizationDownload(Context context) {
        return hasPartialDownload(diarizationModelDirectory(context), DIARIZATION_FILES);
    }

    static void downloadDiarizationModels(
            Context context, ProgressListener listener, DownloadControl control) throws IOException {
        File directory = diarizationModelDirectory(context);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Could not create speaker model directory.");
        }
        downloadFiles(context, directory, DIARIZATION_FILES, "", listener, control);
    }

    private static long pendingDownloadBytes(File directory, ModelFile[] files) {
        long bytes = 0;
        for (ModelFile modelFile : files) {
            File file = new File(directory, modelFile.name);
            if (file.isFile() && file.length() == modelFile.size) {
                continue;
            }
            File partial = new File(directory, modelFile.name + ".part");
            long partialBytes = partial.isFile() ? partial.length() : 0;
            bytes += partialBytes < modelFile.size
                    ? modelFile.size - partialBytes : modelFile.size;
        }
        return bytes;
    }

    private static boolean hasPartialDownload(File directory, ModelFile[] files) {
        for (ModelFile modelFile : files) {
            File partial = new File(directory, modelFile.name + ".part");
            if (partial.isFile() && partial.length() > 0) {
                return true;
            }
        }
        return false;
    }

    private static void downloadFiles(
            Context context,
            File directory,
            ModelFile[] files,
            String urlPrefix,
            ProgressListener listener,
            DownloadControl control) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Could not create model directory.");
        }

        long totalBytes = 0;
        for (ModelFile modelFile : files) {
            totalBytes += modelFile.size;
        }
        long completedBytes = 0;

        for (ModelFile modelFile : files) {
            control.checkCancelled();
            File destination = new File(directory, modelFile.name);
            if (destination.isFile() && destination.length() == modelFile.size
                    && hasExpectedDigest(destination, modelFile, control)) {
                control.checkCancelled();
                completedBytes += modelFile.size;
                continue;
            }

            File temporary = new File(directory, modelFile.name + ".part");
            if (temporary.exists() && temporary.length() > modelFile.size) {
                deleteTemporary(temporary);
            } else if (temporary.length() == modelFile.size) {
                if (hasExpectedDigest(temporary, modelFile, control)) {
                    control.checkCancelled();
                    installTemporary(temporary, destination);
                    completedBytes += modelFile.size;
                    continue;
                }
                deleteTemporary(temporary);
            }

            downloadFile(modelFile.urlPrefix == null ? urlPrefix : modelFile.urlPrefix,
                    modelFile, temporary, completedBytes, totalBytes,
                    listener, control);
            control.checkCancelled();
            if (temporary.length() != modelFile.size
                    || !hasExpectedDigest(temporary, modelFile, control)) {
                deleteTemporary(temporary);
                throw new IOException("Downloaded model file failed its integrity check: "
                        + modelFile.name);
            }
            control.checkCancelled();
            installTemporary(temporary, destination);
            completedBytes += modelFile.size;
        }
        control.checkCancelled();
        listener.onProgress(100, "Model ready.");
    }

    private static void downloadFile(
            String urlPrefix,
            ModelFile modelFile,
            File temporary,
            long completedBytes,
            long totalBytes,
            ProgressListener listener,
            DownloadControl control) throws IOException {
        for (int attempt = 0; attempt < 2; attempt++) {
            control.checkCancelled();
            long offset = temporary.isFile() ? temporary.length() : 0;
            if (offset > modelFile.size) {
                deleteTemporary(temporary);
                offset = 0;
            }

            HttpURLConnection connection = null;
            try {
                URL url = new URL(urlPrefix + modelFile.remoteName + "?download=true");
                connection = (HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(20_000);
                connection.setReadTimeout(60_000);
                connection.setInstanceFollowRedirects(true);
                if (offset > 0) {
                    connection.setRequestProperty("Range", "bytes=" + offset + "-");
                }
                control.attach(connection);
                connection.connect();
                int responseCode = connection.getResponseCode();
                if (responseCode == HTTP_RANGE_NOT_SATISFIABLE
                        && offset > 0 && attempt == 0) {
                    deleteTemporary(temporary);
                    continue;
                }

                boolean append = offset > 0
                        && responseCode == HttpURLConnection.HTTP_PARTIAL;
                if (offset > 0 && responseCode == HttpURLConnection.HTTP_OK) {
                    offset = 0;
                } else if (responseCode == HttpURLConnection.HTTP_PARTIAL
                        && !matchesContentRange(
                                connection.getHeaderField("Content-Range"),
                                offset,
                                modelFile.size)) {
                    throw new IOException("Server returned an invalid byte range for "
                            + modelFile.name + ".");
                } else if (responseCode < 200 || responseCode >= 300) {
                    throw new IOException(
                            "Model download failed (HTTP " + responseCode + ").");
                }

                try (InputStream input = new BufferedInputStream(connection.getInputStream());
                     BufferedOutputStream output = new BufferedOutputStream(
                             new FileOutputStream(temporary, append))) {
                    byte[] buffer = new byte[64 * 1024];
                    long downloadedBytes = 0;
                    int count;
                    while (true) {
                        control.checkCancelled();
                        count = input.read(buffer);
                        if (count < 0) {
                            break;
                        }
                        if (offset + downloadedBytes + count > modelFile.size) {
                            throw new IOException("Server sent too much data for "
                                    + modelFile.name + ".");
                        }
                        output.write(buffer, 0, count);
                        downloadedBytes += count;
                        int percent = (int) Math.min(100,
                                ((completedBytes + offset + downloadedBytes) * 100)
                                        / totalBytes);
                        listener.onProgress(percent, (offset > 0 ? "Resuming " : "Downloading ")
                                + modelFile.name);
                    }
                }

                if (temporary.length() != modelFile.size) {
                    throw new IOException("Download interrupted. Partial data was kept; "
                            + "try again to resume " + modelFile.name + ".");
                }
                return;
            } catch (IOException error) {
                if (control.isCancelled()) {
                    throw new DownloadCancelledException();
                }
                throw error;
            } finally {
                if (connection != null) {
                    control.detach(connection);
                    connection.disconnect();
                }
            }
        }
        throw new IOException("Could not resume model download: " + modelFile.name + ".");
    }

    private static boolean matchesContentRange(
            String header, long expectedStart, long expectedSize) {
        if (header == null || !header.startsWith("bytes ")) {
            return false;
        }
        int dash = header.indexOf('-', 6);
        int slash = header.indexOf('/', dash + 1);
        if (dash < 0 || slash < 0) {
            return false;
        }
        try {
            long start = Long.parseLong(header.substring(6, dash));
            long end = Long.parseLong(header.substring(dash + 1, slash));
            long size = Long.parseLong(header.substring(slash + 1));
            return start == expectedStart && end >= start && end < size && size == expectedSize;
        } catch (NumberFormatException error) {
            return false;
        }
    }

    private static void installTemporary(File temporary, File destination) throws IOException {
        if (destination.exists() && !destination.delete()) {
            throw new IOException("Could not replace the existing model file.");
        }
        if (!temporary.renameTo(destination)) {
            throw new IOException("Could not save downloaded model file: "
                    + destination.getName());
        }
    }

    private static void deleteTemporary(File temporary) throws IOException {
        if (temporary.exists() && !temporary.delete()) {
            throw new IOException("Could not discard incomplete model file: "
                    + temporary.getName());
        }
    }

    private static boolean hasExpectedDigest(
            File file, ModelFile modelFile, DownloadControl control) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance(
                    modelFile.usesGitSha1() ? "SHA-1" : "SHA-256");
            if (modelFile.usesGitSha1()) {
                digest.update(("blob " + modelFile.size + "\0").getBytes(StandardCharsets.UTF_8));
            }
            try (InputStream input = new BufferedInputStream(new FileInputStream(file))) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while (true) {
                    control.checkCancelled();
                    count = input.read(buffer);
                    if (count < 0) {
                        break;
                    }
                    digest.update(buffer, 0, count);
                }
            }
            String actual = toHex(digest.digest());
            return actual.equals(modelFile.digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("Required digest algorithm is unavailable.", error);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder output = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            output.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return output.toString();
    }
}
