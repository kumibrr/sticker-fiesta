package dev.stickerfiesta.stickers;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

final class StickerShare {
    private StickerShare() {}

    static File prepare(Context context, File sticker, boolean gif) throws IOException {
        File directory = new File(context.getCacheDir(), "shared-stickers");
        Files.createDirectories(directory.toPath());
        File[] old = directory.listFiles();
        if (old != null) {
            long expiry = System.currentTimeMillis() - 86_400_000L;
            for (File file : old) if (file.lastModified() < expiry) file.delete();
        }
        File output = File.createTempFile("sticker-", gif ? ".gif" : ".webp", directory);
        try {
            if (gif) encodeGif(sticker, output);
            else Files.copy(sticker.toPath(), output.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return output;
        } catch (IOException failure) {
            output.delete();
            throw failure;
        }
    }

    private static void encodeGif(File source, File target) throws IOException {
        File scratch = Files.createTempDirectory(target.getParentFile().getParentFile().toPath(), "gif-").toFile();
        var canvasBitmap = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.ARGB_8888);
        var canvas = new android.graphics.Canvas(canvasBitmap);
        var clear = new android.graphics.Paint();
        clear.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));
        var list = new StringBuilder();
        try {
            AnimatedWebp.frames(Files.readAllBytes(source.toPath()), (bytes, x, y, duration, replace, dispose) -> {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Cancelled");
                var options = new android.graphics.BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
                if (options.outWidth < 1 || options.outHeight < 1 || options.outWidth > 512 - x || options.outHeight > 512 - y)
                    throw new IOException("Invalid frame size");
                var frame = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (frame == null) throw new IOException("Invalid frame");
                int right = x + frame.getWidth(), bottom = y + frame.getHeight();
                if (replace) canvas.drawRect(x, y, right, bottom, clear);
                canvas.drawBitmap(frame, (float) x, (float) y, null);
                frame.recycle();
                File png = File.createTempFile("frame", ".png", scratch);
                try (var stream = new java.io.FileOutputStream(png)) {
                    if (!canvasBitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream))
                        throw new IOException("Invalid frame");
                }
                list.append("file ").append(png.getName()).append("\nduration ").append(duration / 1000.0).append('\n');
                if (dispose) canvas.drawRect(x, y, right, bottom, clear);
            });
            var manifest = new File(scratch, "frames.txt");
            Files.write(manifest.toPath(), list.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var job = com.arthenica.ffmpegkit.FFmpegKit.executeWithArguments(new String[]{
                    "-y", "-f", "concat", "-i", manifest.getPath(), "-filter_complex",
                    "split[a][b];[a]palettegen=stats_mode=single[p];[b][p]paletteuse=new=1",
                    "-fps_mode", "vfr", "-loop", "0", target.getPath()});
            if (!com.arthenica.ffmpegkit.ReturnCode.isSuccess(job.getReturnCode()) || target.length() == 0)
                throw new IOException("GIF conversion failed");
        } finally {
            canvasBitmap.recycle();
            File[] files = scratch.listFiles();
            if (files != null) for (File file : files) file.delete();
            scratch.delete();
        }
    }

    static ClipData clip(Context context, File file) {
        var uri = FileProvider.getUriForFile(context, context.getPackageName() + ".share", file);
        return ClipData.newUri(context.getContentResolver(), "Sticker", uri);
    }

    static void send(Context context, File file, boolean copy) {
        var clip = clip(context, file);
        var uri = clip.getItemAt(0).getUri();
        if (copy) {
            context.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        } else {
            var intent = new Intent(Intent.ACTION_SEND).setType(context.getContentResolver().getType(uri))
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.setClipData(clip);
            context.startActivity(Intent.createChooser(intent, "Share sticker"));
        }
    }
}
