package com.monad.morphix;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
final class MobiReader {
    private static final int MAX_TEXT_BYTES = 256 * 1024 * 1024;
    private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

    private MobiReader() {}

    static Result read(byte[] file) throws IOException {
        PalmDb db = PalmDb.parse(file);
        byte[] firstRecord = db.record(0);
        if (firstRecord.length < 16) throw new IOException("The MOBI header is incomplete.");
        int compression = u16(firstRecord, 0);
        long textLengthValue = u32(firstRecord, 4);
        if (textLengthValue > MAX_TEXT_BYTES) throw new IOException("The MOBI text exceeds the 256 MB limit.");
        int textLength = (int) textLengthValue;
        int textRecords = u16(firstRecord, 8);
        int encryption = u16(firstRecord, 12);
        if (encryption != 0) throw new IOException("This MOBI is encrypted or DRM-protected and cannot be converted.");
        if (textRecords < 1 || textRecords + 1 > db.count()) throw new IOException("The MOBI text record table is invalid.");

        Charset encoding = StandardCharsets.UTF_8;
        if (firstRecord.length >= 32 && ascii(firstRecord, 16, 4).equals("MOBI")) {
            long code = u32(firstRecord, 28);
            if (code == 1252) encoding = WINDOWS_1252;
            else if (code == 65001) encoding = StandardCharsets.UTF_8;
            else if (code != 0) throw new IOException("Unsupported MOBI text encoding: " + code);
        }

        ByteArrayOutputStream text = new ByteArrayOutputStream(Math.min(textLength, 8 * 1024 * 1024));
        for (int i = 1; i <= textRecords; i++) {
            byte[] record = db.record(i);
            byte[] decoded;
            if (compression == 1) decoded = record;
            else if (compression == 2) decoded = decompressPalmDoc(record);
            else throw new IOException("Unsupported MOBI compression type: " + compression);
            if ((long) text.size() + decoded.length > MAX_TEXT_BYTES) {
                throw new IOException("The expanded MOBI text exceeds the 256 MB limit.");
            }
            text.write(decoded);
        }
        byte[] content = text.toByteArray();
        if (textLength > 0 && textLength < content.length) {
            content = java.util.Arrays.copyOf(content, textLength);
        }
        return new Result(DocumentConverter.htmlToText(new String(content, encoding)), readTitle(file));
    }

    static String readTitle(byte[] file) throws IOException {
        PalmDb db = PalmDb.parse(file);
        byte[] first = db.record(0);
        if (first.length < 16 || !ascii(first, 16, Math.min(4, Math.max(first.length - 16, 0))).equals("MOBI")) {
            return "";
        }
        int headerLength = (int) u32(first, 20);
        int encoding = (int) u32(first, 28);
        int titleOffset = -1;
        int titleLength = 0;
        if (headerLength >= 92 && first.length >= 16 + 92) {
            titleOffset = (int) u32(first, 16 + 84);
            titleLength = (int) u32(first, 16 + 88);
        }
        if (titleOffset >= 0 && titleLength > 0 && titleOffset <= first.length - titleLength) {
            Charset charset = encoding == 1252 ? WINDOWS_1252 : StandardCharsets.UTF_8;
            String title = new String(first, titleOffset, titleLength, charset).trim();
            if (!title.isEmpty()) return title;
        }

        int exthFlags = headerLength >= 132 && first.length >= 16 + 132 ? (int) u32(first, 16 + 128) : 0;
        int exth = 16 + headerLength;
        if ((exthFlags & 0x40) != 0 && exth >= 0 && exth + 12 <= first.length
                && ascii(first, exth, 4).equals("EXTH")) {
            int exthLength = (int) u32(first, exth + 4);
            int records = (int) u32(first, exth + 8);
            int cursor = exth + 12;
            int end = Math.min(first.length, exth + exthLength);
            for (int i = 0; i < records && cursor + 8 <= end; i++) {
                int type = (int) u32(first, cursor);
                int length = (int) u32(first, cursor + 4);
                if (length < 8 || cursor + length > end) break;
                if (type == 503 && length > 8) {
                    Charset charset = encoding == 1252 ? WINDOWS_1252 : StandardCharsets.UTF_8;
                    return new String(first, cursor + 8, length - 8, charset).trim();
                }
                cursor += length;
            }
        }
        return "";
    }

