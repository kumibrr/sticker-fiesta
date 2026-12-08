package dev.stickerfiesta.stickers;

import static dev.stickerfiesta.stickers.AnimatedWebp.ANIMATED_LIMIT;
import static dev.stickerfiesta.stickers.AnimatedWebp.MAX_DURATION_MS;
import static dev.stickerfiesta.stickers.AnimatedWebp.STICKER_SIZE;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;

import com.airbnb.lottie.AsyncUpdates;
import com.airbnb.lottie.LottieComposition;
import com.airbnb.lottie.LottieCompositionFactory;
import com.airbnb.lottie.LottieDrawable;
import com.airbnb.lottie.LottieResult;
import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegSession;
import com.arthenica.ffmpegkit.ReturnCode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

final class StickerMedia {
    static final int TRAY_SIZE = 96;
    static final int STATIC_LIMIT = 100_000;
    static final int LEGACY_STATIC_LIMIT = 100 * 1024;
    private static final int TRAY_LIMIT = 50 * 1024;
    private static final int MAX_LOTTIE_JSON = 4 * 1024 * 1024;
    private static final int TGS_RENDER_FPS = 24;
    private record AnimationQuality(int fps, int quality, int resolution) {}
    private static final AnimationQuality[] MOTION_SETTINGS = {
        new AnimationQuality(TGS_RENDER_FPS, 80, STICKER_SIZE),
        new AnimationQuality(18, 67, STICKER_SIZE),
        new AnimationQuality(12, 51, STICKER_SIZE),
        new AnimationQuality(8, 33, STICKER_SIZE),
        new AnimationQuality(5, 16, STICKER_SIZE),
        new AnimationQuality(4, 16, 256),
        new AnimationQuality(4, 6, 128)
    };

    private StickerMedia() {
    }

    static void convert(byte[] source, String path, File target, boolean animated) throws IOException {
        String name = path == null ? "" : path.toLowerCase(Locale.ROOT);
        boolean tgs = source.length >= 2 && (source[0] & 0xff) == 0x1f && (source[1] & 0xff) == 0x8b;
        boolean webm = source.length >= 4 && source[0] == 0x1a && source[1] == 0x45
                && (source[2] & 0xff) == 0xdf && (source[3] & 0xff) == 0xa3;
        tgs = tgs || name.endsWith(".tgs");
        webm = webm || name.endsWith(".webm");
        boolean animatedWebp = AnimatedWebp.isAnimated(source);
        if (animated) {
            if (animatedWebp) {
                if (!AnimatedWebp.isValid(source, AnimatedWebp.LEGACY_ANIMATED_LIMIT)) {
                    throw new IOException("The WebP animation exceeds WhatsApp's sticker limits.");
                }
                write(target, source);
            } else if (tgs || webm) {
                write(target, encodeAnimation(source, tgs, target));
            } else {
                write(target, AnimatedWebp.holdStill(encodeStill(source)));
            }
            return;
        }
        if (tgs || webm || animatedWebp) {
            throw new IOException("An animated sticker needs an animated WhatsApp pack.");
        }
        write(target, encodeStill(source));
    }

