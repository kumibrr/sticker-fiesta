package dev.wussat.stickers;

import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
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

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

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

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class MainActivity extends AppCompatActivity {
    private static final int IMPORT_REQUEST = 130;
    private static final int PACK_FILE_REQUEST = 131;
    private static final String PACK_MIME = "application/vnd.stickerfiesta.pack+json";
    private static final String[] CLIENTS = {"com.whatsapp", "com.whatsapp.w4b"};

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
    private Uri pendingPackFile;
    private final ExecutorService authExecutor = Executors.newSingleThreadExecutor();
    private Future<?> authPollTask;
    private AlertDialog authWaitDialog;
    private BottomSheetDialog providersSheet;

    @Override public void onCreate(Bundle state) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(state);
        store = new PackStore(this);
        createScreen();
        if (state == null) receiveIntent(getIntent());
        SyncJob.schedule(this);
    }

    @Override protected void onDestroy() {
        cancelTelegramSignIn();
        dismissProvidersSheet();
        authExecutor.shutdownNow();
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

        getWindow().setStatusBarColor(surface);
        getWindow().setNavigationBarColor(surface);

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

        heroSubtitle = styledText("Connect providers to sync packs to WhatsApp", 14, onPrimary, false);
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
        LinearLayout.LayoutParams ctaParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        heroActions.addView(connectButton, ctaParams);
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

        // Tracked Packs Section Header
        LinearLayout sectionHeader = row();
        addWeighted(sectionHeader, styledText("Tracked packs", 18, onSurface, true), 0);
        sectionCount = styledText("", 13, onSurfaceVariant, true);
        sectionHeader.addView(sectionCount);
        addFull(page, sectionHeader, 20);

        // Gallery Showcase Tracked Packs List
        library = column();
        addFull(page, library, 10);
    }

    private void renderLibrary() {
        var sources = store.list();
        SyncEngine.Session session = SyncEngine.session(this);
        boolean connected = session != null;

        if (connected) {
            heroSubtitle.setText("Telegram connected as " + session.displayName() + " · Auto-sync");
        } else {
            heroSubtitle.setText("Link Telegram or import pack files to keep WhatsApp synced.");
        }
        connectButton.setEnabled(!busy);

        boolean hasTrackedTelegram = sources.stream().anyMatch(source -> !source.isFile());
        syncAllButton.setVisibility(hasTrackedTelegram ? View.VISIBLE : View.GONE);
        syncAllButton.setEnabled(!busy && connected && hasTrackedTelegram);

        sectionCount.setText(sources.isEmpty() ? "" : sources.size() + (sources.size() == 1 ? " pack" : " packs"));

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
                "Connect to providers to sync Telegram packs or import a .stickerfiesta pack file.",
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

        int totalStickers = 0;
        boolean animated = false;
        for (PackStore.Pack pack : source.packs()) {
            totalStickers += pack.stickers().size();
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
                    preview.setImageURI(Uri.fromFile(previews.get(i)));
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

        // Card Footer: Source Badge + One-Tap Add to WhatsApp CTA(s)
        String sourceLabel = source.isFile() ? "Pack file" : "Telegram";
        if (source.checkedAt() != 0) {
            sourceLabel += " · " + DateUtils.getRelativeTimeSpanString(
                    source.checkedAt(), System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS);
        }

        if (source.packs().size() == 1) {
            PackStore.Pack single = source.packs().get(0);
            LinearLayout footer = row();
            TextView srcView = styledText(sourceLabel, 12, onSurfaceVariant, false);
            srcView.setMaxLines(2);
            srcView.setEllipsize(TextUtils.TruncateAt.END);
            addWeighted(footer, srcView, 0);

            MaterialButton addBtn = filledButton("Add to WhatsApp", () -> importPack(single));
            addBtn.setContentDescription("Add " + single.title() + " to WhatsApp");
            addBtn.setEnabled(!busy);
            LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            btnParams.setMarginStart(dp(10));
            footer.addView(addBtn, btnParams);
            addFull(body, footer, 12);
        } else {
            addFull(body, styledText(sourceLabel, 12, onSurfaceVariant, false), 10);
            for (int index = 0; index < source.packs().size(); index++) {
                PackStore.Pack part = source.packs().get(index);
                LinearLayout partRow = row();
                partRow.setPadding(dp(12), dp(8), dp(10), dp(8));
                partRow.setBackground(roundedRect(mosaicBg, 16, Color.TRANSPARENT));

                LinearLayout partLabels = column();
                partLabels.addView(styledText(part.title(), 14, onSurface, true));
                partLabels.addView(styledText(
                        part.stickers().size() + " stickers · " + (part.animated() ? "Animated" : "Static"),
                        12, onSurfaceVariant, false));
                addWeighted(partRow, partLabels, 0);

                MaterialButton addPart = filledButton("Add to WhatsApp", () -> importPack(part));
                addPart.setContentDescription("Add " + part.title() + " to WhatsApp");
                addPart.setEnabled(!busy);
                partRow.addView(addPart);
                addFull(body, partRow, 8);
            }
        }

        card.addView(body);
        addFull(library, card, topMarginDp);
    }

    private List<File> previewFilesFor(PackStore.Source source, int maxCount) {
        List<File> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (PackStore.Pack pack : source.packs()) {
            for (PackStore.Sticker sticker : pack.stickers()) {
                if (result.size() >= maxCount) return result;
                if (!seen.add(sticker.file())) continue;
                File file = store.asset(source.name(), sticker.file());
                if (file.isFile()) result.add(file);
            }
        }
        if (result.isEmpty()) {
            for (PackStore.Pack pack : source.packs()) {
                if (result.size() >= maxCount) break;
                File tray = store.asset(source.name(), pack.tray());
                if (tray.isFile()) result.add(tray);
            }
        }
        return result;
    }

    private void showProvidersSheet() {
        if (busy) return;
        dismissProvidersSheet();

        int onSurface = color(com.google.android.material.R.attr.colorOnSurface, Color.rgb(20, 30, 26));
        int onSurfaceVariant = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        int tileBg = color(com.google.android.material.R.attr.colorSurfaceContainerLow, Color.rgb(236, 242, 238));
        int outline = color(com.google.android.material.R.attr.colorOutlineVariant, Color.rgb(197, 211, 203));
        int primary = color(androidx.appcompat.R.attr.colorPrimary, Color.rgb(19, 108, 84));

        BottomSheetDialog sheet = new BottomSheetDialog(this);
        providersSheet = sheet;

        LinearLayout root = column();
        root.setPadding(dp(20), dp(6), dp(20), dp(28));

        BottomSheetDragHandleView handle = new BottomSheetDragHandleView(this);
        root.addView(handle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(styledText("Connect to providers", 22, onSurface, true));
        addFull(root, styledText("Sync sticker sets from Telegram or import packs from any provider.", 14, onSurfaceVariant, false), 4);

        // Provider 1: Telegram
        SyncEngine.Session session = SyncEngine.session(this);
        MaterialCardView telegramCard = surfaceCard(tileBg, outline, 22);
        LinearLayout tgBody = column();
        tgBody.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout tgHeader = row();
        addWeighted(tgHeader, styledText("Telegram", 17, onSurface, true), 0);
        TextView tgBadge = styledText(session != null ? "Connected" : "Not connected", 12,
                session != null ? primary : onSurfaceVariant, true);
        tgHeader.addView(tgBadge);
        tgBody.addView(tgHeader);

        String tgDesc = session != null
                ? "Signed in as " + session.displayName() + ". Add a sticker pack link to keep it synced."
                : "Sign in through the Sticker Fiesta Telegram bot to track and auto-sync sticker sets.";
        addFull(tgBody, styledText(tgDesc, 13, onSurfaceVariant, false), 4);

        LinearLayout tgActions = row();
        if (session != null) {
            MaterialButton addPackBtn = filledButton("Track Telegram pack", () -> {
                sheet.dismiss();
                showTrackTelegramDialog("");
            });
            tgActions.addView(addPackBtn);

            MaterialButton accountBtn = tonalButton("Account", () -> {
                sheet.dismiss();
                settings(null);
            });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.setMarginStart(dp(8));
            tgActions.addView(accountBtn, p);
        } else {
            MaterialButton signInBtn = filledButton("Connect with Telegram", () -> {
                sheet.dismiss();
                settings(null);
            });
            tgActions.addView(signInBtn);
        }
        addFull(tgBody, tgActions, 12);
        telegramCard.addView(tgBody);
        addFull(root, telegramCard, 16);

        // Provider 2: Pack file import (Discord, Signal, Matrix, Slack, Teams, local ZIP)
        MaterialCardView fileCard = surfaceCard(tileBg, outline, 22);
        LinearLayout fileBody = column();
        fileBody.setPadding(dp(16), dp(14), dp(16), dp(14));
        fileBody.addView(styledText("Import pack file", 17, onSurface, true));
        addFull(fileBody, styledText(
                "Open a .stickerfiesta pack exported from Discord, Signal, Matrix, Slack, Teams, or local artwork.",
                13, onSurfaceVariant, false), 4);

        LinearLayout fileActions = row();
        MaterialButton pickFileBtn = tonalButton("Choose .stickerfiesta file", () -> {
            sheet.dismiss();
            openPackFile();
        });
        fileActions.addView(pickFileBtn);
        addFull(fileBody, fileActions, 12);
        fileCard.addView(fileBody);
        addFull(root, fileCard, 12);

        sheet.setContentView(root);
        sheet.show();
    }

    private void dismissProvidersSheet() {
        if (providersSheet != null) {
            providersSheet.dismiss();
            providersSheet = null;
        }
    }

    private void showTrackTelegramDialog(String prefill) {
        if (busy) return;
        if (SyncEngine.session(this) == null) {
            settings(() -> showTrackTelegramDialog(prefill));
            return;
        }

        LinearLayout form = column();
        form.setPadding(dp(24), dp(12), dp(24), 0);
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        form.addView(styledText("Paste a Telegram sticker pack link or short name.", 14, muted, false));

        TextInputLayout inputLayout = new TextInputLayout(this);
        inputLayout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        inputLayout.setBoxCornerRadii(dp(14), dp(14), dp(14), dp(14));
        inputLayout.setHint("t.me/addstickers/pack_name");
        TextInputEditText input = new TextInputEditText(inputLayout.getContext());
        input.setId(R.id.telegram_link);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        if (prefill != null && !prefill.isEmpty()) {
            input.setText(prefill);
        }
        inputLayout.addView(input);
        addFull(form, inputLayout, 12);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Track Telegram pack")
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Track pack", null)
                .create();
        dialog.show();

        Runnable submit = () -> {
            String raw = input.getText() == null ? "" : input.getText().toString();
            String name;
            try {
                name = TelegramClient.packName(raw);
            } catch (IllegalArgumentException error) {
                inputLayout.setError(error.getMessage());
                return;
            }
            dialog.dismiss();
            trackTelegramPack(name);
        };
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> submit.run());
        input.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit.run();
                return true;
            }
            return false;
        });
    }

    private void trackTelegramPack(String name) {
        startOperation("Checking " + name + "…", () -> {
            PackStore.Source source = store.find(name);
            if (source == null) {
                source = PackStore.pending(name);
                store.write(source);
            }
            SyncJob.schedule(getApplicationContext());
            SyncEngine.sync(getApplicationContext(), source, SyncEngine.session(this), () -> false);
            return "Pack ready to add to WhatsApp.";
        });
    }

    @SuppressWarnings("deprecation")
    private void receiveIntent(Intent intent) {
        if (intent == null) return;
        if (PACK_MIME.equals(intent.getType())) {
            if (Intent.ACTION_VIEW.equals(intent.getAction())) {
                importPackFile(intent.getData());
            } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
                if (intent.getParcelableExtra(Intent.EXTRA_STREAM) instanceof Uri uri) importPackFile(uri);
            }
        } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            CharSequence shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (shared != null && shared.length() <= 10000) {
                showTrackTelegramDialog(shared.toString().trim());
            }
        }
    }

    private void syncAll() {
        startOperation("Checking Telegram for updates…", () -> {
            List<PackStore.Source> sources = store.tracked();
            int failures = 0;
            SyncEngine.Session session = SyncEngine.session(this);
            for (PackStore.Source source : sources) {
                try {
                    SyncEngine.sync(getApplicationContext(), source, session, () -> false);
                } catch (IOException error) {
                    failures++;
                }
            }
            if (failures == 0) {
                return "All packs checked.";
            }
            throw new IOException(failures + " of " + sources.size() + " packs could not sync.");
        });
    }

    private void sourceActions(PackStore.Source source) {
        if (source.isFile()) {
            confirmRemove(source);
            return;
        }
        String[] options = {"Sync now", "Remove from Sticker Fiesta"};
        new MaterialAlertDialogBuilder(this)
                .setTitle(source.title())
                .setItems(options, (dialog, which) -> {
                    if (which == 0) {
                        if (SyncEngine.session(this) == null) {
                            settings(() -> syncOne(source.name()));
                        } else {
                            syncOne(source.name());
                        }
                    } else {
                        confirmRemove(source);
                    }
                })
                .show();
    }

    private void confirmRemove(PackStore.Source source) {
        String message = "You can remove any copies separately in WhatsApp.";
        if (!source.isFile()) message = "Sticker Fiesta will stop checking this pack. " + message;
        new MaterialAlertDialogBuilder(this)
                .setTitle("Remove this pack?")
                .setMessage(message)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove", (confirm, action) -> startOperation("Removing pack…", () -> {
                    store.remove(source.name());
                    SyncEngine.notifyProvider(getApplicationContext(), Collections.emptyList(), source.packs());
                    SyncJob.schedule(getApplicationContext());
                    return "Pack removed from Sticker Fiesta.";
                }))
                .show();
    }

    private void syncOne(String name) {
        startOperation("Checking " + name + "…", () -> {
            PackStore.Source current = store.find(name);
            if (current == null) throw new IOException("This pack is no longer tracked.");
            SyncEngine.sync(getApplicationContext(), current, SyncEngine.session(this), () -> false);
            return "Pack checked.";
        });
    }

    private void settings(Runnable afterConnect) {
        if (busy) return;
        SyncEngine.Session current = SyncEngine.session(this);
        String bundledServer = SyncEngine.bundledServerUrl();
        int primary = color(androidx.appcompat.R.attr.colorPrimary, Color.rgb(19, 108, 84));
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));

        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), 0);

        if (current != null) {
            form.addView(styledText("Connected as " + current.displayName(), 16, primary, true));
            if (bundledServer.isEmpty()) {
                addFull(form, styledText(current.serverUrl(), 13, muted, false), 4);
            }
            addFull(form, styledText("Background checks run about every 6 hours when Android allows them.",
                    14, muted, false), 8);
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Telegram sign-in")
                    .setView(form)
                    .setPositiveButton("Done", null)
                    .setNeutralButton("Sign out", (dialog, which) -> startOperation("Signing out…", () -> {
                        try {
                            new ServerClient(current.serverUrl(), current.sessionToken()).logout();
                        } catch (IOException ignored) {
                            // Still clear the local session if the server is unreachable.
                        }
                        SyncEngine.saveSession(this, null);
                        SyncJob.schedule(getApplicationContext());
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

            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                progress.setVisibility(View.GONE);
                showAuthWaitDialog(challenge);
                openExternal(challenge.botUrl());
            });

            while (!Thread.currentThread().isInterrupted()) {
                try {
                    ServerClient.PollResult poll = client.pollTelegramLogin(challenge.nonce());
                    if (poll.isApproved()) {
                        SyncEngine.Session session = new SyncEngine.Session(
                                serverUrl, poll.sessionToken(), poll.user().displayName());
                        SyncEngine.saveSession(getApplicationContext(), session);
                        SyncJob.schedule(getApplicationContext());
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            dismissAuthWaitDialog();
                            showStatus("Signed in as " + session.displayName() + ".", false);
                            renderLibrary();
                            if (afterConnect != null) afterConnect.run();
                        });
                        return;
                    }
                    if (!poll.isPending()) {
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            dismissAuthWaitDialog();
                            showStatus("Sign-in expired. Tap Connect with Telegram to try again.", true);
                        });
                        return;
                    }
                    Thread.sleep(1500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (IOException ignored) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        });
    }

    private void showAuthWaitDialog(ServerClient.LoginChallenge challenge) {
        dismissAuthWaitDialog();
        int onSurface = color(com.google.android.material.R.attr.colorOnSurface, Color.rgb(20, 30, 26));
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));

        LinearLayout content = column();
        content.setPadding(dp(24), dp(12), dp(24), 0);
        content.addView(styledText("Waiting for confirmation in @" + challenge.botUsername() + "…", 15, onSurface, true));
        addFull(content, styledText("Tap Start in Telegram, then return to Sticker Fiesta.", 14, muted, false), 6);
        authWaitDialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Telegram sign-in")
                .setView(content)
                .setNeutralButton("Open Telegram again", null)
                .setNegativeButton("Cancel", (dialog, which) -> cancelTelegramSignIn())
                .setOnCancelListener(dialog -> cancelTelegramSignIn())
                .create();
        authWaitDialog.show();
        authWaitDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> openExternal(challenge.botUrl()));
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
            Toast.makeText(this, "Install or open Telegram to finish signing in.", Toast.LENGTH_LONG).show();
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
            startActivityForResult(new Intent(intent).setPackage(client), IMPORT_REQUEST);
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this, "WhatsApp could not open the pack importer.", Toast.LENGTH_LONG).show();
        }
    }

    private void openPackFile() {
        if (busy) return;
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PACK_FILE_REQUEST);
        } catch (ActivityNotFoundException error) {
            showStatus("Android could not open the file picker.", true);
        }
    }

    private void importPackFile(Uri uri) {
        if (uri == null || !android.content.ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            showStatus("Sticker Fiesta could not open this pack file.", true);
            return;
        }
        if (busy) {
            pendingPackFile = uri;
            return;
        }
        Context context = getApplicationContext();
        startOperation("Importing pack file…", () -> {
            InputStream input;
            try {
                input = context.getContentResolver().openInputStream(uri);
            } catch (SecurityException error) {
                throw new IOException("Sticker Fiesta could not open this pack file.", error);
            }
            if (input == null) throw new IOException("Sticker Fiesta could not read this pack file.");
            PackFile.importPack(context, input);
            return "Pack imported. Tap Add to WhatsApp to continue.";
        });
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PACK_FILE_REQUEST) {
            if (result == RESULT_OK && data != null && data.getData() != null) importPackFile(data.getData());
            return;
        }
        if (request != IMPORT_REQUEST) return;
        if (result == RESULT_OK) {
            showStatus("Pack added to WhatsApp.", false);
        } else if (data != null && data.hasExtra("validation_error")) {
            String message = data.getStringExtra("validation_error");
            new MaterialAlertDialogBuilder(this)
                    .setTitle("WhatsApp could not add this pack")
                    .setMessage(message == null ? "Open WhatsApp and check your sticker packs." : message)
                    .setPositiveButton("OK", null)
                    .show();
        }
    }

    private interface Operation { String run() throws IOException; }

    private void startOperation(String label, Operation operation) {
        startOperation(label, operation, null);
    }

    private void startOperation(String label, Operation operation, Runnable afterSuccess) {
        if (busy) return;
        busy = true;
        showStatus(label, false);
        progress.setVisibility(View.VISIBLE);
        renderLibrary();
        SyncEngine.QUEUE.execute(() -> {
            String message;
            boolean failed;
            try {
                message = operation.run();
                failed = false;
            } catch (IOException error) {
                message = error.getMessage() == null ? "The operation could not finish." : error.getMessage();
                failed = true;
            }
            String status = message;
            boolean showError = failed;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                busy = false;
                progress.setVisibility(View.GONE);
                showStatus(status, showError);
                renderLibrary();
                if (!showError && afterSuccess != null) afterSuccess.run();
                if (!busy && pendingPackFile != null) {
                    Uri uri = pendingPackFile;
                    pendingPackFile = null;
                    importPackFile(uri);
                }
            });
        });
    }

    private void showStatus(String label, boolean error) {
        statusBanner.setVisibility(View.VISIBLE);
        int bg = error
                ? color(com.google.android.material.R.attr.colorErrorContainer, Color.rgb(255, 218, 214))
                : color(com.google.android.material.R.attr.colorSecondaryContainer, Color.rgb(205, 232, 219));
        int fg = error
                ? color(com.google.android.material.R.attr.colorOnErrorContainer, Color.rgb(147, 0, 10))
                : color(com.google.android.material.R.attr.colorOnSecondaryContainer, Color.rgb(7, 32, 23));
        statusBanner.setCardBackgroundColor(bg);
        operationStatus.setTextColor(fg);
        operationStatus.setText(label);
    }

    private int color(int attr, int fallback) {
        return MaterialColors.getColor(this, attr, fallback);
    }

    private MaterialCardView surfaceCard(int fill, int stroke, int radiusDp) {
        MaterialCardView card = new MaterialCardView(this);
        card.setCardBackgroundColor(fill);
        card.setRadius(dp(radiusDp));
        card.setCardElevation(0);
        if (stroke != Color.TRANSPARENT) {
            card.setStrokeColor(stroke);
            card.setStrokeWidth(dp(1));
        } else {
            card.setStrokeWidth(0);
        }
        return card;
    }

    private MaterialButton filledButton(String label, Runnable action) {
        MaterialButton button = new MaterialButton(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setCornerRadius(dp(999));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        button.setMinHeight(dp(42));
        button.setPadding(dp(16), dp(8), dp(16), dp(8));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private MaterialButton tonalButton(String label, Runnable action) {
        MaterialButton button = new MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonTonalStyle);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setCornerRadius(dp(999));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        button.setMinHeight(dp(40));
        button.setPadding(dp(14), dp(6), dp(14), dp(6));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private TextView styledText(String value, int sizeSp, int colorInt, boolean emphasized) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(colorInt);
        if (emphasized) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private GradientDrawable roundedRect(int fill, int radiusDp, int outline) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radiusDp));
        if (outline != Color.TRANSPARENT) background.setStroke(dp(1), outline);
        return background;
    }

    private void addWeighted(LinearLayout parent, View view, int startDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        params.setMarginStart(dp(startDp));
        parent.addView(view, params);
    }

    private void addFull(LinearLayout parent, View view, int topDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(topDp);
        parent.addView(view, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
