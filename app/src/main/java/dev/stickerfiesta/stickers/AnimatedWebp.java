package dev.stickerfiesta.stickers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** WebP container handling for WhatsApp's animated sticker format. */
final class AnimatedWebp {
    static final int STICKER_SIZE = 512;
    static final int ANIMATED_LIMIT = 500_000;
    static final int LEGACY_ANIMATED_LIMIT = 500 * 1024;
    static final int MAX_DURATION_MS = 10_000;
    static final int EXTENDED_HEADER_SIZE = 30;
    private static final int FRAME_HEADER_SIZE = 16;
    private static final int ANIMATION_FLAG = 0x02;
    private static final int ALPHA_FLAG = 0x10;
    private static final int COLOR_PROFILE_FLAG = 0x20;

    private record Animation(int frames, int lastFrameOffset) {}

    private AnimatedWebp() {
    }

    static boolean isAnimated(byte[] bytes) {
        return bytes.length >= EXTENDED_HEADER_SIZE && tag(bytes, 0, "RIFF") && tag(bytes, 8, "WEBP")
                && tag(bytes, 12, "VP8X")
                && (bytes[20] & ANIMATION_FLAG) != 0;
    }

    static boolean isValid(byte[] bytes) {
        return isValid(bytes, ANIMATED_LIMIT);
    }

    static boolean isValid(byte[] bytes, int sizeLimit) {
        Animation animation = inspect(bytes, sizeLimit);
        return animation != null && animation.frames() >= 2;
    }

    private static Animation inspect(byte[] bytes, int sizeLimit) {
        if (bytes.length > sizeLimit || !isAnimated(bytes) || !isWebp(bytes)
                || readInt(bytes, 16, 4) != 10
                || readInt(bytes, 24, 3) + 1 != STICKER_SIZE
                || readInt(bytes, 27, 3) + 1 != STICKER_SIZE) {
            return null;
        }
        int frames = 0;
        int lastFrameOffset = 0;
        int duration = 0;
        boolean header = false;
        int offset = EXTENDED_HEADER_SIZE;
        while (offset <= bytes.length - 8) {
            int size = chunkSize(bytes, offset);
            if (size < 0) {
                return null;
            }
            if (tag(bytes, offset, "ANIM")) {
                if (size != 6 || header) {
                    return null;
                }
                header = true;
            } else if (tag(bytes, offset, "ANMF")) {
                if (!header || size < FRAME_HEADER_SIZE + 8) {
                    return null;
                }
                int x = readInt(bytes, offset + 8, 3) * 2;
                int y = readInt(bytes, offset + 11, 3) * 2;
                int width = readInt(bytes, offset + 14, 3) + 1;
                int height = readInt(bytes, offset + 17, 3) + 1;
                int frameTime = readInt(bytes, offset + 20, 3);
                if (x + width > STICKER_SIZE || y + height > STICKER_SIZE
                        || frameTime < 8 || frameTime > MAX_DURATION_MS - duration) {
                    return null;
                }
                duration += frameTime;
                frames++;
                lastFrameOffset = offset;
            }
            offset += 8 + size + (size & 1);
        }
        return offset == bytes.length && frames > 0 ? new Animation(frames, lastFrameOffset) : null;
    }

    // libwebp may retain its animation header while coalescing all identical frames into one.
    static byte[] repeatOnlyFrame(byte[] source) {
        Animation animation = inspect(source, ANIMATED_LIMIT);
        if (animation == null || animation.frames() != 1) {
            return null;
        }
        int offset = animation.lastFrameOffset();
        int size = chunkSize(source, offset);
        int extent = 8 + size + (size & 1);
        if (source.length + extent > ANIMATED_LIMIT) {
            return null;
        }
        int next = offset + extent;
        byte[] output = new byte[source.length + extent];
        System.arraycopy(source, 0, output, 0, next);
        System.arraycopy(source, offset, output, next, extent);
        System.arraycopy(source, next, output, next + extent, source.length - next);
        setInt(output, 4, output.length - 8, 4);
        int duration = readInt(source, offset + 20, 3);
        int firstDuration = Math.max(8, duration / 2);
        setInt(output, offset + 20, firstDuration, 3);
        setInt(output, next + 20, Math.max(8, duration - firstDuration), 3);
        output[next + 23] |= 0x02;
        return output;
    }

