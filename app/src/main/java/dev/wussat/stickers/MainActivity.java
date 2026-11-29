package dev.wussat.stickers;

import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.IntentCompat;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.bottomsheet.BottomSheetDragHandleView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class MainActivity extends AppCompatActivity {
    private static final String STATE_IMPORT_PROVIDER = "pendingImportProvider";
    private static final String PACK_MIME = "application/vnd.stickerfiesta.pack+json";
    private static final String[] CLIENTS = {"com.whatsapp", "com.whatsapp.w4b"};

    private record ExportTarget(String id, String label, String description, String targetHint, boolean needsTarget) {}
    private record PendingFile(Uri uri, String provider) {}

    private static final ExportTarget[] EXTRA_DESTINATIONS = {
            new ExportTarget("whatsapp", "WhatsApp (.wastickers)", "Split pack archive for Sticker Maker", "", false),
            new ExportTarget("imessage", "Apple Messages (Xcode Catalog)", "Ordered .xcstickers catalog ZIP", "", false),
            new ExportTarget("line", "LINE Static (Creators Market ZIP)", "Static PNG bundle (8, 16, 24, 32, or 40)", "", false),
            new ExportTarget("line-animated", "LINE Animated (APNG ZIP)", "Animated APNG bundle (8, 16, or 24)", "", false),
            new ExportTarget("slack", "Slack (Emoji Artwork ZIP)", "128×128 PNG/GIF custom emoji artwork", "", false),
            new ExportTarget("slack-api", "Slack Enterprise (Admin API)", "Publish hosted emoji via admin.emoji.add", "https://art.example.com/my-pack", true),
            new ExportTarget("teams", "Microsoft Teams (Emoji ZIP)", "128×128 PNG/GIF custom emoji artwork", "", false),
            new ExportTarget("teams-api", "Microsoft Teams (Graph Beta API)", "Upload tenant custom emoji directly", "emoji_prefix", true),
            new ExportTarget("giphy", "GIPHY (Upload Artwork ZIP)", "512×512 GIF artwork for GIPHY upload", "", false),
            new ExportTarget("giphy-api", "GIPHY (Direct Upload API)", "Upload animated stickers to GIPHY", "tag1,tag2 (or -)", true),
            new ExportTarget("viber", "Viber (Artwork ZIP)", "490×490 PNG artwork in batches of 24", "", false),
            new ExportTarget("kakao", "KakaoTalk (Artwork ZIP)", "360×360 PNG artwork for Emoticon Studio", "", false),
            new ExportTarget("wechat", "WeChat / Weixin (Artwork ZIP)", "240×240 PNG artwork in batches of 24", "", false),
            new ExportTarget("snapchat", "Snapchat (Sticker Artwork ZIP)", "512×512 static PNGs for Scissors", "", false),
            new ExportTarget("instagram", "Instagram (Cutout Artwork ZIP)", "512×512 static PNGs for Stories & Reels", "", false),
            new ExportTarget("tiktok", "TikTok (DM Sticker ZIP)", "512×512 PNG/GIF artwork for TikTok DMs", "", false),
            new ExportTarget("google-messages", "Google Messages (Photomoji ZIP)", "512×512 static PNGs for Photomoji", "", false),
            new ExportTarget("files", "Portable Backup (ZIP)", "Original artwork, cover, and manifest", "", false),
    };

    private final BroadcastReceiver updated = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            renderLibrary();
        }
    };

    private PackStore store;
    private TextView heroSubtitle;
    private MaterialButton connectButton;
    private MaterialButton syncAllButton;
    private TextView sectionCount;
    private LinearLayout library;
    private LinearProgressIndicator progress;
    private MaterialCardView statusBanner;
    private TextView operationStatus;
    private boolean busy;
    private final ArrayDeque<PendingFile> pendingPackFiles = new ArrayDeque<>();
    private String pendingImportProvider = "files";
    private final ActivityResultLauncher<Intent> whatsAppImportLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), this::handleWhatsAppImportResult);
    private final ActivityResultLauncher<Intent> packFileLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                Intent data = result.getData();
                if (result.getResultCode() == RESULT_OK && data != null) {
                    importPackFile(data.getData(), pendingImportProvider);
                }
            });
    private final ExecutorService authExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService previewExecutor = Executors.newSingleThreadExecutor();
    private volatile Object galleryRevision;
    private Future<?> authPollTask;
    private AlertDialog authWaitDialog;
    private BottomSheetDialog activeSheet;

    @Override public void onCreate(Bundle state) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(state);
        if (state != null) pendingImportProvider = state.getString(STATE_IMPORT_PROVIDER, "files");
        store = new PackStore(this);
        createScreen();
        if (state == null) receiveIntent(getIntent());
        SyncJob.schedule(this);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString(STATE_IMPORT_PROVIDER, pendingImportProvider);
    }

    @Override protected void onDestroy() {
        cancelTelegramSignIn();
        dismissActiveSheet();
        authExecutor.shutdownNow();
        previewExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(SyncEngine.CHANGED);
        ContextCompat.registerReceiver(this, updated, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        renderLibrary();
    }

    @Override protected void onStop() {
        unregisterReceiver(updated);
        super.onStop();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        receiveIntent(intent);
    }

    private void createScreen() {
        int surface = color(com.google.android.material.R.attr.colorSurface, Color.rgb(244, 247, 245));
        int onSurface = color(com.google.android.material.R.attr.colorOnSurface, Color.rgb(20, 30, 26));
        int onSurfaceVariant = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        int primary = color(androidx.appcompat.R.attr.colorPrimary, Color.rgb(19, 108, 84));
        int onPrimary = color(com.google.android.material.R.attr.colorOnPrimary, Color.WHITE);
        int primaryContainer = color(com.google.android.material.R.attr.colorPrimaryContainer, Color.rgb(169, 242, 212));
        int onPrimaryContainer = color(com.google.android.material.R.attr.colorOnPrimaryContainer, Color.rgb(0, 33, 22));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(surface);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var system = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(system.left, system.top, system.right, system.bottom);
            }
            return insets;
        });

        LinearLayout page = column();
        page.setPadding(dp(18), dp(14), dp(18), dp(28));
        scroll.addView(page);
        setContentView(scroll);

        // Top Expressive Brand Header
        LinearLayout topBar = row();
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_wussat);
        logo.setContentDescription(null);
        topBar.addView(logo, new LinearLayout.LayoutParams(dp(36), dp(36)));
        TextView brand = styledText("Sticker Fiesta", 24, onSurface, true);
        addWeighted(topBar, brand, 10);
        syncAllButton = tonalButton("Sync all", this::syncAll);
        topBar.addView(syncAllButton);
        page.addView(topBar);

        // Simple Gallery Showcase Hero Card with "Connect to providers"
        MaterialCardView hero = surfaceCard(primary, Color.TRANSPARENT, 28);
        LinearLayout heroBody = column();
        heroBody.setPadding(dp(20), dp(18), dp(20), dp(18));

        TextView heroTitle = styledText("Sticker Gallery", 20, onPrimary, true);
        heroBody.addView(heroTitle);

        heroSubtitle = styledText(
                "Get & send sticker packs across WhatsApp, Telegram, Signal, Discord & more.",
                14, onPrimary, false);
        heroSubtitle.setAlpha(0.88f);
        addFull(heroBody, heroSubtitle, 4);

        connectButton = new MaterialButton(this);
        connectButton.setText("Connect to providers");
        connectButton.setAllCaps(false);
        connectButton.setTextSize(15);
        connectButton.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        connectButton.setCornerRadius(dp(999));
        connectButton.setInsetTop(0);
        connectButton.setInsetBottom(0);
        connectButton.setMinHeight(dp(48));
        connectButton.setBackgroundTintList(ColorStateList.valueOf(primaryContainer));
        connectButton.setTextColor(onPrimaryContainer);
        connectButton.setPadding(dp(20), dp(10), dp(20), dp(10));
        connectButton.setOnClickListener(v -> showProvidersSheet());

        LinearLayout heroActions = row();
        heroActions.addView(connectButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addFull(heroBody, heroActions, 14);

        hero.addView(heroBody);
        addFull(page, hero, 14);

        // Expressive Material 3 Progress Indicator + Tonal Status Banner
        progress = new LinearProgressIndicator(this);
        progress.setIndeterminate(true);
        progress.setTrackCornerRadius(dp(999));
        progress.setVisibility(View.GONE);
        addFull(page, progress, 12);

        statusBanner = surfaceCard(
                color(com.google.android.material.R.attr.colorSecondaryContainer, Color.rgb(205, 232, 219)),
                Color.TRANSPARENT, 16);
        statusBanner.setVisibility(View.GONE);
        operationStatus = styledText("", 14,
                color(com.google.android.material.R.attr.colorOnSecondaryContainer, onSurface), false);
        operationStatus.setPadding(dp(14), dp(10), dp(14), dp(10));
        operationStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusBanner.addView(operationStatus);
        addFull(page, statusBanner, 10);

        // Sticker Packs Section Header
        LinearLayout sectionHeader = row();
        addWeighted(sectionHeader, styledText("Your sticker packs", 18, onSurface, true), 0);
        sectionCount = styledText("", 13, onSurfaceVariant, true);
        sectionHeader.addView(sectionCount);
        addFull(page, sectionHeader, 20);

        // Gallery Showcase Packs List
        library = column();
        addFull(page, library, 10);
    }

    private void renderLibrary() {
        var sources = store.list();
        SyncEngine.Session session = SyncEngine.session(this);
        boolean telegramConnected = session != null;

        if (telegramConnected) {
            heroSubtitle.setText("WhatsApp ready · Telegram signed in as " + session.displayName() + " · Get & send anywhere.");
        } else {
            heroSubtitle.setText("Get & send sticker packs across WhatsApp, Telegram, Signal, Discord & more.");
        }
        connectButton.setEnabled(!busy);

        boolean hasTrackedTelegram = sources.stream().anyMatch(source -> !source.isFile());
        syncAllButton.setVisibility(hasTrackedTelegram ? View.VISIBLE : View.GONE);
        syncAllButton.setEnabled(!busy && telegramConnected && hasTrackedTelegram);

        sectionCount.setText(sources.isEmpty() ? "" : sources.size() + (sources.size() == 1 ? " pack" : " packs"));

        galleryRevision = new Object();
        library.removeAllViews();
        if (sources.isEmpty()) {
            renderEmptyState();
            return;
        }

        for (int i = 0; i < sources.size(); i++) {
            renderGalleryCard(sources.get(i), i > 0 ? 14 : 0);
        }
    }

    private void renderEmptyState() {
        int cardBg = color(com.google.android.material.R.attr.colorSurfaceContainerLowest, Color.WHITE);
        int outline = color(com.google.android.material.R.attr.colorOutlineVariant, Color.rgb(197, 211, 203));
        int onSurface = color(com.google.android.material.R.attr.colorOnSurface, Color.rgb(20, 30, 26));
        int onSurfaceVariant = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));

        MaterialCardView empty = surfaceCard(cardBg, outline, 24);
        LinearLayout body = column();
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.setPadding(dp(24), dp(28), dp(24), dp(24));

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_wussat);
        icon.setAlpha(0.9f);
        body.addView(icon, new LinearLayout.LayoutParams(dp(48), dp(48)));

        TextView title = styledText("No sticker packs yet", 18, onSurface, true);
        title.setGravity(Gravity.CENTER);
        addFull(body, title, 12);

        TextView subtitle = styledText(
                "Connect to providers to get packs from WhatsApp, Telegram, Signal, Discord, Matrix, or archives — and send them anywhere.",
                14, onSurfaceVariant, false);
        subtitle.setGravity(Gravity.CENTER);
        addFull(body, subtitle, 6);

        LinearLayout actionRow = row();
        actionRow.setGravity(Gravity.CENTER);
        MaterialButton emptyConnect = filledButton("Connect to providers", this::showProvidersSheet);
        emptyConnect.setEnabled(!busy);
        actionRow.addView(emptyConnect);
        addFull(body, actionRow, 16);

        empty.addView(body);
        library.addView(empty, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void renderGalleryCard(PackStore.Source source, int topMarginDp) {
        int cardBg = color(com.google.android.material.R.attr.colorSurfaceContainerLowest, Color.WHITE);
        int outline = color(com.google.android.material.R.attr.colorOutlineVariant, Color.rgb(197, 211, 203));
        int mosaicBg = color(com.google.android.material.R.attr.colorSurfaceContainerLow, Color.rgb(236, 242, 238));
        int onSurface = color(com.google.android.material.R.attr.colorOnSurface, Color.rgb(20, 30, 26));
        int onSurfaceVariant = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        int errorBg = color(com.google.android.material.R.attr.colorErrorContainer, Color.rgb(255, 218, 214));
        int onErrorBg = color(com.google.android.material.R.attr.colorOnErrorContainer, Color.rgb(147, 0, 10));

        MaterialCardView card = surfaceCard(cardBg, outline, 24);
        LinearLayout body = column();
        body.setPadding(dp(16), dp(14), dp(16), dp(14));

        // Card Header: Pack Title + Count/Type + Overflow Menu
        LinearLayout headerRow = row();
        LinearLayout titleCol = column();
        TextView heading = styledText(source.title(), 18, onSurface, true);
        heading.setMaxLines(2);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(heading);

        int totalStickers = source.stickerCount();
        boolean animated = false;
        for (PackStore.Pack pack : source.packs()) {
            animated |= pack.animated();
        }
        String countMeta;
        if (source.packs().isEmpty()) {
            countMeta = source.error().isEmpty() ? "Waiting for first sync" : "Needs attention";
        } else {
            String kind = animated ? "Animated" : "Static";
            countMeta = source.packs().size() > 1
                    ? totalStickers + " stickers · " + source.packs().size() + " parts · " + kind
                    : totalStickers + " stickers · " + kind;
        }
        addFull(titleCol, styledText(countMeta, 13, onSurfaceVariant, false), 2);
        addWeighted(headerRow, titleCol, 0);

        MaterialButton overflow = tonalButton("⋯", () -> sourceActions(source));
        overflow.setContentDescription("Options for " + source.title());
        overflow.setMinWidth(dp(40));
        overflow.setMinimumWidth(dp(40));
        overflow.setMinHeight(dp(40));
        overflow.setMinimumHeight(dp(40));
        overflow.setPadding(dp(10), dp(4), dp(10), dp(4));
        overflow.setEnabled(!busy);
        headerRow.addView(overflow);
        body.addView(headerRow);

        // 4-Sticker Visual Mosaic Showcase Strip
        List<File> previews = previewFilesFor(source, 4);
        if (!previews.isEmpty()) {
            LinearLayout mosaic = row();
            mosaic.setPadding(dp(8), dp(8), dp(8), dp(8));
            mosaic.setBackground(roundedRect(mosaicBg, 18, Color.TRANSPARENT));

            for (int i = 0; i < 4; i++) {
                LinearLayout tile = column();
                tile.setGravity(Gravity.CENTER);
                tile.setPadding(dp(6), dp(6), dp(6), dp(6));
                if (i < previews.size()) {
                    tile.setBackground(roundedRect(cardBg, 14, Color.TRANSPARENT));
                    ImageView preview = new ImageView(this);
                    preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    loadStickerPreview(preview, previews.get(i));
                    preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    tile.addView(preview, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
                } else {
                    tile.setBackground(roundedRect(Color.TRANSPARENT, 14, Color.TRANSPARENT));
                    View spacer = new View(this);
                    tile.addView(spacer, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
                }
                LinearLayout.LayoutParams tileParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) tileParams.setMarginStart(dp(8));
                mosaic.addView(tile, tileParams);
            }
            addFull(body, mosaic, 12);
        }

        if (!source.error().isEmpty()) {
            TextView errorView = styledText(source.error(), 13, onErrorBg, false);
            errorView.setPadding(dp(12), dp(8), dp(12), dp(8));
            errorView.setBackground(roundedRect(errorBg, 12, Color.TRANSPARENT));
            addFull(body, errorView, 10);
        }

        if (source.retiredParts() > 0) {
            TextView retired = styledText(
                    "Some older parts were replaced. Remove them in WhatsApp if they’re still listed.",
                    13, onSurfaceVariant, false);
            addFull(body, retired, 8);
        }

        // Card Footer: Origin Provider Badge + Universal "Send to…" CTA
        String sourceLabel = "From " + source.providerLabel();
        if (source.checkedAt() != 0) {
            sourceLabel += " · " + DateUtils.getRelativeTimeSpanString(
                    source.checkedAt(), System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS);
        }

        LinearLayout footer = row();
        TextView srcView = styledText(sourceLabel, 12, onSurfaceVariant, false);
        srcView.setMaxLines(1);
        srcView.setEllipsize(TextUtils.TruncateAt.END);
        addWeighted(footer, srcView, 0);

        if (!source.packs().isEmpty()) {
            MaterialButton sendBtn = filledButton("Send to…", () -> showSendToProviderSheet(source));
            sendBtn.setContentDescription("Send " + source.title() + " to a provider");
            sendBtn.setEnabled(!busy);
            LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            btnParams.setMarginStart(dp(10));
            footer.addView(sendBtn, btnParams);
        }
        addFull(body, footer, 12);

        card.addView(body);
        addFull(library, card, topMarginDp);
    }

    private void loadStickerPreview(ImageView preview, File file) {
        Object revision = galleryRevision;
        preview.setTag(file);
        previewExecutor.execute(() -> {
            if (revision != galleryRevision) return;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), options);
            int longestSide = Math.max(options.outWidth, options.outHeight);
            if (longestSide <= 0) return;
            options.inJustDecodeBounds = false;
            options.inSampleSize = previewSampleSize(longestSide);
            var bitmap = BitmapFactory.decodeFile(file.getPath(), options);
            if (bitmap == null) return;
            runOnUiThread(() -> {
                if (!isDestroyed() && revision == galleryRevision && file.equals(preview.getTag())) {
                    preview.setImageBitmap(bitmap);
                } else {
                    bitmap.recycle();
                }
            });
        });
    }

    private static int previewSampleSize(int longestSide) {
        int sampleSize = 1;
        while (longestSide / sampleSize > 128) sampleSize *= 2;
        return sampleSize;
    }

    private List<File> previewFilesFor(PackStore.Source source, int maxCount) {
        List<File> result = new ArrayList<>();
        for (PackStore.Pack pack : source.packs()) {
            for (PackStore.Sticker sticker : pack.stickers()) {
                try {
                    File file = store.asset(source.name(), sticker.file());
                    if (file.isFile()) {
                        result.add(file);
                        if (result.size() >= maxCount) return result;
                    }
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        if (result.isEmpty() && !source.packs().isEmpty()) {
            try {
                File tray = store.asset(source.name(), source.packs().get(0).tray());
                if (tray.isFile()) result.add(tray);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return result;
    }

    private void showProvidersSheet() {
        dismissActiveSheet();

        int onSurface = color(com.google.android.material.R.attr.colorOnSurface, Color.rgb(20, 30, 26));
        int onSurfaceVariant = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        int cardBg = color(com.google.android.material.R.attr.colorSurfaceContainerLow, Color.rgb(236, 242, 238));
        int outline = color(com.google.android.material.R.attr.colorOutlineVariant, Color.rgb(197, 211, 203));
        int primary = color(androidx.appcompat.R.attr.colorPrimary, Color.rgb(19, 108, 84));
        int secondaryContainer = color(com.google.android.material.R.attr.colorSecondaryContainer, Color.rgb(205, 232, 219));
        int onSecondaryContainer = color(com.google.android.material.R.attr.colorOnSecondaryContainer, onSurface);

        BottomSheetDialog sheet = new BottomSheetDialog(this);
        activeSheet = sheet;

        ScrollView scroll = new ScrollView(this);
        LinearLayout content = column();
        content.setPadding(dp(20), dp(8), dp(20), dp(28));
        scroll.addView(content);

        BottomSheetDragHandleView handle = new BottomSheetDragHandleView(this);
        LinearLayout.LayoutParams handleParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        content.addView(handle, handleParams);

        content.addView(styledText("Providers", 22, onSurface, true));
        addFull(content, styledText(
                "Get sticker packs from any platform or send packs in your gallery anywhere.",
                14, onSurfaceVariant, false), 4);

        // 1. WhatsApp (Get & Send — works directly on-device!)
        MaterialCardView waCard = surfaceCard(cardBg, outline, 22);
        LinearLayout waBody = column();
        waBody.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout waHeader = row();
        addWeighted(waHeader, styledText("WhatsApp", 16, onSurface, true), 0);
        waHeader.addView(pillBadge("Get & Send", secondaryContainer, onSecondaryContainer));
        waBody.addView(waHeader);
        addFull(waBody, styledText(
                "Import public WhatsApp pack links (wa.me/stickerpack/…), .wastickers files, or chat exports — and send any pack straight into WhatsApp.",
                13, onSurfaceVariant, false), 6);
        addFull(waBody, filledButton("Get from WhatsApp", () -> {
            dismissActiveSheet();
            showWhatsAppGetDialog();
        }), 12);
        addFull(waBody, tonalButton(".wastickers / ZIP", () -> {
            dismissActiveSheet();
            openPackFile("whatsapp");
        }), 8);
        waCard.addView(waBody);
        addFull(content, waCard, 14);

        // 2. Telegram (Get & Send)
        SyncEngine.Session session = SyncEngine.session(this);
        boolean tgConnected = session != null;
        MaterialCardView tgCard = surfaceCard(cardBg, outline, 22);
        LinearLayout tgBody = column();
        tgBody.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout tgHeader = row();
        addWeighted(tgHeader, styledText("Telegram", 16, onSurface, true), 0);
        tgHeader.addView(pillBadge(tgConnected ? "Connected" : "Get & Send",
                tgConnected ? primary : secondaryContainer,
                tgConnected ? color(com.google.android.material.R.attr.colorOnPrimary, Color.WHITE) : onSecondaryContainer));
        tgBody.addView(tgHeader);
        addFull(tgBody, styledText(
                tgConnected
                        ? "Signed in as " + session.displayName() + ". Track & auto-sync sets or publish any pack to Telegram."
                        : "Sign in with the Telegram bot to track & auto-sync sticker sets, or publish packs to Telegram.",
                13, onSurfaceVariant, false), 6);
        if (tgConnected) {
            addFull(tgBody, filledButton("Get from Telegram", () -> {
                dismissActiveSheet();
                showTrackTelegramDialog("");
            }), 12);
            addFull(tgBody, tonalButton("Account", () -> {
                dismissActiveSheet();
                showTelegramSettings(null);
            }), 8);
        } else {
            addFull(tgBody, filledButton("Connect with Telegram", () -> {
                dismissActiveSheet();
                showTelegramSettings(null);
            }), 12);
        }
        tgCard.addView(tgBody);
        addFull(content, tgCard, 12);

        // 3. Signal (Get & Send)
        addProviderCard(content, cardBg, outline, onSurface, onSurfaceVariant, secondaryContainer, onSecondaryContainer,
                "Signal", "Get & Send",
                "Import packs from signal.art share links or export Signal Desktop creator bundles.",
                "Get from Signal", () -> {
                    dismissActiveSheet();
                    showServerProviderGetDialog("signal", "Get from Signal",
                            "https://signal.art/addstickers/#pack_id=...&pack_key=...",
                            "Paste a Signal sticker pack share link.");
                });

        // 4. Discord (Get & Send)
        addProviderCard(content, cardBg, outline, onSurface, onSurfaceVariant, secondaryContainer, onSecondaryContainer,
                "Discord", "Get & Send",
                "Pull custom stickers from a Discord server or upload packs directly to a server.",
                "Get from Discord", () -> {
                    dismissActiveSheet();
                    showServerProviderGetDialog("discord", "Get from Discord",
                            "SERVER_ID or SERVER_ID/STICKER_ID,...",
                            "Enter a Discord server ID (requires DISCORD_BOT_TOKEN on your server).");
                });

        // 5. Matrix (Get & Send)
        addProviderCard(content, cardBg, outline, onSurface, onSurfaceVariant, secondaryContainer, onSecondaryContainer,
                "Matrix", "Get & Send",
                "Import or publish Matrix room image packs across any homeserver.",
                "Get from Matrix", () -> {
                    dismissActiveSheet();
                    showServerProviderGetDialog("matrix", "Get from Matrix",
                            "matrix:!room:example.org#pack-key",
                            "Enter a Matrix room pack reference.");
                });

        // 6. Slack & Microsoft Teams (Get & Send)
        MaterialCardView workCard = surfaceCard(cardBg, outline, 22);
        LinearLayout workBody = column();
        workBody.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout workHeader = row();
        addWeighted(workHeader, styledText("Slack & Teams", 16, onSurface, true), 0);
        workHeader.addView(pillBadge("Get & Send", secondaryContainer, onSecondaryContainer));
        workBody.addView(workHeader);
        addFull(workBody, styledText(
                "Import workspace custom emoji from Slack or Microsoft Teams, or export emoji bundles.",
                13, onSurfaceVariant, false), 6);
        addFull(workBody, tonalButton("Get from Slack", () -> {
            dismissActiveSheet();
            showServerProviderGetDialog("slack", "Get from Slack",
                    "emoji1,emoji2 or all",
                    "Enter Slack custom emoji names (comma-separated) or 'all'.");
        }), 12);
        addFull(workBody, tonalButton("Get from Teams", () -> {
            dismissActiveSheet();
            showServerProviderGetDialog("teams-api", "Get from Microsoft Teams",
                    "emoji1,emoji2",
                    "Enter Microsoft Teams custom emoji names (comma-separated).");
        }), 8);
        workCard.addView(workBody);
        addFull(content, workCard, 12);

        // 7. Files & Archives (Get & Send)
        addProviderCard(content, cardBg, outline, onSurface, onSurfaceVariant, secondaryContainer, onSecondaryContainer,
                "Files & Archives", "Get & Send",
                "Import .stickerfiesta, .wastickers, LINE ZIP, WhatsApp chat ZIP, or image archives.",
                "Import file", () -> {
                    dismissActiveSheet();
                    openPackFile("files");
                });

        // 8. More Send Destinations Note + Server Connection
        String bundledServer = SyncEngine.bundledServerUrl();
        if (bundledServer.isEmpty()) {
            String savedServer = SyncEngine.lastServerUrl(this);
            MaterialCardView srvCard = surfaceCard(cardBg, outline, 20);
            LinearLayout srvRow = row();
            srvRow.setPadding(dp(16), dp(12), dp(14), dp(12));
            LinearLayout srvText = column();
            srvText.addView(styledText("Sticker Fiesta Server", 14, onSurface, true));
            srvText.addView(styledText(
                    savedServer.isEmpty() ? "Optional — needed for Telegram, Signal, Discord, Matrix & cloud exports" : savedServer,
                    12, onSurfaceVariant, false));
            addWeighted(srvRow, srvText, 0);
            srvRow.addView(tonalButton(savedServer.isEmpty() ? "Set URL" : "Edit", () -> {
                dismissActiveSheet();
                showServerUrlDialog(null);
            }));
            srvCard.addView(srvRow);
            addFull(content, srvCard, 14);
        }

        addFull(content, styledText(
                "Tap Send to… on any pack card to send to WhatsApp, Telegram, Signal, Discord, Matrix, iMessage, LINE, Slack, Teams, GIPHY, Viber, KakaoTalk, WeChat, Snapchat, Instagram, TikTok, or Google Messages.",
                12, onSurfaceVariant, false), 12);

        sheet.setContentView(scroll);
        sheet.show();
    }

    private void addProviderCard(LinearLayout parent, int cardBg, int outline, int onSurface,
                                 int onSurfaceVariant, int badgeBg, int badgeFg,
                                 String title, String badge, String description,
                                 String actionLabel, Runnable action) {
        MaterialCardView card = surfaceCard(cardBg, outline, 22);
        LinearLayout body = column();
        body.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout header = row();
        addWeighted(header, styledText(title, 16, onSurface, true), 0);
        header.addView(pillBadge(badge, badgeBg, badgeFg));
        body.addView(header);
        addFull(body, styledText(description, 13, onSurfaceVariant, false), 6);
        addFull(body, tonalButton(actionLabel, action), 12);
        card.addView(body);
        addFull(parent, card, 12);
    }

    private void showSendToProviderSheet(PackStore.Source source) {
        dismissActiveSheet();

        int onSurface = color(com.google.android.material.R.attr.colorOnSurface, Color.rgb(20, 30, 26));
        int onSurfaceVariant = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        int cardBg = color(com.google.android.material.R.attr.colorSurfaceContainerLow, Color.rgb(236, 242, 238));
        int outline = color(com.google.android.material.R.attr.colorOutlineVariant, Color.rgb(197, 211, 203));
        int primary = color(androidx.appcompat.R.attr.colorPrimary, Color.rgb(19, 108, 84));
        int onPrimary = color(com.google.android.material.R.attr.colorOnPrimary, Color.WHITE);

        BottomSheetDialog sheet = new BottomSheetDialog(this);
        activeSheet = sheet;

        ScrollView scroll = new ScrollView(this);
        LinearLayout content = column();
        content.setPadding(dp(20), dp(8), dp(20), dp(28));
        scroll.addView(content);

        content.addView(new BottomSheetDragHandleView(this), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(styledText("Send \"" + source.title() + "\" to…", 20, onSurface, true));
        addFull(content, styledText(
                "Choose any destination provider to add, publish, or export this sticker pack.",
                14, onSurfaceVariant, false), 4);

        // Direct on-device WhatsApp destination
        MaterialCardView waCard = surfaceCard(cardBg, outline, 22);
        LinearLayout waBody = column();
        waBody.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout waHeader = row();
        addWeighted(waHeader, styledText("WhatsApp", 16, onSurface, true), 0);
        waHeader.addView(pillBadge("Direct on device", primary, onPrimary));
        waBody.addView(waHeader);
        addFull(waBody, styledText("Add directly into WhatsApp or WhatsApp Business with no extra apps.", 13, onSurfaceVariant, false), 4);
        if (source.packs().size() == 1) {
            PackStore.Pack single = source.packs().get(0);
            LinearLayout row = row();
            row.addView(filledButton("Add to WhatsApp", () -> {
                dismissActiveSheet();
                importPack(single);
            }));
            addFull(waBody, row, 10);
        } else {
            for (PackStore.Pack part : source.packs()) {
                LinearLayout partRow = row();
                partRow.setPadding(0, dp(6), 0, 0);
                addWeighted(partRow, styledText(part.title(), 14, onSurface, true), 0);
                partRow.addView(filledButton("Add", () -> {
                    dismissActiveSheet();
                    importPack(part);
                }));
                addFull(waBody, partRow, 4);
            }
        }
        waCard.addView(waBody);
        addFull(content, waCard, 14);

        // Quick cloud / cross-provider destinations
        addSendRow(content, cardBg, outline, onSurface, onSurfaceVariant,
                "Telegram (Create set)", "Publish a new Telegram sticker set.", "Create", () -> {
                    dismissActiveSheet();
                    showSendViaServerDialog(source, "telegram", "Create Telegram set",
                            "OWNER_ID/pack_by_bot",
                            "Enter the Telegram owner numeric ID and set short name (e.g. 123456/cats_by_mybot).", true);
                });

        addSendRow(content, cardBg, outline, onSurface, onSurfaceVariant,
                "Telegram (Update set)", "Update an existing set managed by your bot.", "Update", () -> {
                    dismissActiveSheet();
                    showSendViaServerDialog(source, "telegram-update", "Update Telegram set",
                            "OWNER_ID/pack_by_bot",
                            "Enter the Telegram owner numeric ID and existing set short name.", true);
                });

        addSendRow(content, cardBg, outline, onSurface, onSurfaceVariant,
                "Signal", "Generate a Signal Desktop creator ZIP bundle.", "Export ZIP", () -> {
                    dismissActiveSheet();
                    sendPackViaServer(source, "signal", "", "Signal");
                });

        addSendRow(content, cardBg, outline, onSurface, onSurfaceVariant,
                "Discord", "Upload stickers directly to a Discord server.", "Publish", () -> {
                    dismissActiveSheet();
                    showSendViaServerDialog(source, "discord", "Publish to Discord",
                            "SERVER_ID",
                            "Enter the target Discord server ID.", true);
                });

        addSendRow(content, cardBg, outline, onSurface, onSurfaceVariant,
                "Matrix", "Publish or update a Matrix room image pack.", "Publish", () -> {
                    dismissActiveSheet();
                    showSendViaServerDialog(source, "matrix", "Publish to Matrix",
                            "!room:example.org#pack-key",
                            "Enter the Matrix room ID and pack key.", true);
                });

        addSendRow(content, cardBg, outline, onSurface, onSurfaceVariant,
                "More platforms…", "LINE, iMessage, Slack, Teams, GIPHY, .wastickers, Viber, KakaoTalk, WeChat, Snapchat, Instagram, TikTok & more.",
                "Choose", () -> {
                    dismissActiveSheet();
                    showMoreSendDestinationsDialog(source);
                });

        sheet.setContentView(scroll);
        sheet.show();
    }

    private void addSendRow(LinearLayout parent, int cardBg, int outline, int onSurface,
                            int onSurfaceVariant, String title, String subtitle,
                            String buttonLabel, Runnable onTap) {
        MaterialCardView card = surfaceCard(cardBg, outline, 20);
        LinearLayout row = row();
        row.setPadding(dp(16), dp(12), dp(14), dp(12));
        LinearLayout labels = column();
        labels.addView(styledText(title, 15, onSurface, true));
        labels.addView(styledText(subtitle, 12, onSurfaceVariant, false));
        addWeighted(row, labels, 0);
        MaterialButton btn = tonalButton(buttonLabel, onTap);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMarginStart(dp(10));
        row.addView(btn, params);
        card.addView(row);
        addFull(parent, card, 10);
    }

    private void showMoreSendDestinationsDialog(PackStore.Source source) {
        String[] labels = new String[EXTRA_DESTINATIONS.length];
        for (int i = 0; i < EXTRA_DESTINATIONS.length; i++) {
            labels[i] = EXTRA_DESTINATIONS[i].label();
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("Send to platform")
                .setItems(labels, (dialog, which) -> {
                    ExportTarget target = EXTRA_DESTINATIONS[which];
                    if (target.needsTarget()) {
                        showSendViaServerDialog(source, target.id(), "Send to " + target.label(),
                                target.targetHint(), target.description(), true);
                    } else {
                        sendPackViaServer(source, target.id(), "", target.label());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showWhatsAppGetDialog() {
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), dp(4));
        form.addView(styledText(
                "Paste a WhatsApp sticker pack share link (wa.me/stickerpack/…) to download and add it directly to your gallery, or choose a .wastickers / chat export file.",
                14, muted, false));

        TextInputLayout inputLayout = new TextInputLayout(this);
        inputLayout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        inputLayout.setBoxCornerRadii(dp(14), dp(14), dp(14), dp(14));
        inputLayout.setHint("https://wa.me/stickerpack/...");

        TextInputEditText field = new TextInputEditText(inputLayout.getContext());
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        inputLayout.addView(field);
        addFull(form, inputLayout, 14);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Get from WhatsApp")
                .setView(form)
                .setNeutralButton("Pick file", (d, w) -> openPackFile("whatsapp"))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Get pack", null)
                .create();
        dialog.show();

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String raw = field.getText() == null ? "" : field.getText().toString().trim();
            if (raw.isEmpty()) {
                inputLayout.setError("Paste a WhatsApp sticker pack link.");
                return;
            }
            dialog.dismiss();
            importWhatsAppCatalogLink(raw);
        });
    }

    private void importWhatsAppCatalogLink(String rawLink) {
        if (busy) return;
        runWork("Fetching WhatsApp sticker pack…", () -> {
            PackStore.Source saved = WhatsAppPackClient.importCatalogLink(this, rawLink);
            return "Imported \"" + saved.title() + "\" from WhatsApp.";
        });
    }

    private void showServerProviderGetDialog(String providerId, String title, String hint, String description) {
        String serverUrl = SyncEngine.lastServerUrl(this);
        if (serverUrl.isEmpty()) {
            showServerUrlDialog(() -> showServerProviderGetDialog(providerId, title, hint, description));
            return;
        }
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), dp(4));
        form.addView(styledText(description, 14, muted, false));

        TextInputLayout inputLayout = new TextInputLayout(this);
        inputLayout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        inputLayout.setBoxCornerRadii(dp(14), dp(14), dp(14), dp(14));
        inputLayout.setHint(hint);

        TextInputEditText field = new TextInputEditText(inputLayout.getContext());
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        inputLayout.addView(field);
        addFull(form, inputLayout, 14);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Get pack", null)
                .create();
        dialog.show();

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String ref = field.getText() == null ? "" : field.getText().toString().trim();
            if (ref.isEmpty()) {
                inputLayout.setError("Enter a link or pack ID.");
                return;
            }
            dialog.dismiss();
            importFromServerProvider(providerId, ref);
        });
    }

    private void importFromServerProvider(String providerId, String reference) {
        if (busy) return;
        String serverUrl = SyncEngine.lastServerUrl(this);
        if (serverUrl.isEmpty()) {
            showServerUrlDialog(() -> importFromServerProvider(providerId, reference));
            return;
        }
        runWork("Getting sticker pack from " + providerId + "…", () -> {
            ServerClient client = SyncEngine.clientForServer(this, serverUrl);
            byte[] packBytes = client.fetchMobilePack(providerId, reference, "");
            PackStore.Source saved = PackFile.importPack(this, new ByteArrayInputStream(packBytes), providerId);
            return "Imported \"" + saved.title() + "\" from " + saved.providerLabel() + ".";
        });
    }

    private void showSendViaServerDialog(PackStore.Source source, String receiverId, String title,
                                         String targetHint, String description, boolean requireTarget) {
        String serverUrl = SyncEngine.lastServerUrl(this);
        if (serverUrl.isEmpty()) {
            showServerUrlDialog(() -> showSendViaServerDialog(source, receiverId, title, targetHint, description, requireTarget));
            return;
        }
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), dp(4));
        form.addView(styledText(description, 14, muted, false));

        TextInputLayout inputLayout = new TextInputLayout(this);
        inputLayout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        inputLayout.setBoxCornerRadii(dp(14), dp(14), dp(14), dp(14));
        inputLayout.setHint(targetHint);

        TextInputEditText field = new TextInputEditText(inputLayout.getContext());
        field.setSingleLine(true);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        inputLayout.addView(field);
        addFull(form, inputLayout, 14);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Send", null)
                .create();
        dialog.show();

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String target = field.getText() == null ? "" : field.getText().toString().trim();
            if (requireTarget && target.isEmpty()) {
                inputLayout.setError("Enter the destination target.");
                return;
            }
            dialog.dismiss();
            sendPackViaServer(source, receiverId, target, title);
        });
    }

    private void sendPackViaServer(PackStore.Source source, String receiverId, String target, String label) {
        if (busy) return;
        String serverUrl = SyncEngine.lastServerUrl(this);
        if (serverUrl.isEmpty()) {
            showServerUrlDialog(() -> sendPackViaServer(source, receiverId, target, label));
            return;
        }
        runWork("Sending \"" + source.title() + "\" to " + label + "…", () -> {
            byte[] packBytes = PackFile.exportPack(store, source);
            ServerClient client = SyncEngine.clientForServer(this, serverUrl);
            ServerClient.SendResult result = client.sendPackToReceiver(packBytes, receiverId, target, source.title());
            if (!result.publishResult().isEmpty()) {
                return "Sent to " + label + ": " + result.publishResult();
            }
            if (!result.downloadUrl().isEmpty()) {
                runOnUiThread(() -> showDownloadReadyDialog(label, result));
                return label + " package is ready to download.";
            }
            return "Sent \"" + source.title() + "\" to " + label + ".";
        });
    }

    private void showDownloadReadyDialog(String label, ServerClient.SendResult result) {
        if (isFinishing() || isDestroyed()) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle(label + " export ready")
                .setMessage("\"" + result.title() + "\" (" + result.stickerCount() + " stickers) is ready as " + result.downloadName() + ".")
                .setNegativeButton("Close", null)
                .setPositiveButton("Download", (d, w) -> openExternal(result.downloadUrl()))
                .show();
    }

    private void showServerUrlDialog(Runnable afterSave) {
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), dp(4));
        form.addView(styledText(
                "Enter your Sticker Fiesta server address to enable Telegram, Signal, Discord, Matrix, Slack, Teams, and cross-platform exports.",
                14, muted, false));

        TextInputLayout inputLayout = new TextInputLayout(this);
        inputLayout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        inputLayout.setBoxCornerRadii(dp(14), dp(14), dp(14), dp(14));
        inputLayout.setHint("https://stickers.example.com");

        TextInputEditText field = new TextInputEditText(inputLayout.getContext());
        field.setSingleLine(true);
        field.setText(SyncEngine.lastServerUrl(this));
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        inputLayout.addView(field);
        addFull(form, inputLayout, 14);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Sticker Fiesta server")
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null)
                .create();
        dialog.show();

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String raw = field.getText() == null ? "" : field.getText().toString().trim();
            try {
                SyncEngine.saveServerUrl(this, raw);
            } catch (IllegalArgumentException | IOException error) {
                inputLayout.setError(error.getMessage());
                return;
            }
            dialog.dismiss();
            SyncJob.schedule(this);
            renderLibrary();
            showStatus(raw.isEmpty() ? "Server address cleared." : "Server address saved.", false);
            if (afterSave != null && !raw.isEmpty()) afterSave.run();
        });
    }

    private void showTrackTelegramDialog(String prefill) {
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), dp(4));
        form.addView(styledText(
                "Paste a t.me/addstickers/ link or short name. Sticker Fiesta will keep it synced automatically.",
                14, muted, false));

        TextInputLayout inputLayout = new TextInputLayout(this);
        inputLayout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        inputLayout.setBoxCornerRadii(dp(14), dp(14), dp(14), dp(14));
        inputLayout.setHint("t.me/addstickers/pack_name");

        TextInputEditText field = new TextInputEditText(inputLayout.getContext());
        field.setId(R.id.telegram_link);
        field.setSingleLine(true);
        field.setText(prefill == null ? "" : prefill);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        inputLayout.addView(field);
        addFull(form, inputLayout, 14);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Get from Telegram")
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Track pack", null)
                .create();
        dialog.show();

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = field.getText() == null ? "" : field.getText().toString().trim();
            String name;
            try {
                name = TelegramClient.packName(value);
            } catch (IllegalArgumentException error) {
                inputLayout.setError(error.getMessage());
                return;
            }
            dialog.dismiss();
            addTelegramPack(name);
        });
    }

    private void dismissActiveSheet() {
        if (activeSheet != null) {
            activeSheet.dismiss();
            activeSheet = null;
        }
    }

    private void sourceActions(PackStore.Source source) {
        List<String> labels = new ArrayList<>();
        List<Runnable> handlers = new ArrayList<>();
        if (!source.packs().isEmpty()) {
            labels.add("Send to provider…");
            handlers.add(() -> showSendToProviderSheet(source));
        }
        if (!source.isFile()) {
            labels.add("Sync now");
            handlers.add(() -> syncOne(source));
        }
        labels.add(source.isFile() ? "Remove pack" : "Stop tracking");
        handlers.add(() -> confirmRemoval(source));
        new MaterialAlertDialogBuilder(this)
                .setTitle(source.title())
                .setItems(labels.toArray(new String[0]), (dialog, which) -> handlers.get(which).run())
                .show();
    }

    private void confirmRemoval(PackStore.Source source) {
        String message = source.isFile()
                ? "Sticker Fiesta will delete this imported pack from its library. Any copy already added to WhatsApp stays there."
                : "Sticker Fiesta will stop checking this pack and remove its local copies. Any copy already added to WhatsApp stays there.";
        new MaterialAlertDialogBuilder(this)
                .setTitle((source.isFile() ? "Remove " : "Stop tracking ") + source.title() + "?")
                .setMessage(message)
                .setNegativeButton("Cancel", null)
                .setPositiveButton(source.isFile() ? "Remove" : "Stop tracking", (dialog, which) ->
                        runWork("Removing pack…", () -> {
                            store.remove(source.name());
                            SyncJob.schedule(this);
                            SyncEngine.notifyProvider(this, Collections.emptyList(), source.packs());
                            SyncEngine.notifyChange(this);
                            return source.isFile() ? "Pack removed." : "Stopped tracking " + source.title() + ".";
                        }))
                .show();
    }

    private void addTelegramPack(String name) {
        if (busy) return;
        SyncEngine.Session session = SyncEngine.session(this);
        if (session == null) {
            showTelegramSettings(() -> addTelegramPack(name));
            return;
        }
        runWork("Fetching Telegram pack…", () -> {
            PackStore.Source existing = store.find(name);
            PackStore.Source source = existing != null ? existing : PackStore.pending(name);
            if (existing == null) store.write(source);
            SyncJob.schedule(this);
            SyncEngine.sync(this, source, session, () -> false);
            return "Sticker pack is ready.";
        });
    }

    private void syncOne(PackStore.Source source) {
        if (busy || source.isFile()) return;
        SyncEngine.Session session = SyncEngine.session(this);
        if (session == null) {
            showTelegramSettings(() -> syncOne(source));
            return;
        }
        runWork("Checking " + source.title() + "…", () -> {
            SyncEngine.sync(this, source, session, () -> false);
            return source.title() + " is up to date.";
        });
    }

    private void syncAll() {
        if (busy) return;
        SyncEngine.Session session = SyncEngine.session(this);
        if (session == null) {
            showTelegramSettings(this::syncAll);
            return;
        }
        var sources = store.tracked();
        if (sources.isEmpty()) {
            showStatus("No tracked Telegram packs yet.", false);
            return;
        }
        runWork("Checking all tracked packs…", () -> {
            IOException firstError = null;
            for (PackStore.Source source : sources) {
                try {
                    SyncEngine.sync(this, source, session, () -> false);
                } catch (IOException error) {
                    if (firstError == null) firstError = error;
                }
            }
            if (firstError != null) throw firstError;
            return "All packs checked.";
        });
    }

    private void showTelegramSettings(Runnable afterConnect) {
        SyncEngine.Session session = SyncEngine.session(this);
        String bundledServer = SyncEngine.bundledServerUrl();
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));

        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), dp(4));

        if (session != null) {
            form.addView(styledText("Signed in as " + session.displayName(), 16,
                    color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK), true));
            addFull(form, styledText("Server: " + session.serverUrl(), 13, muted, false), 6);
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Telegram account")
                    .setView(form)
                    .setNegativeButton("Close", null)
                    .setPositiveButton("Sign out", (dialog, which) -> runWork("Signing out…", () -> {
                        try {
                            new ServerClient(session.serverUrl(), session.sessionToken()).logout();
                        } catch (IOException | IllegalArgumentException ignored) {
                        }
                        SyncEngine.saveSession(this, null);
                        SyncJob.schedule(this);
                        return "Signed out of Telegram.";
                    }))
                    .show();
            return;
        }

        form.addView(styledText(
                "Sign in through the Sticker Fiesta Telegram bot to sync sticker sets. Tap Connect with Telegram, then tap Start in Telegram.",
                14, muted, false));
        TextInputLayout serverLayout = null;
        TextInputEditText serverField = null;
        if (bundledServer.isEmpty()) {
            serverLayout = new TextInputLayout(this);
            serverLayout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
            serverLayout.setBoxCornerRadii(dp(14), dp(14), dp(14), dp(14));
            serverLayout.setHint("https://stickers.example.com");
            serverField = new TextInputEditText(serverLayout.getContext());
            serverField.setSingleLine(true);
            serverField.setText(SyncEngine.lastServerUrl(this));
            serverField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            serverLayout.addView(serverField);
            addFull(form, serverLayout, 12);
        }

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Telegram sign-in")
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Connect with Telegram", null)
                .create();
        dialog.show();

        TextInputLayout finalServerLayout = serverLayout;
        TextInputEditText finalServerField = serverField;
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String rawUrl = bundledServer.isEmpty() && finalServerField != null && finalServerField.getText() != null
                    ? finalServerField.getText().toString().trim()
                    : bundledServer;
            String normalizedUrl;
            try {
                normalizedUrl = ServerClient.normalizeServerUrl(rawUrl);
            } catch (IllegalArgumentException invalid) {
                if (finalServerLayout != null) {
                    finalServerLayout.setError(invalid.getMessage());
                } else {
                    showStatus(invalid.getMessage(), true);
                }
                return;
            }
            dialog.dismiss();
            startTelegramSignIn(normalizedUrl, afterConnect);
        });
    }

    private void startTelegramSignIn(String serverUrl, Runnable afterConnect) {
        cancelTelegramSignIn();
        showStatus("Starting Telegram sign-in…", false);
        progress.setVisibility(View.VISIBLE);
        authPollTask = authExecutor.submit(() -> {
            ServerClient client = new ServerClient(serverUrl, "");
            ServerClient.LoginChallenge challenge;
            try {
                challenge = client.startTelegramLogin();
            } catch (IOException error) {
                String message = error.getMessage() == null ? "Could not start Telegram sign-in." : error.getMessage();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    progress.setVisibility(View.GONE);
                    showStatus(message, true);
                });
                return;
            }

            if (Thread.currentThread().isInterrupted()) return;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                progress.setVisibility(View.GONE);
                showAuthWaitDialog(challenge);
                openExternal(challenge.botUrl());
            });

            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (challenge.isExpired(System.currentTimeMillis() / 1000L)) break;
                ServerClient.PollResult result;
                try {
                    result = client.pollTelegramLogin(challenge.nonce());
                } catch (IOException ignored) {
                    continue;
                }
                if (Thread.currentThread().isInterrupted()) return;
                if (result.isApproved()) {
                    SyncEngine.Session session = new SyncEngine.Session(
                            serverUrl, result.sessionToken(), result.user().displayName());
                    try {
                        SyncEngine.saveSession(this, session);
                        SyncJob.schedule(this);
                    } catch (IOException saveError) {
                        runOnUiThread(() -> {
                            dismissAuthWaitDialog();
                            showStatus("Could not save Telegram sign-in.", true);
                        });
                        return;
                    }
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        dismissAuthWaitDialog();
                        showStatus("Signed in as " + session.displayName() + ".", false);
                        renderLibrary();
                        if (afterConnect != null) afterConnect.run();
                    });
                    return;
                }
                if (!result.isPending()) break;
            }
            if (!Thread.currentThread().isInterrupted()) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    dismissAuthWaitDialog();
                    showStatus("Sign-in expired. Tap Connect to providers to try again.", true);
                });
            }
        });
    }

    private void showAuthWaitDialog(ServerClient.LoginChallenge challenge) {
        dismissAuthWaitDialog();
        authWaitDialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Finish in Telegram")
                .setMessage("Telegram should open @" + challenge.botUsername()
                        + ". Tap Start there, then come back here — Sticker Fiesta will connect automatically.")
                .setNeutralButton("Open Telegram again", (dialog, which) -> openExternal(challenge.botUrl()))
                .setNegativeButton("Cancel", (dialog, which) -> cancelTelegramSignIn())
                .setOnCancelListener(dialog -> cancelTelegramSignIn())
                .create();
        authWaitDialog.show();
    }

    private void dismissAuthWaitDialog() {
        if (authWaitDialog != null) {
            authWaitDialog.dismiss();
            authWaitDialog = null;
        }
    }

    private void cancelTelegramSignIn() {
        if (authPollTask != null) {
            authPollTask.cancel(true);
            authPollTask = null;
        }
        dismissAuthWaitDialog();
    }

    private void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this, "Could not open external link.", Toast.LENGTH_LONG).show();
        }
    }

    private void importPack(PackStore.Pack pack) {
        Intent intent = new Intent(WhatsAppStickerProvider.IMPORT_ACTION)
                .putExtra("sticker_pack_id", pack.id())
                .putExtra("sticker_pack_authority", WhatsAppStickerProvider.authority(this))
                .putExtra("sticker_pack_name", pack.title());
        List<String> supported = new ArrayList<>();
        for (String client : CLIENTS) {
            if (new Intent(intent).setPackage(client).resolveActivity(getPackageManager()) != null) {
                supported.add(client);
            }
        }
        if (supported.isEmpty()) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("WhatsApp is unavailable")
                    .setMessage("Install or update WhatsApp or WhatsApp Business on this phone, then try again.")
                    .setPositiveButton("OK", null)
                    .show();
        } else if (supported.size() == 1) {
            launchImport(intent, supported.get(0));
        } else {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Add sticker pack to")
                    .setItems(new String[]{"WhatsApp", "WhatsApp Business"},
                            (dialog, which) -> launchImport(intent, supported.get(which)))
                    .show();
        }
    }

    private void launchImport(Intent intent, String client) {
        try {
            whatsAppImportLauncher.launch(new Intent(intent).setPackage(client));
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this, "WhatsApp could not open the pack importer.", Toast.LENGTH_LONG).show();
        }
    }

    private void openPackFile(String provider) {
        if (busy) return;
        pendingImportProvider = provider == null ? "files" : provider;
        try {
            packFileLauncher.launch(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"));
        } catch (ActivityNotFoundException error) {
            showStatus("Android could not open the file picker.", true);
        }
    }

    private void importPackFile(Uri uri, String preferredProvider) {
        if (uri == null || !android.content.ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            showStatus("Sticker Fiesta could not open this pack file.", true);
            return;
        }
        if (busy) {
            pendingPackFiles.addLast(new PendingFile(uri, preferredProvider));
            showStatus("Queued the pack file until the current operation finishes.", false);
            return;
        }
        runWork("Importing sticker pack…", () -> {
            String displayName = queryDisplayName(uri);
            String lowerName = displayName.toLowerCase(Locale.ROOT);
            if (lowerName.endsWith(".wastickers")) {
                try (InputStream input = getContentResolver().openInputStream(uri)) {
                    if (input == null) throw new IOException("Could not open the .wastickers file.");
                    PackStore.Source saved = PackFile.importWastickers(this, input, false);
                    return "Imported \"" + saved.title() + "\" from WhatsApp.";
                }
            }
            if (lowerName.endsWith(".stickerfiesta") || PACK_MIME.equals(getContentResolver().getType(uri))) {
                try (InputStream input = getContentResolver().openInputStream(uri)) {
                    if (input == null) throw new IOException("Could not open the selected pack file.");
                    PackStore.Source saved = PackFile.importPack(this, input, preferredProvider);
                    return "Imported \"" + saved.title() + "\".";
                }
            }
            // Try .stickerfiesta first, then .wastickers, then server upload for ZIP/chat exports/images
            byte[] fileBytes = readContentUri(uri);
            if (fileBytes.length > 0 && fileBytes[0] == '{') {
                PackStore.Source saved = PackFile.importPack(this, new ByteArrayInputStream(fileBytes), preferredProvider);
                return "Imported \"" + saved.title() + "\".";
            }
            String source = preferredProvider;
            if (fileBytes.length >= 2 && fileBytes[0] == 'P' && fileBytes[1] == 'K') {
                try {
                    PackStore.Source saved = PackFile.importWastickers(this, new ByteArrayInputStream(fileBytes), true);
                    return "Imported \"" + saved.title() + "\" from WhatsApp.";
                } catch (PackFile.ArchiveWithoutMetadata archive) {
                    if (archive.chatExport()) source = "whatsapp";
                } catch (IOException ignored) {
                    // Fall through to server conversion (WhatsApp chat export ZIP, LINE ZIP, portable ZIP)
                }
            }
            String serverUrl = SyncEngine.lastServerUrl(this);
            if (serverUrl.isEmpty()) {
                throw new IOException("Set your Sticker Fiesta server address in Providers to convert ZIP archives or images.");
            }
            ServerClient client = SyncEngine.clientForServer(this, serverUrl);
            byte[] mobilePack = client.uploadArchiveForMobile(displayName, fileBytes, "", source);
            PackStore.Source saved = PackFile.importPack(this, new ByteArrayInputStream(mobilePack), source);
            return "Imported \"" + saved.title() + "\".";
        });
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null) return name;
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last == null ? "" : last;
    }

    private byte[] readContentUri(Uri uri) throws IOException {
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("Could not open the selected file.");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = input.read(buf)) > 0) {
                if (n > PackFile.MAX_FILE_BYTES - out.size()) {
                    throw new IOException("The selected file exceeds 128 MiB.");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private void handleWhatsAppImportResult(ActivityResult result) {
        Intent data = result.getData();
        String error = data == null ? null : data.getStringExtra("validation_error");
        if (error != null && !error.isEmpty()) {
            showStatus(error, true);
        } else if (result.getResultCode() == RESULT_OK) {
            showStatus("WhatsApp received the sticker pack.", false);
        } else {
            showStatus("WhatsApp import was cancelled.", false);
        }
    }

    private void receiveIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        String type = intent.getType();
        if (Intent.ACTION_VIEW.equals(action)) {
            Uri uri = intent.getData();
            if (uri != null && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                handleSharedText(uri.toString());
            } else {
                importPackFile(uri, "files");
            }
            return;
        }
        if (Intent.ACTION_SEND.equals(action) && type != null && !type.startsWith("text/")) {
            Uri file = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri.class);
            if (file == null && intent.getClipData() != null) file = intent.getClipData().getItemAt(0).getUri();
            importPackFile(file, "files");
            return;
        }
        if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            var files = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri.class);
            if (files != null) {
                for (Uri file : files) importPackFile(file, "files");
            } else if (intent.getClipData() != null) {
                for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
                    importPackFile(intent.getClipData().getItemAt(i).getUri(), "files");
                }
            }
            return;
        }
        if (Intent.ACTION_SEND.equals(action) && "text/plain".equals(type)) {
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (text != null) handleSharedText(text.trim());
        }
    }

    private void handleSharedText(String text) {
        if (text.isEmpty()) return;
        if (WhatsAppPackClient.isWhatsAppLink(text)) {
            importWhatsAppCatalogLink(text);
            return;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("signal.art/addstickers")) {
            importFromServerProvider("signal", text);
            return;
        }
        if (lower.startsWith("matrix:")) {
            importFromServerProvider("matrix", text);
            return;
        }
        try {
            String name = TelegramClient.packName(text);
            if (SyncEngine.session(this) != null) {
                addTelegramPack(name);
            } else {
                showTrackTelegramDialog(text);
            }
        } catch (IllegalArgumentException ignored) {
            showStatus("Paste a WhatsApp, Telegram, Signal, or Matrix sticker link in Providers.", false);
        }
    }

    private void runWork(String label, Work work) {
        setBusy(true, label);
        SyncEngine.QUEUE.execute(() -> {
            String message;
            boolean error = false;
            try {
                message = work.run();
            } catch (IOException | IllegalArgumentException failure) {
                error = true;
                message = failure.getMessage() == null ? "Could not finish updating the sticker pack." : failure.getMessage();
            }
            String finalMessage = message;
            boolean finalError = error;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                setBusy(false, finalMessage);
                showStatus(finalMessage, finalError);
                PendingFile next = pendingPackFiles.pollFirst();
                if (next != null) importPackFile(next.uri(), next.provider());
            });
        });
    }

    private void setBusy(boolean active, String message) {
        busy = active;
        progress.setVisibility(active ? View.VISIBLE : View.GONE);
        showStatus(message, false);
        renderLibrary();
    }

    private void showStatus(String message, boolean error) {
        if (message == null || message.trim().isEmpty()) {
            statusBanner.setVisibility(View.GONE);
            return;
        }
        int bg = error
                ? color(com.google.android.material.R.attr.colorErrorContainer, Color.rgb(255, 218, 214))
                : color(com.google.android.material.R.attr.colorSecondaryContainer, Color.rgb(205, 232, 219));
        int fg = error
                ? color(com.google.android.material.R.attr.colorOnErrorContainer, Color.rgb(147, 0, 10))
                : color(com.google.android.material.R.attr.colorOnSecondaryContainer, Color.rgb(7, 32, 23));
        statusBanner.setCardBackgroundColor(bg);
        operationStatus.setTextColor(fg);
        operationStatus.setText(message);
        statusBanner.setVisibility(View.VISIBLE);
    }

    private int color(int attr, int fallback) {
        return MaterialColors.getColor(this, attr, fallback);
    }

    private MaterialCardView surfaceCard(int fill, int stroke, int radiusDp) {
        MaterialCardView card = new MaterialCardView(this);
        card.setRadius(dp(radiusDp));
        card.setCardBackgroundColor(fill);
        card.setCardElevation(0);
        if (stroke == Color.TRANSPARENT) {
            card.setStrokeWidth(0);
        } else {
            card.setStrokeWidth(dp(1));
            card.setStrokeColor(stroke);
        }
        return card;
    }

    private TextView pillBadge(String text, int bg, int fg) {
        TextView view = styledText(text, 11, fg, true);
        view.setPadding(dp(10), dp(4), dp(10), dp(4));
        view.setBackground(roundedRect(bg, 999, Color.TRANSPARENT));
        return view;
    }

    private MaterialButton filledButton(String text, Runnable action) {
        int primary = color(androidx.appcompat.R.attr.colorPrimary, Color.rgb(19, 108, 84));
        int onPrimary = color(com.google.android.material.R.attr.colorOnPrimary, Color.WHITE);
        MaterialButton button = new MaterialButton(this);
        button.setText(text);
        button.setSingleLine(false);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setCornerRadius(dp(999));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        button.setMinHeight(dp(44));
        button.setBackgroundTintList(ColorStateList.valueOf(primary));
        button.setTextColor(onPrimary);
        button.setPadding(dp(18), dp(8), dp(18), dp(8));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private MaterialButton tonalButton(String text, Runnable action) {
        int container = color(com.google.android.material.R.attr.colorSecondaryContainer, Color.rgb(205, 232, 219));
        int onContainer = color(com.google.android.material.R.attr.colorOnSecondaryContainer, Color.rgb(7, 32, 23));
        MaterialButton button = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonTonalStyle);
        button.setText(text);
        button.setSingleLine(false);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setCornerRadius(dp(999));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        button.setMinHeight(dp(44));
        button.setBackgroundTintList(ColorStateList.valueOf(container));
        button.setTextColor(onContainer);
        button.setPadding(dp(16), dp(8), dp(16), dp(8));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private TextView styledText(String text, int sp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(sp);
        view.setTextColor(color);
        if (bold) {
            view.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        }
        return view;
    }

    private GradientDrawable roundedRect(int fill, int radiusDp, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radiusDp));
        if (stroke != Color.TRANSPARENT) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private void addFull(LinearLayout parent, View child, int topDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(topDp);
        parent.addView(child, params);
    }

    private void addWeighted(LinearLayout parent, View child, int startDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        params.setMarginStart(dp(startDp));
        parent.addView(child, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @FunctionalInterface private interface Work {
        String run() throws IOException;
    }
}