    private static byte[] decompressPalmDoc(byte[] input) throws IOException {
        ByteAccumulator output = new ByteAccumulator(Math.min(input.length, 1024 * 1024));
        int i = 0;
        while (i < input.length) {
            int value = input[i++] & 0xff;
            if (value == 0 || value >= 9 && value <= 0x7f) {
                output.write(value);
            } else if (value <= 8) {
                if (i + value > input.length) throw new IOException("Truncated PalmDOC literal run.");
                output.write(input, i, value);
                i += value;
            } else if (value <= 0xbf) {
                if (i >= input.length) throw new IOException("Truncated PalmDOC back-reference.");
                int pair = (value << 8) | (input[i++] & 0xff);
                int distance = (pair & 0x3fff) >> 3;
                int length = (pair & 7) + 3;
                if (distance == 0 || distance > output.size()) throw new IOException("Invalid PalmDOC back-reference.");
                for (int j = 0; j < length; j++) {
                    output.write(output.get(output.size() - distance));
                    if (output.size() > MAX_TEXT_BYTES) throw new IOException("The expanded MOBI text exceeds the 256 MB limit.");
                }
            } else {
                output.write(' ');
                output.write(value ^ 0x80);
            }
            if (output.size() > MAX_TEXT_BYTES) throw new IOException("The expanded MOBI text exceeds the 256 MB limit.");
        }
        return output.toByteArray();
    }

    private static int u16(byte[] data, int offset) throws IOException {
        require(data, offset, 2);
        return ((data[offset] & 0xff) << 8) | (data[offset + 1] & 0xff);
    }

    private static long u32(byte[] data, int offset) throws IOException {
        require(data, offset, 4);
        return ((long) (data[offset] & 0xff) << 24) | ((long) (data[offset + 1] & 0xff) << 16)
                | ((long) (data[offset + 2] & 0xff) << 8) | (data[offset + 3] & 0xffL);
    }

    private static void require(byte[] data, int offset, int length) throws IOException {
        if (offset < 0 || length < 0 || offset > data.length - length) throw new IOException("Invalid MOBI record offset.");
    }

    private static final class ByteAccumulator {
        private byte[] bytes;
        private int size;

        ByteAccumulator(int capacity) {
            bytes = new byte[Math.max(32, capacity)];
        }

        void write(int value) throws IOException {
            ensureCapacity(size + 1);
            bytes[size++] = (byte) value;
        }

        void write(byte[] source, int offset, int length) throws IOException {
            ensureCapacity(size + length);
            System.arraycopy(source, offset, bytes, size, length);
            size += length;
        }

        int size() {
            return size;
        }

        byte get(int index) {
            return bytes[index];
        }

        byte[] toByteArray() {
            return java.util.Arrays.copyOf(bytes, size);
        }

        private void ensureCapacity(int required) throws IOException {
            if (required <= bytes.length) return;
            int capacity = bytes.length;
            while (capacity < required) {
                capacity = (int) Math.min(MAX_TEXT_BYTES, (long) capacity * 2);
                if (capacity < required && capacity == MAX_TEXT_BYTES) {
                    throw new IOException("The expanded MOBI text exceeds the 256 MB limit.");
                }
            }
            bytes = java.util.Arrays.copyOf(bytes, capacity);
        }
    }

    private static String ascii(byte[] data, int offset, int length) {
        if (offset < 0 || length < 0 || offset > data.length - length) return "";
        return new String(data, offset, length, StandardCharsets.US_ASCII);
    }

    static final class Result {
        final String text;
        final String title;

        Result(String text, String title) {
            this.text = text;
            this.title = title;
        }
    }

    private static final class PalmDb {
        private final byte[] file;
        private final int[] offsets;

        private PalmDb(byte[] file, int[] offsets) {
            this.file = file;
            this.offsets = offsets;
        }

        static PalmDb parse(byte[] file) throws IOException {
            if (file.length < 78) throw new IOException("Not a valid Palm database.");
            int count = u16(file, 76);
            if (count < 2 || count > 65535 || 78L + count * 8L > file.length) {
                throw new IOException("The Palm database record table is invalid.");
            }
            int[] offsets = new int[count + 1];
            for (int i = 0; i < count; i++) {
                long offset = u32(file, 78 + i * 8);
                if (offset > file.length || offset < 78L + count * 8L) {
                    throw new IOException("The Palm database contains an invalid record offset.");
                }
                offsets[i] = (int) offset;
            }
            offsets[count] = file.length;
            for (int i = 1; i < count; i++) {
                if (offsets[i] < offsets[i - 1]) throw new IOException("The Palm database record table is out of order.");
            }
            return new PalmDb(file, offsets);
        }

        int count() {
            return offsets.length - 1;
        }

        byte[] record(int index) throws IOException {
            if (index < 0 || index >= count()) throw new IOException("MOBI record index is out of range.");
            return java.util.Arrays.copyOfRange(file, offsets[index], offsets[index + 1]);
        }
    }
}
