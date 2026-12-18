package dev.stickerfiesta.stickers;

import android.content.ClipDescription;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.inputmethodservice.InputMethodService;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.core.graphics.ColorUtils;
import androidx.core.view.WindowCompat;
import androidx.core.view.inputmethod.EditorInfoCompat;
import androidx.core.view.inputmethod.InputConnectionCompat;
import androidx.core.view.inputmethod.InputContentInfoCompat;

import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight, Material 3 Expressive sticker-only Android keyboard (InputMethodService).
 * Lets users switch in 1 tap from Gboard/any keyboard, pick a pack, tap any sticker to
 * send it into Google Messages, Instagram, Telegram, Discord, Signal, WhatsApp, etc. via
 * InputConnectionCompat.commitContent, and tap the keyboard icon to jump right back.
 */
public final class StickerKeyboardService extends InputMethodService {
    private static final String PREF_SELECTED_PACK = "ime_selected_pack";

    private static final int CACHE_BYTES = (int) Math.min(6L * 1024 * 1024,
            Runtime.getRuntime().maxMemory() / 24);
    private static final LruCache<String, Bitmap> THUMB_CACHE = new LruCache<>(CACHE_BYTES) {
        @Override protected int sizeOf(String key, Bitmap value) {
            return value.getAllocationByteCount();
        }
    };

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ThreadPoolExecutor ioPool;
    private PackStore store;
    private Context themedContext;
    private int lastUiMode;

    private LinearLayout rootLayout;
    private LinearLayout packStrip;
    private GridView stickerGrid;
    private LinearLayout emptyView;
    private StickerGridAdapter gridAdapter;

    private List<PackStore.Source> sources = Collections.emptyList();
    private String selectedPackName = "";
    private int loadRevision;

    private int colorSurface;
    private int colorSurfaceHigh;
    private int colorPrimaryContainer;
    private int colorOnPrimaryContainer;
    private int colorSecondaryContainer;
    private int colorOnSecondaryContainer;
    private int colorTertiaryContainer;
    private int colorOnSurface;
    private int colorOnSurfaceVariant;
    private int[] shapePalette;

