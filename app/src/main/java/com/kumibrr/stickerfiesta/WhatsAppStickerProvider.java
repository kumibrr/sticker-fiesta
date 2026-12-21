package com.kumibrr.stickerfiesta;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class WhatsAppStickerProvider extends ContentProvider {
    static final String IMPORT_ACTION = "com.whatsapp.intent.action.ENABLE_STICKER_PACK";

    private static final Pattern PACK_ID = Pattern.compile("(" + PackStore.SOURCE_NAME + ")-(static|animated)-[1-9][0-9]*");

    private static final String[] PACK_COLUMNS = {
            "sticker_pack_identifier", "sticker_pack_name", "sticker_pack_publisher",
            "sticker_pack_icon", "android_play_store_link", "ios_app_download_link",
            "sticker_pack_publisher_email", "sticker_pack_publisher_website",
            "sticker_pack_privacy_policy_website", "sticker_pack_license_agreement_website",
            "image_data_version", "whatsapp_will_not_cache_stickers", "animated_sticker_pack"
    };
    private static final String[] STICKER_COLUMNS = {
            "sticker_file_name", "sticker_emoji", "sticker_accessibility_text"
    };

    static String authority(Context context) {
        return context.getPackageName() + ".stickers";
    }

    static Uri baseUri(Context context) {
        return new Uri.Builder().scheme("content").authority(authority(context)).build();
    }

    private PackStore store;

    @Override public boolean onCreate() {
        store = new PackStore(getContext());
        return true;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        List<String> path = uri.getPathSegments();
        MatrixCursor cursor;
        if (path.size() == 1 && path.get(0).equals("metadata")) {
            cursor = new MatrixCursor(PACK_COLUMNS);
            for (PackStore.Source source : store.list()) {
                for (PackStore.Pack pack : source.packs()) {
                    addPack(cursor, pack);
                }
            }
        } else if (path.size() == 2 && path.get(0).equals("metadata")) {
            cursor = new MatrixCursor(PACK_COLUMNS, 1);
            PackStore.Pack pack = findPack(path.get(1));
            if (pack != null) {
                addPack(cursor, pack);
            }
        } else if (path.size() == 2 && path.get(0).equals("stickers")) {
            PackStore.Pack pack = findPack(path.get(1));
            cursor = new MatrixCursor(STICKER_COLUMNS, pack == null ? 0 : pack.stickers().size());
            if (pack != null) {
                for (PackStore.Sticker sticker : pack.stickers()) {
                    cursor.addRow(new Object[]{sticker.file(), sticker.emoji(), ""});
                }
            }
        } else {
            throw new IllegalArgumentException("Unknown sticker provider path");
        }
        cursor.setNotificationUri(getContext().getContentResolver(), uri);
        return cursor;
    }

    @Override public String getType(Uri uri) {
        List<String> path = uri.getPathSegments();
        if (path.isEmpty()) {
            return null;
        }
        String suffix = "/vnd." + authority(getContext()) + "." + path.get(0);
        if (path.get(0).equals("metadata")) {
            if (path.size() == 1) return "vnd.android.cursor.dir" + suffix;
            if (path.size() == 2) return "vnd.android.cursor.item" + suffix;
        }
        if (path.size() == 2 && path.get(0).equals("stickers")) {
            return "vnd.android.cursor.dir" + suffix;
        }
        if (path.size() == 3 && path.get(0).equals("stickers_asset")) {
            if (path.get(2).endsWith(".png")) return "image/png";
            if (path.get(2).endsWith(".webp")) return "image/webp";
        }
        return null;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolveAsset(uri, mode), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        ParcelFileDescriptor descriptor = openFile(uri, mode);
        return new AssetFileDescriptor(descriptor, 0, descriptor.getStatSize());
    }

    private File resolveAsset(Uri uri, String mode) throws FileNotFoundException {
        List<String> path = uri.getPathSegments();
        if (!mode.equals("r") || path.size() != 3 || !path.get(0).equals("stickers_asset")) {
            throw new FileNotFoundException("Unknown sticker asset");
        }
        String name = sourceName(path.get(1));
        if (name == null) {
            throw new FileNotFoundException("Unknown sticker pack");
        }
        try {
            // Content-addressed files also satisfy a read from a previous metadata query during a sync.
            return store.asset(name, path.get(2));
        } catch (IllegalArgumentException invalidName) {
            throw new FileNotFoundException("Unknown sticker file");
        }
    }

    private PackStore.Pack findPack(String id) {
        String name = sourceName(id);
        if (name == null) {
            return null;
        }
        PackStore.Source source = store.find(name);
        if (source != null) {
            for (PackStore.Pack pack : source.packs()) {
                if (pack.id().equals(id)) {
                    return pack;
                }
            }
        }
        return null;
    }

    private static String sourceName(String id) {
        Matcher matcher = PACK_ID.matcher(id);
        return matcher.matches() ? matcher.group(1) : null;
    }

    private static final String ANDROID_PLAY_STORE_LINK =
            "https://play.google.com/store/apps/details?id=com.kumibrr.stickerfiesta";
    private static final String IOS_APP_DOWNLOAD_LINK =
            "https://apps.apple.com/app/id6846768973";

    private static void addPack(MatrixCursor cursor, PackStore.Pack pack) {
        cursor.addRow(new Object[]{
                pack.id(), pack.title(), pack.publisher(), pack.tray(),
                ANDROID_PLAY_STORE_LINK, IOS_APP_DOWNLOAD_LINK, "", "", "", "",
                pack.version(), 0, pack.animated() ? 1 : 0
        });
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Read-only sticker provider");
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only sticker provider");
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only sticker provider");
    }
}