    // Duplicate the same picture without recompression so a still sticker can join a mixed pack.
    static byte[] holdStill(byte[] still) throws IOException {
        if (!isWebp(still) || isAnimated(still)) {
            throw new IOException("Couldn't read the static WebP for its animated pack.");
        }
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        ByteArrayOutputStream profile = new ByteArrayOutputStream();
        int flags = ANIMATION_FLAG;
        boolean image = false;
        int offset = 12;
        while (offset <= still.length - 8) {
            int size = chunkSize(still, offset);
            if (size < 0) {
                throw new IOException("Invalid static WebP chunk.");
            }
            int extent = 8 + size + (size & 1);
            if (tag(still, offset, "ALPH")) {
                frame.write(still, offset, extent);
                flags |= ALPHA_FLAG;
            } else if (tag(still, offset, "VP8 ") || tag(still, offset, "VP8L")) {
                frame.write(still, offset, extent);
                if (tag(still, offset, "VP8L") && size >= 5 && (still[offset + 12] & 0x10) != 0) {
                    flags |= ALPHA_FLAG;
                }
                image = true;
            } else if (tag(still, offset, "ICCP")) {
                profile.write(still, offset, extent);
                flags |= COLOR_PROFILE_FLAG;
            }
            offset += extent;
        }
        if (offset != still.length || !image) {
            throw new IOException("Couldn't read the image data in the static WebP.");
        }

        ByteArrayOutputStream chunks = new ByteArrayOutputStream();
        writeHeader(chunks, "VP8X", 10);
        writeInt(chunks, flags, 4);
        writeInt(chunks, STICKER_SIZE - 1, 3);
        writeInt(chunks, STICKER_SIZE - 1, 3);
        profile.writeTo(chunks);
        writeHeader(chunks, "ANIM", 6);
        writeInt(chunks, 0, 6); // Transparent background, infinite loop.
        for (int count = 0; count < 2; count++) {
            writeHeader(chunks, "ANMF", FRAME_HEADER_SIZE + frame.size());
            writeInt(chunks, 0, 6); // Frame offset (0, 0).
            writeInt(chunks, STICKER_SIZE - 1, 3);
            writeInt(chunks, STICKER_SIZE - 1, 3);
            writeInt(chunks, 1000, 3);
            chunks.write(0x02); // Replace the previous frame, without alpha blending.
            frame.writeTo(chunks);
        }
        ByteArrayOutputStream riff = new ByteArrayOutputStream(chunks.size() + 12);
        writeHeader(riff, "RIFF", chunks.size() + 4);
        writeTag(riff, "WEBP");
        chunks.writeTo(riff);
        return riff.toByteArray();
    }

    interface FrameConsumer {
        void accept(byte[] webp, int x, int y, int duration, boolean replace, boolean dispose) throws IOException;
    }

    // Android decodes standalone WebP images. Rebuild each ANMF payload as a still
    // and let the caller composite the partial frames on the animation canvas.
    static void frames(byte[] data, FrameConsumer consumer) throws IOException {
        if (!isValid(data, LEGACY_ANIMATED_LIMIT)) throw new IOException("Invalid animation");
        for (int pos = 12; pos < data.length; ) {
            int size = chunkSize(data, pos);
            if (tag(data, pos, "ANMF")) {
                int start = pos + 8;
                int payload = start + FRAME_HEADER_SIZE;
                var frame = new ByteArrayOutputStream();
                boolean alpha = tag(data, payload, "ALPH");
                writeHeader(frame, "RIFF", 4 + (alpha ? 18 : 0) + size - FRAME_HEADER_SIZE);
                writeTag(frame, "WEBP");
                if (alpha) {
                    writeHeader(frame, "VP8X", 10);
                    writeInt(frame, ALPHA_FLAG, 4);
                    frame.write(data, start + 6, 6);
                }
                frame.write(data, payload, size - FRAME_HEADER_SIZE);
                int flags = data[start + 15];
                consumer.accept(frame.toByteArray(), readInt(data, start, 3) * 2,
                        readInt(data, start + 3, 3) * 2, readInt(data, start + 12, 3),
                        (flags & 2) != 0, (flags & 1) != 0);
            }
            pos += 8 + size + (size & 1);
        }
    }

    static boolean isWebp(byte[] bytes) {
        return bytes.length >= 12 && tag(bytes, 0, "RIFF") && tag(bytes, 8, "WEBP")
                && readInt(bytes, 4, 4) == bytes.length - 8;
    }

    private static int chunkSize(byte[] bytes, int offset) {
        int size = readInt(bytes, offset + 4, 4);
        if (size < 0 || (long) size + (size & 1) > bytes.length - offset - 8) {
            return -1;
        }
        return size;
    }

    private static boolean tag(byte[] bytes, int offset, String expected) {
        return bytes[offset] == expected.charAt(0) && bytes[offset + 1] == expected.charAt(1)
                && bytes[offset + 2] == expected.charAt(2) && bytes[offset + 3] == expected.charAt(3);
    }

    private static int readInt(byte[] bytes, int start, int count) {
        int result = 0;
        for (int index = 0; index < count; index++) {
            result |= (bytes[start + index] & 0xff) << (8 * index);
        }
        return result;
    }

    private static void setInt(byte[] bytes, int start, int value, int count) {
        for (int index = 0; index < count; index++) {
            bytes[start + index] = (byte) (value >>> (8 * index));
        }
    }

    private static void writeHeader(ByteArrayOutputStream output, String tag, int size) {
        writeTag(output, tag);
        writeInt(output, size, 4);
    }

    private static void writeTag(ByteArrayOutputStream output, String tag) {
        for (int index = 0; index < 4; index++) {
            output.write(tag.charAt(index));
        }
    }

    private static void writeInt(ByteArrayOutputStream output, long value, int count) {
        for (int index = 0; index < count; index++) {
            output.write((int) (value >>> (8 * index)) & 0xff);
        }
    }
}