    static void tray(File sticker, File target) throws IOException {
        Bitmap original = Build.VERSION.SDK_INT >= 28
                ? ImageDecoder.decodeBitmap(ImageDecoder.createSource(sticker),
                        (decoder, info, source) -> decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE))
                : BitmapFactory.decodeFile(sticker.getPath());
        if (original == null) {
            throw new IOException("Couldn't decode the sticker for its tray icon.");
        }
        Bitmap icon = fit(original, TRAY_SIZE);
        try {
            byte[] encoded = compress(icon, Bitmap.CompressFormat.PNG, 100);
            if (encoded.length > TRAY_LIMIT) {
                throw new IOException("The tray icon exceeds WhatsApp's 50 KB limit.");
            }
            write(target, encoded);
        } finally {
            icon.recycle();
            original.recycle();
        }
    }

    static byte[] encodeStill(byte[] source) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(source, 0, source.length, options);
        if (options.outWidth < 1 || options.outHeight < 1) {
            throw new IOException("Couldn't read the sticker image.");
        }
        boolean keepSource = options.outWidth == STICKER_SIZE && options.outHeight == STICKER_SIZE
                && "image/webp".equals(options.outMimeType) && source.length <= STATIC_LIMIT;
        options.inJustDecodeBounds = false;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 2 * STICKER_SIZE) {
            options.inSampleSize *= 2;
        }

        Bitmap original = BitmapFactory.decodeByteArray(source, 0, source.length, options);
        if (original == null) {
            throw new IOException("Couldn't decode the sticker image.");
        }
        try {
            if (keepSource) {
                return source;
            }
            Bitmap square = fit(original, STICKER_SIZE);
            try {
                return fitStaticSizeLimit(square);
            } finally {
                square.recycle();
            }
        } finally {
            original.recycle();
        }
    }

    @SuppressWarnings("deprecation")
    private static byte[] fitStaticSizeLimit(Bitmap image) throws IOException {
        Bitmap.CompressFormat lossless = Build.VERSION.SDK_INT >= 30
                ? Bitmap.CompressFormat.WEBP_LOSSLESS : Bitmap.CompressFormat.WEBP;
        Bitmap.CompressFormat lossy = Build.VERSION.SDK_INT >= 30
                ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
        byte[] bytes = compress(image, lossless, 100);
        if (bytes.length <= STATIC_LIMIT) {
            return bytes;
        }

        for (int quality : new int[] { 90, 78, 65, 50, 35, 20, 5 }) {
            bytes = compress(image, lossy, quality);
            if (bytes.length <= STATIC_LIMIT) {
                return bytes;
            }
        }
        // A high-entropy alpha channel may still be large at the lowest RGB quality.
        for (int resolution : new int[] { 384, 256, 128 }) {
            Bitmap reduced = Bitmap.createScaledBitmap(image, resolution, resolution, true);
            Bitmap smoothed = Bitmap.createScaledBitmap(reduced, STICKER_SIZE, STICKER_SIZE, true);
            try {
                bytes = compress(smoothed, lossy, 30);
                if (bytes.length <= STATIC_LIMIT) {
                    return bytes;
                }
            } finally {
                smoothed.recycle();
                reduced.recycle();
            }
        }
        throw new IOException("The sticker exceeds WhatsApp's 100 KB limit.");
    }

    private static Bitmap fit(Bitmap original, int size) {
        Bitmap square = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(square);
        float scale = (float) size / Math.max(original.getWidth(), original.getHeight());
        float width = original.getWidth() * scale;
        float height = original.getHeight() * scale;
        float left = (size - width) / 2;
        float top = (size - height) / 2;
        RectF dest = new RectF(left, top, left + width, top + height);
        canvas.drawBitmap(original, null, dest, new Paint(Paint.FILTER_BITMAP_FLAG));
        return square;
    }

    private static byte[] compress(Bitmap image, Bitmap.CompressFormat format, int quality) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (!image.compress(format, quality, bytes)) {
            throw new IOException("Couldn't encode the sticker image.");
        }
        return bytes.toByteArray();
    }

    private static byte[] encodeAnimation(byte[] source, boolean tgs, File target) throws IOException {
        File directory = Files.createTempDirectory(target.getAbsoluteFile().getParentFile().toPath(),
                "animation-").toFile();
        try {
            List<String> input;
            int minimumFps = 0;
            if (tgs) {
                int duration = renderTgs(source, directory);
                int frames = Math.max(2, Math.round(duration * TGS_RENDER_FPS / 1000f));
                int inputRateNumerator = frames * 1000;
                minimumFps = (2000 + duration - 1) / duration;
                input = Arrays.asList("-f", "image2", "-framerate", inputRateNumerator + "/" + duration,
                        "-start_number", "0", "-i", new File(directory, "frame-%04d.png").getPath());
            } else {
                File video = new File(directory, "source.webm");
                write(video, source);
                // The native VP9 decoder drops Telegram's WebM transparency plane.
                input = Arrays.asList("-c:v", "libvpx-vp9", "-f", "matroska", "-i", video.getPath());
            }

            File encoded = new File(directory, "output.webp");
            for (AnimationQuality settings : MOTION_SETTINGS) {
                int fps = Math.max(minimumFps, settings.fps());
                List<String> args = new ArrayList<>(Arrays.asList(
                        "-y", "-nostdin", "-hide_banner", "-loglevel", "error", "-filter_threads", "2",
                        "-max_alloc", "67108864", "-protocol_whitelist", "file", "-threads", "2",
                        "-max_pixels", "2097152"));
                args.addAll(input);
                String filter = "fps=" + fps + ",format=rgba"
                        + ",scale=512:512:force_original_aspect_ratio=decrease:force_divisible_by=2:flags=lanczos"
                        + ",pad=512:512:(ow-iw)/2:(oh-ih)/2:color=black@0";
                if (settings.resolution() < STICKER_SIZE) {
                    // Soften the image detail and alpha channel while keeping WhatsApp's canvas size.
                    filter += ",scale=" + settings.resolution() + ":" + settings.resolution() + ":flags=area"
                            + ",scale=512:512:flags=bilinear";
                }
                args.addAll(Arrays.asList("-map", "0:v:0", "-an", "-sn", "-dn", "-t", "10",
                        "-vf", filter + ",format=yuva420p", "-c:v", "libwebp_anim", "-compression_level", "4",
                        "-quality", Integer.toString(settings.quality()), "-loop", "0", "-f", "webp",
                        encoded.getPath()));

                FFmpegSession session = FFmpegKit.executeWithArguments(args.toArray(new String[0]));
                if (!ReturnCode.isSuccess(session.getReturnCode())) {
                    throw new IOException("Couldn't encode the Telegram animation as WebP.");
                }
                if (encoded.length() > 0 && encoded.length() <= ANIMATED_LIMIT) {
                    byte[] result = Files.readAllBytes(encoded.toPath());
                    if (AnimatedWebp.isValid(result)) {
                        return result;
                    }
                    // libwebp collapses identical frames into a still.
                    if (!AnimatedWebp.isAnimated(result)) {
                        return AnimatedWebp.holdStill(encodeStill(result));
                    }
                    byte[] held = AnimatedWebp.repeatOnlyFrame(result);
                    if (held != null) {
                        return held;
                    }
                }
            }
            throw new IOException("Couldn't fit the animation within WhatsApp's sticker limits.");
        } catch (LinkageError e) {
            throw new IOException("This device cannot load the animation encoder.", e);
        } finally {
            File[] temporaryFiles = directory.listFiles();
            if (temporaryFiles != null) {
                for (File temporaryFile : temporaryFiles) {
                    temporaryFile.delete();
                }
            }
            directory.delete();
        }
    }

    private static int renderTgs(byte[] source, File directory) throws IOException {
        LottieResult<LottieComposition> parsed;
        try (GZIPInputStream input = new GZIPInputStream(new ByteArrayInputStream(source))) {
            ByteArrayOutputStream json = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int length = input.read(buffer); length != -1; length = input.read(buffer)) {
                if (json.size() + length > MAX_LOTTIE_JSON) {
                    throw new IOException("This Telegram vector sticker is too large to decode.");
                }
                json.write(buffer, 0, length);
            }
            parsed = LottieCompositionFactory.fromJsonInputStreamSync(
                    new ByteArrayInputStream(json.toByteArray()), null);
        }
        LottieComposition composition = parsed.getValue();
        if (composition == null) {
            throw new IOException("Couldn't read the Telegram vector animation.", parsed.getException());
        }
        int duration = Math.round(composition.getDuration());
        int width = composition.getBounds().width();
        int height = composition.getBounds().height();
        if (duration < 16 || duration > MAX_DURATION_MS || width <= 0 || height <= 0
                || !composition.getImages().isEmpty()) {
            throw new IOException("The Telegram vector animation has unsupported dimensions, duration or assets.");
        }

        int frames = Math.max(2, Math.round(duration * TGS_RENDER_FPS / 1000f));
        LottieDrawable drawable = new LottieDrawable();
        drawable.setAsyncUpdates(AsyncUpdates.DISABLED);
        drawable.setComposition(composition);
        float scale = (float) STICKER_SIZE / Math.max(width, height);
        int fittedWidth = Math.round(width * scale);
        int fittedHeight = Math.round(height * scale);
        int left = (STICKER_SIZE - fittedWidth) / 2;
        int top = (STICKER_SIZE - fittedHeight) / 2;
        drawable.setBounds(left, top, left + fittedWidth, top + fittedHeight);

        Bitmap frame = Bitmap.createBitmap(STICKER_SIZE, STICKER_SIZE, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(frame);
        try {
            for (int index = 0; index < frames; index++) {
                frame.eraseColor(Color.TRANSPARENT);
                drawable.setProgress((float) index / frames);
                drawable.draw(canvas);
                String fileName = String.format(Locale.ROOT, "frame-%04d.png", index);
                try (FileOutputStream output = new FileOutputStream(new File(directory, fileName))) {
                    if (!frame.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                        throw new IOException("Couldn't render a frame of the Telegram vector animation.");
                    }
                }
            }
        } catch (RuntimeException e) {
            throw new IOException("Couldn't render the Telegram vector animation.", e);
        } finally {
            frame.recycle();
        }
        return duration;
    }

    private static void write(File file, byte[] contents) throws IOException {
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(contents);
        }
    }
}