    @Override public void onCreate() {
        super.onCreate();
        store = new PackStore(this);
        int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        ioPool = new ThreadPoolExecutor(threads, threads, 20, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        ioPool.allowCoreThreadTimeOut(true);
        selectedPackName = getSharedPreferences("sticker_fiesta_ime", MODE_PRIVATE)
                .getString(PREF_SELECTED_PACK, "");
    }

    @Override public void onDestroy() {
        if (ioPool != null) ioPool.shutdownNow();
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        int mode = newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (mode != lastUiMode) {
            setInputView(onCreateInputView());
            refreshPacks();
        }
    }

    @Override public View onCreateInputView() {
        lastUiMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        themedContext = DynamicColors.wrapContextIfAvailable(
                new ContextThemeWrapper(this, R.style.StickerFiestaTheme));
        resolveColors();
        styleNavigationBar();

        rootLayout = new LinearLayout(themedContext);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(colorSurface);
        rootLayout.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Top bar: 1-tap Back-to-Keyboard button + horizontal expressive pack strip + Open App button.
        LinearLayout topBar = new LinearLayout(themedContext);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(10), dp(8), dp(10), dp(8));
        topBar.setBackgroundColor(colorSurface);

        View backKeyboardBtn = topActionButton(
                R.drawable.ic_keyboard, "Switch back to keyboard",
                colorPrimaryContainer, colorOnPrimaryContainer,
                this::switchBackToTypingKeyboard, this::showKeyboardPicker);
        topBar.addView(backKeyboardBtn, new LinearLayout.LayoutParams(dp(44), dp(44)));

        HorizontalScrollView stripScroll = new HorizontalScrollView(themedContext);
        stripScroll.setHorizontalScrollBarEnabled(false);
        stripScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        packStrip = new LinearLayout(themedContext);
        packStrip.setOrientation(LinearLayout.HORIZONTAL);
        packStrip.setGravity(Gravity.CENTER_VERTICAL);
        packStrip.setPadding(dp(6), 0, dp(6), 0);
        stripScroll.addView(packStrip, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams stripLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        stripLp.setMarginStart(dp(6));
        stripLp.setMarginEnd(dp(6));
        topBar.addView(stripScroll, stripLp);

        View openAppBtn = topActionButton(
                R.drawable.ic_add, "Open Sticker Fiesta",
                colorSecondaryContainer, colorOnSecondaryContainer,
                this::openMainApp, null);
        topBar.addView(openAppBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));
        rootLayout.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(60)));

        // Subtle rounded divider strip separating pack bar from stickers.
        View divider = new View(themedContext);
        divider.setBackgroundColor(ColorUtils.setAlphaComponent(colorOnSurfaceVariant, 28));
        rootLayout.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));

        // Main content container (252dp comfortable keyboard body height).
        FrameLayout body = new FrameLayout(themedContext);
        body.setBackgroundColor(colorSurface);

        stickerGrid = new GridView(themedContext);
        stickerGrid.setNumColumns(4);
        stickerGrid.setVerticalSpacing(dp(8));
        stickerGrid.setHorizontalSpacing(dp(8));
        stickerGrid.setPadding(dp(12), dp(10), dp(12), dp(12));
        stickerGrid.setClipToPadding(false);
        stickerGrid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        stickerGrid.setSelector(android.R.color.transparent);
        gridAdapter = new StickerGridAdapter();
        stickerGrid.setAdapter(gridAdapter);
        body.addView(stickerGrid, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyView = buildEmptyView();
        emptyView.setVisibility(View.GONE);
        body.addView(emptyView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        rootLayout.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(256)));

        return rootLayout;
    }

    @Override public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        styleNavigationBar();
        refreshPacks();
    }

    private void resolveColors() {
        colorSurface = attrColor(com.google.android.material.R.attr.colorSurface, Color.rgb(255, 251, 242));
        colorSurfaceHigh = attrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.rgb(239, 227, 200));
        colorPrimaryContainer = attrColor(com.google.android.material.R.attr.colorPrimaryContainer, Color.rgb(235, 222, 255));
        colorOnPrimaryContainer = attrColor(com.google.android.material.R.attr.colorOnPrimaryContainer, Color.rgb(51, 27, 18));
        colorSecondaryContainer = attrColor(com.google.android.material.R.attr.colorSecondaryContainer, Color.rgb(255, 242, 198));
        colorOnSecondaryContainer = attrColor(com.google.android.material.R.attr.colorOnSecondaryContainer, Color.rgb(51, 27, 18));
        colorTertiaryContainer = attrColor(com.google.android.material.R.attr.colorTertiaryContainer, Color.rgb(255, 217, 230));
        colorOnSurface = attrColor(com.google.android.material.R.attr.colorOnSurface, Color.rgb(40, 24, 17));
        colorOnSurfaceVariant = attrColor(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(102, 82, 70));
        shapePalette = new int[]{
                colorPrimaryContainer,
                colorTertiaryContainer,
                colorSecondaryContainer,
                ColorUtils.blendARGB(colorPrimaryContainer, colorTertiaryContainer, 0.5f),
                ColorUtils.blendARGB(colorSecondaryContainer, colorPrimaryContainer, 0.45f),
                ColorUtils.blendARGB(colorTertiaryContainer, colorSecondaryContainer, 0.5f),
        };
    }

    private void styleNavigationBar() {
        Window window = getWindow() == null ? null : getWindow().getWindow();
        if (window == null) return;
        window.setNavigationBarColor(colorSurface);
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        var controller = WindowCompat.getInsetsController(window, window.getDecorView());
        if (controller != null) controller.setAppearanceLightNavigationBars(!night);
    }

    private int attrColor(int attr, int fallback) {
        return MaterialColors.getColor(themedContext, attr, fallback);
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private View topActionButton(int iconRes, String description, int bgColor, int fgColor,
                                 Runnable onClick, Runnable onLongClick) {
        FrameLayout box = new FrameLayout(themedContext);
        box.setContentDescription(description);
        box.setClickable(true);
        box.setFocusable(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(16));
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(dp(16));
        int ripple = ColorUtils.setAlphaComponent(fgColor, 38);
        box.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), bg, mask));
        ImageView icon = new ImageView(themedContext);
        icon.setImageResource(iconRes);
        icon.setColorFilter(fgColor);
        box.addView(icon, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
        box.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            onClick.run();
        });
        if (onLongClick != null) {
            box.setOnLongClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                onLongClick.run();
                return true;
            });
        }
        return box;
    }

    private LinearLayout buildEmptyView() {
        LinearLayout col = new LinearLayout(themedContext);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        col.setPadding(dp(24), dp(16), dp(24), dp(16));

        ImageView panda = new ImageView(themedContext);
        panda.setImageResource(R.drawable.party_panda);
        col.addView(panda, new LinearLayout.LayoutParams(dp(64), dp(64)));

        TextView title = new TextView(themedContext);
        title.setText("No sticker packs yet");
        title.setTextColor(colorOnSurface);
        title.setTextSize(16);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(-2, -2);
        titleLp.topMargin = dp(10);
        col.addView(title, titleLp);

        TextView button = new TextView(themedContext);
        button.setText("Open Sticker Fiesta");
        button.setTextColor(colorOnPrimaryContainer);
        button.setTextSize(14);
        button.setTypeface(null, android.graphics.Typeface.BOLD);
        button.setPadding(dp(20), dp(10), dp(20), dp(10));
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(colorPrimaryContainer);
        pill.setCornerRadius(dp(20));
        button.setBackground(pill);
        button.setOnClickListener(v -> openMainApp());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(-2, -2);
        btnLp.topMargin = dp(12);
        col.addView(button, btnLp);
        return col;
    }

    private void switchBackToTypingKeyboard() {
        if (Build.VERSION.SDK_INT >= 28) {
            if (switchToPreviousInputMethod()) return;
            if (switchToNextInputMethod(false)) return;
        }
        showKeyboardPicker();
    }

    private void showKeyboardPicker() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.showInputMethodPicker();
    }

    private void openMainApp() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
    }

    private void refreshPacks() {
        final int rev = ++loadRevision;
        ioPool.execute(() -> {
            var snapshot = store.snapshot();
            List<PackStore.Source> ready = new ArrayList<>();
            for (PackStore.Source source : snapshot.sources()) {
                if (!source.packs().isEmpty()) ready.add(source);
            }
            List<String> order = SyncEngine.savedPackOrder(this);
            var unified = PackOrder.mergeAndSort(
                    ready,
                    PackStore.Source::name,
                    PackStore.Source::title,
                    s -> !s.packs().isEmpty(),
                    Collections.emptyList(),
                    order);
            List<PackStore.Source> sorted = new ArrayList<>(unified.size());
            for (var item : unified) {
                if (!item.isPending()) sorted.add(item.ready());
            }
            mainHandler.post(() -> {
                if (rev != loadRevision || rootLayout == null) return;
                sources = sorted;
                if (sources.isEmpty()) {
                    packStrip.removeAllViews();
                    gridAdapter.setPack(null);
                    stickerGrid.setVisibility(View.GONE);
                    emptyView.setVisibility(View.VISIBLE);
                    return;
                }
                emptyView.setVisibility(View.GONE);
                stickerGrid.setVisibility(View.VISIBLE);
                PackStore.Source selected = findSelectedPack();
                if (selected == null) {
                    selected = sources.get(0);
                    selectedPackName = selected.name();
                }
                rebuildPackStrip();
                gridAdapter.setPack(selected);
            });
        });
    }

    private PackStore.Source findSelectedPack() {
        for (PackStore.Source source : sources) {
            if (source.name().equals(selectedPackName)) return source;
        }
        return null;
    }

    private void selectPack(PackStore.Source source) {
        if (source.name().equals(selectedPackName)) return;
        selectedPackName = source.name();
        getSharedPreferences("sticker_fiesta_ime", MODE_PRIVATE)
                .edit().putString(PREF_SELECTED_PACK, selectedPackName).apply();
        rebuildPackStrip();
        gridAdapter.setPack(source);
        stickerGrid.setSelection(0);
    }

    private void rebuildPackStrip() {
        packStrip.removeAllViews();
        for (int i = 0; i < sources.size(); i++) {
            PackStore.Source source = sources.get(i);
            boolean active = source.name().equals(selectedPackName);
            int shapeIdx = ExpressiveShapes.indexForKey(source.name());
            int tint = active
                    ? shapePalette[Math.floorMod(i, shapePalette.length)]
                    : colorSurfaceHigh;

            FrameLayout tab = new FrameLayout(themedContext);
            tab.setContentDescription(source.title());
            tab.setPadding(dp(2), dp(2), dp(2), dp(2));
            if (active) {
                GradientDrawable ring = new GradientDrawable();
                ring.setColor(Color.TRANSPARENT);
                ring.setStroke(dp(2), colorOnPrimaryContainer);
                ring.setCornerRadius(dp(16));
                tab.setBackground(ring);
            }

            var shape = new ExpressiveShapes.ShapeClipLayout(themedContext, shapeIdx, tint);
            ImageView icon = new ImageView(themedContext);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            icon.setPadding(dp(5), dp(5), dp(5), dp(5));
            shape.addView(icon, new FrameLayout.LayoutParams(-1, -1));
            tab.addView(shape, new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER));
            tab.setScaleX(active ? 1.0f : 0.90f);
            tab.setScaleY(active ? 1.0f : 0.90f);
            tab.setAlpha(active ? 1.0f : 0.78f);

            File preview = firstStickerFile(source);
            if (preview != null) loadThumb(icon, preview);
            else icon.setImageResource(R.drawable.party_panda);

            tab.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                selectPack(source);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(46), dp(46));
            if (i > 0) lp.setMarginStart(dp(6));
            packStrip.addView(tab, lp);
        }
    }

    private File firstStickerFile(PackStore.Source source) {
        for (PackStore.Pack pack : source.packs()) {
            for (PackStore.Sticker sticker : pack.stickers()) {
                try {
                    File file = store.asset(source.name(), sticker.file());
                    if (file.isFile()) return file;
                } catch (IllegalArgumentException ignored) {}
            }
        }
        return null;
    }

    private void loadThumb(ImageView view, File file) {
        String key = file.getPath();
        view.setTag(key);
        Bitmap cached = THUMB_CACHE.get(key);
        if (cached != null) {
            view.setImageBitmap(cached);
            return;
        }
        view.setImageDrawable(null);
        ioPool.execute(() -> {
            Bitmap decoded = THUMB_CACHE.get(key);
            if (decoded == null) {
                decoded = decodeThumb(key);
                if (decoded != null) THUMB_CACHE.put(key, decoded);
            }
            Bitmap result = decoded;
            if (result != null) {
                mainHandler.post(() -> {
                    if (key.equals(view.getTag())) view.setImageBitmap(result);
                });
            }
        });
    }

    private static Bitmap decodeThumb(String path) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, opts);
        int longest = Math.max(opts.outWidth, opts.outHeight);
        if (longest <= 0) return null;
        int sample = 1;
        while (longest / (sample * 2) >= 144) sample *= 2;
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = sample;
        return BitmapFactory.decodeFile(path, opts);
    }

    private void sendSticker(PackStore.Source source, PackStore.Sticker sticker, boolean animated, View tappedView) {
        tappedView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        tappedView.animate().scaleX(0.86f).scaleY(0.86f).setDuration(75)
                .withEndAction(() -> tappedView.animate().scaleX(1f).scaleY(1f).setDuration(140).start())
                .start();

        InputConnection ic = getCurrentInputConnection();
        EditorInfo editorInfo = getCurrentInputEditorInfo();
        if (ic == null || editorInfo == null) return;

        String[] supported = EditorInfoCompat.getContentMimeTypes(editorInfo);
        String targetMime = chooseTargetMime(supported, animated);
        if (targetMime == null) {
            Toast.makeText(this, "This app field doesn’t accept stickers.", Toast.LENGTH_SHORT).show();
            return;
        }

        File assetFile;
        try {
            assetFile = store.asset(source.name(), sticker.file());
        } catch (IllegalArgumentException error) {
            return;
        }
        if (!assetFile.isFile()) return;

        String label = TextUtils.isEmpty(sticker.emoji()) ? source.title() : sticker.emoji() + " " + source.title();
        if ("image/webp".equals(targetMime)) {
            commitFile(ic, editorInfo, assetFile, "image/webp", label);
            return;
        }

        ioPool.execute(() -> {
            try {
                File converted = prepareConvertedSticker(assetFile, targetMime);
                mainHandler.post(() -> {
                    InputConnection liveIc = getCurrentInputConnection();
                    EditorInfo liveEditor = getCurrentInputEditorInfo();
                    if (liveIc != null && liveEditor != null) {
                        commitFile(liveIc, liveEditor, converted, targetMime, label);
                    }
                });
            } catch (IOException error) {
                mainHandler.post(() -> Toast.makeText(
                        this, "Couldn’t send sticker here.", Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void commitFile(InputConnection ic, EditorInfo editorInfo, File file, String mime, String label) {
        Uri uri;
        try {
            uri = FileProvider.getUriForFile(this, getPackageName() + ".share", file);
        } catch (IllegalArgumentException error) {
            Toast.makeText(this, "Couldn’t share sticker.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!TextUtils.isEmpty(editorInfo.packageName)) {
            try {
                grantUriPermission(editorInfo.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {}
        }
        InputContentInfoCompat contentInfo = new InputContentInfoCompat(
                uri, new ClipDescription(label, new String[]{mime}), null);
        boolean sent = InputConnectionCompat.commitContent(
                ic, editorInfo, contentInfo,
                InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null);
        if (!sent) {
            Toast.makeText(this, "This app didn’t accept the sticker.", Toast.LENGTH_SHORT).show();
        }
    }

    private File prepareConvertedSticker(File webpFile, String targetMime) throws IOException {
        File cacheDir = new File(getCacheDir(), "shared-stickers");
        Files.createDirectories(cacheDir.toPath());
        String baseName = webpFile.getName().replaceAll("[^a-zA-Z0-9._-]", "_");
        if ("image/gif".equals(targetMime)) {
            File cached = new File(cacheDir, "ime-" + baseName + ".gif");
            if (cached.isFile() && cached.length() > 0) return cached;
            File created = StickerShare.prepare(this, webpFile, true);
            if (!created.renameTo(cached)) return created;
            return cached;
        }
        File cachedPng = new File(cacheDir, "ime-" + baseName + ".png");
        if (cachedPng.isFile() && cachedPng.length() > 0) return cachedPng;
        Bitmap bitmap = BitmapFactory.decodeFile(webpFile.getPath());
        if (bitmap == null) throw new IOException("Could not decode sticker");
        try (FileOutputStream out = new FileOutputStream(cachedPng)) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw new IOException("Could not encode PNG");
            }
        } finally {
            bitmap.recycle();
        }
        return cachedPng;
    }

    static String chooseTargetMime(String[] supported, boolean animated) {
        if (supported == null || supported.length == 0) return null;
        boolean webp = false, gif = false, png = false;
        for (String raw : supported) {
            if (raw == null) continue;
            String mime = raw.trim().toLowerCase(Locale.ROOT);
            if (mime.equals("*/*") || mime.equals("image/*") || mime.equals("image/webp")) webp = true;
            if (mime.equals("*/*") || mime.equals("image/*") || mime.equals("image/gif")) gif = true;
            if (mime.equals("*/*") || mime.equals("image/*") || mime.equals("image/png")) png = true;
        }
        if (webp) return "image/webp";
        if (animated && gif) return "image/gif";
        if (png) return "image/png";
        if (gif) return "image/gif";
        return null;
    }

    private final class StickerGridAdapter extends BaseAdapter {
        private PackStore.Source pack;
        private List<PackStore.Sticker> stickers = Collections.emptyList();
        private boolean animated;

        void setPack(PackStore.Source source) {
            this.pack = source;
            this.stickers = source == null ? Collections.emptyList() : source.originalStickers();
            this.animated = source != null && !source.packs().isEmpty() && source.packs().get(0).animated();
            notifyDataSetChanged();
        }

        @Override public int getCount() {
            return stickers.size();
        }

        @Override public PackStore.Sticker getItem(int position) {
            return stickers.get(position);
        }

        @Override public long getItemId(int position) {
            return position;
        }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            FrameLayout cell;
            ImageView image;
            if (convertView instanceof FrameLayout existing && existing.getChildCount() > 0
                    && existing.getChildAt(0) instanceof ImageView img) {
                cell = existing;
                image = img;
            } else {
                cell = new FrameLayout(themedContext);
                int size = dp(80);
                cell.setLayoutParams(new GridView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, size));
                cell.setPadding(dp(4), dp(4), dp(4), dp(4));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(Color.TRANSPARENT);
                bg.setCornerRadius(dp(18));
                GradientDrawable mask = new GradientDrawable();
                mask.setColor(Color.WHITE);
                mask.setCornerRadius(dp(18));
                int ripple = ColorUtils.setAlphaComponent(colorOnSurface, 26);
                cell.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), bg, mask));
                image = new ImageView(themedContext);
                image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                cell.addView(image, new FrameLayout.LayoutParams(-1, -1));
            }
            PackStore.Source currentPack = pack;
            PackStore.Sticker sticker = stickers.get(position);
            if (currentPack != null) {
                try {
                    File file = store.asset(currentPack.name(), sticker.file());
                    loadThumb(image, file);
                } catch (IllegalArgumentException ignored) {
                    image.setImageDrawable(null);
                }
                cell.setContentDescription(TextUtils.isEmpty(sticker.emoji())
                        ? "Send sticker" : "Send " + sticker.emoji() + " sticker");
                cell.setOnClickListener(v -> sendSticker(currentPack, sticker, animated, image));
            }
            return cell;
        }
    }
}
