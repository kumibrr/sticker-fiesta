package dev.stickerfiesta.stickers;

import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.webkit.WebView;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.IntentCompat;
import androidx.lifecycle.ViewModelProvider;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import android.widget.FrameLayout;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class MainActivity extends AppCompatActivity {
    private static final String STATE_IMPORT_PROVIDER = "pendingImportProvider";
    private static final String STATE_BACKUP_SOURCE = "pendingBackupSource";
    private static final String STATE_WHATSAPP_SOURCE = "pendingWhatsAppSource";
    private static final String STATE_WHATSAPP_CLIENT = "pendingWhatsAppClient";
    private static final String STATE_WHATSAPP_RETRY = "whatsAppCatalogRetryPackId";
    private static final String PACK_MIME = "application/vnd.stickerfiesta.pack+json";
    private static final String[] CLIENTS = {"com.whatsapp", "com.whatsapp.w4b"};

    private static final int PREVIEW_CACHE_BYTES = (int) Math.min(8L * 1024 * 1024,
            Runtime.getRuntime().maxMemory() / 16);
    private static final LruCache<String, Bitmap> PREVIEWS = new LruCache<>(PREVIEW_CACHE_BYTES) {
        @Override protected int sizeOf(String key, Bitmap bitmap) {
            return bitmap.getAllocationByteCount();
        }
    };

    private record LibraryRow(PackStore.Source source, List<File> previews, boolean whatsAppInProgress,
                              String checkedAgo) {}
    private record LibraryState(List<PackOrder.UnifiedItem<LibraryRow>> items, boolean unreadable,
                                boolean telegramConnected, int coverRevision) {}

    private record ImportSource(String name, Runnable open) {}
    private record LinkSource(String id, String label, String hint, String instructions) {}
    private record WhatsAppHandoff(String source, String client) {}
    private record StickerRange(int part, int start, int end) {}
    private record ReceiverOption(ExportTarget target, boolean configured) {
        String label() { return target.label() + (configured ? "" : " · Setup required"); }
    }
    private record ExportTarget(String id, String label, String description, String targetHint) {
        ExportTarget(String id, String label) {
            this(id, label, "", "");
        }
    }

    @FunctionalInterface private interface ImportChoice {
        String importPack(String selection) throws IOException;
    }

    private static final class FileImportDecision extends IOException {
        final String filename;
        final Path snapshot;
        final long size;
        final String source;
        final List<PackFile.CreatorPackChoice> choices;
        final ImportChoice select;

        FileImportDecision(String filename, Path snapshot, long size, String source,
                           List<PackFile.CreatorPackChoice> choices, ImportChoice select) {
            this.filename = filename;
            this.snapshot = snapshot;
            this.size = size;
            this.source = source;
            this.choices = choices;
            this.select = select;
        }

        void discard() {
            snapshot.toFile().delete();
        }
    }

    private static final List<LinkSource> LINK_SOURCES = List.of(
            new LinkSource("signal", "Signal", "https://signal.art/addstickers/#pack_id=...&pack_key=...",
                    "Paste a Signal sticker pack share link."),
            new LinkSource("discord", "Discord", "https://discord.com/channels/…",
                    "Enter a server ID or paste a server, channel, or message link to get the server’s stickers. Use SERVER_ID/STICKER_ID to select specific stickers."),
            new LinkSource("matrix", "Matrix", "matrix:!room:example.org#pack-key",
                    "Enter a Matrix room pack reference."),
            new LinkSource("slack", "Slack", "emoji1,emoji2 or all",
                    "Enter Slack custom emoji names separated by commas, or enter all."),
            new LinkSource("teams-api", "Microsoft Teams", "emoji1,emoji2",
                    "Enter the names of the custom emoji separated by commas.")
    );

    private static final ExportTarget[] PUBLISH_DESTINATIONS = {
            new ExportTarget("telegram", "Telegram (Create set)", "Enter the Telegram owner's numeric ID and a new set name.", "OWNER_ID/pack_by_bot"),
            new ExportTarget("telegram-update", "Telegram (Update set)", "Enter the Telegram owner's numeric ID and the existing set name.", "OWNER_ID/pack_by_bot"),
            new ExportTarget("discord", "Discord", "Enter a Discord server or channel link, or a server ID.", "Server link or ID"),
            new ExportTarget("matrix", "Matrix", "Enter the Matrix room ID and image pack key.", "!room:example.org#pack-key"),
            new ExportTarget("slack-api", "Slack Enterprise", "Enter the base URL for the hosted emoji artwork.", "https://art.example.com/my-pack"),
            new ExportTarget("teams-api", "Microsoft Teams", "Enter a prefix for the custom emoji names.", "emoji_prefix"),
            new ExportTarget("giphy-api", "GIPHY", "Enter tags separated by commas, or enter - to leave them blank.", "tag1,tag2 (or -)"),
    };

    private static final ExportTarget[] FILE_EXPORTS = {
            new ExportTarget("signal", "Signal Desktop (ZIP)"),
            new ExportTarget("whatsapp", "WhatsApp (.wastickers)"),
            new ExportTarget("imessage", "Apple Messages (Xcode Catalog)"),
            new ExportTarget("line", "LINE Static (Creators Market ZIP)"),
            new ExportTarget("line-animated", "LINE Animated (APNG ZIP)"),
            new ExportTarget("slack", "Slack (Emoji Artwork ZIP)"),
            new ExportTarget("teams", "Microsoft Teams (Emoji ZIP)"),
            new ExportTarget("giphy", "GIPHY (Upload Artwork ZIP)"),
            new ExportTarget("viber", "Viber (Artwork ZIP)"),
            new ExportTarget("kakao", "KakaoTalk (Artwork ZIP)"),
            new ExportTarget("wechat", "WeChat / Weixin (Artwork ZIP)"),
            new ExportTarget("snapchat", "Snapchat (Sticker Artwork ZIP)"),
            new ExportTarget("instagram", "Instagram (Cutout Artwork ZIP)"),
            new ExportTarget("tiktok", "TikTok (DM Sticker ZIP)"),
            new ExportTarget("google-messages", "Google Messages (Photomoji ZIP)"),
            new ExportTarget("files", "Portable Backup (ZIP)"),
    };

    private final BroadcastReceiver updated = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            renderLibrary();
        }
    };

    private final Set<AlertDialog> dialogs = new LinkedHashSet<>();

    private PackStore store;
    private WhatsAppResumeStore whatsAppResume;
    private WhatsAppCatalogImport catalogImport;
    private MaterialButton addPackButton;
    private MaterialButton importFileButton;
    private MaterialButton settingsButton;
    private MaterialButton syncAllButton;
    private TextView sectionCount;
    private TextView libraryWarning;
    private LinearLayout librarySectionHeader;
    private LinearLayout library;
    private LinearLayout progress;
    private TextView progressLabel;
    private AlertDialog packDetail;
    private final Set<String> syncingNames = new LinkedHashSet<>();
    private final Set<String> revealNames = new LinkedHashSet<>();
    private MaterialCardView statusBanner;
    private TextView operationStatus;
    private MaterialButton retryWhatsAppButton;
    private String retryWhatsAppPackId;
    private boolean busy;
    private final ArrayDeque<Runnable> pendingImports = new ArrayDeque<>();
    private String pendingImportProvider = "files";
    private String pendingBackupSource;
    private WhatsAppHandoff pendingWhatsAppHandoff;
    private boolean checkingWhatsAppParts;
    private final ActivityResultLauncher<Intent> whatsAppImportLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), this::handleWhatsAppImportResult);
    private final ActivityResultLauncher<Intent> packFileLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                Intent data = result.getData();
                if (result.getResultCode() == RESULT_OK && data != null) {
                    requestPackFile(data.getData(), pendingImportProvider);
                }
            });
    private final ActivityResultLauncher<String> backupFileLauncher = registerForActivityResult(
            new ActivityResultContracts.CreateDocument(PACK_MIME), this::saveOfflinePack);
    private final ExecutorService authExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService libraryExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService previewExecutor = Executors.newFixedThreadPool(2);
    private final ExecutorService coverExecutor = Executors.newFixedThreadPool(4);
    private final List<ServerClient.TrackedBotPack> pendingRemotePacks = new CopyOnWriteArrayList<>();
    private final Map<String, Bitmap> remoteCoverImages = new ConcurrentHashMap<>();
    private volatile int coverRevision;
    private boolean syncingBotPacks;
    private boolean libraryLoading;
    private boolean libraryRefreshPending;
    private LibraryState libraryState;
    private LibraryState displayedLibrary;
    private boolean displayedBusy;
    private final ExecutorService whatsappExecutor = Executors.newSingleThreadExecutor();
    private volatile Object galleryRevision;
    private Future<?> authPollTask;
    private int authAttempt;
    private AlertDialog authWaitDialog;
    private AlertDialog fileImportDialog;
    private StickerGallery openGallery;
    private FileImportDecision pendingFileImport;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            pendingImportProvider = state.getString(STATE_IMPORT_PROVIDER, "files");
            pendingBackupSource = state.getString(STATE_BACKUP_SOURCE);
            String source = state.getString(STATE_WHATSAPP_SOURCE);
            String client = state.getString(STATE_WHATSAPP_CLIENT);
            if (source != null && client != null) pendingWhatsAppHandoff = new WhatsAppHandoff(source, client);
        }
        store = new PackStore(this);
        whatsAppResume = new WhatsAppResumeStore(this);
        catalogImport = new ViewModelProvider(this).get(WhatsAppCatalogImport.class);
        createScreen();
        if (catalogImport.isRunning()) setBusy(true, WhatsAppCatalogImport.FETCHING_MESSAGE);
        catalogImport.completion().observe(this, result -> {
            if (result == null || isFinishing()) return;
            catalogImport.acknowledge();
            finishWork(result.message(), result.error(), result.retryPackId());
        });
        if (state == null) {
            receiveIntent(getIntent());
        } else {
            String retryPackId = state.getString(STATE_WHATSAPP_RETRY);
            if (retryPackId != null) {
                showStatus(WhatsAppPackClient.CATALOG_RETRY_MESSAGE, true, retryPackId);
            }
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString(STATE_IMPORT_PROVIDER, pendingImportProvider);
        state.putString(STATE_BACKUP_SOURCE, pendingBackupSource);
        state.putString(STATE_WHATSAPP_RETRY, retryWhatsAppPackId);
        if (pendingWhatsAppHandoff != null) {
            state.putString(STATE_WHATSAPP_SOURCE, pendingWhatsAppHandoff.source());
            state.putString(STATE_WHATSAPP_CLIENT, pendingWhatsAppHandoff.client());
        }
    }

    @Override protected void onDestroy() {
        pendingImports.clear();
        cancelTelegramSignIn();
        for (AlertDialog dialog : new ArrayList<>(dialogs)) dialog.dismiss();
        dialogs.clear();
        if (fileImportDialog != null) {
            fileImportDialog.setOnDismissListener(null);
            fileImportDialog.dismiss();
            fileImportDialog = null;
        }
        if (pendingFileImport != null) {
            pendingFileImport.discard();
            pendingFileImport = null;
        }
        authExecutor.shutdownNow();
        libraryExecutor.shutdownNow();
        previewExecutor.shutdownNow();
        coverExecutor.shutdownNow();
        whatsappExecutor.shutdownNow();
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
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(surface);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(surface);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var system = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(system.left, system.top, system.right, system.bottom);
            }
            return insets;
        });

        LinearLayout page = column();

        scroll.addView(page);
        root.addView(scroll);
        setContentView(root);

        boolean stackActions = shouldStackLibraryControls();
        LinearLayout topBar = row();
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.party_panda);
        logo.setContentDescription(null);
        topBar.addView(logo, new LinearLayout.LayoutParams(dp(36), dp(36)));
        TextView brand = styledText("Sticker Fiesta", 24, onSurface, true);
        addWeighted(topBar, brand, 10);
        settingsButton = tonalButton("Settings", this::showSettings);
        settingsButton.setMinHeight(dp(48));
        if (stackActions) {
            page.addView(topBar);
            LinearLayout.LayoutParams settingsLayout = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            settingsLayout.gravity = Gravity.END;
            settingsLayout.topMargin = dp(6);
            page.addView(settingsButton, settingsLayout);
        } else {
            topBar.addView(settingsButton);
            page.addView(topBar);
        }

        addPackButton = filledButton("Add from a link", this::showImportSources);
        importFileButton = tonalButton("Import file", () -> openPackFile("files"));
        addPackButton.setMinHeight(dp(48));
        importFileButton.setMinHeight(dp(48));
        if (stackActions) {
            addFull(page, addPackButton, 16);
            addFull(page, importFileButton, 6);
        } else {
            LinearLayout actions = row();
            addWeighted(actions, addPackButton, 0);
            addWeighted(actions, importFileButton, 8);
            addFull(page, actions, 16);
        }

        progress = row();
        progress.setBackground(roundedRect(color(com.google.android.material.R.attr.colorPrimaryContainer,
                surface), 40, Color.TRANSPARENT));
        progress.setElevation(dp(6));
        progress.setPadding(dp(18), dp(12), dp(18), dp(12));
        progress.addView(syncRing(22));
        progressLabel = styledText("Working…", 14,
                color(com.google.android.material.R.attr.colorOnPrimaryContainer, onSurface), true);
        progressLabel.setPadding(dp(10), 0, 0, 0);
        progress.addView(progressLabel);
        progress.setVisibility(View.GONE);
        FrameLayout.LayoutParams pill = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        pill.bottomMargin = dp(18);
        root.addView(progress, pill);
        page.setPadding(dp(18), dp(14), dp(18), dp(92));

        statusBanner = surfaceCard(
                color(com.google.android.material.R.attr.colorSecondaryContainer, Color.rgb(205, 232, 219)),
                Color.TRANSPARENT, 16);
        statusBanner.setVisibility(View.GONE);
        LinearLayout statusContent = column();
        statusContent.setPadding(dp(14), dp(10), dp(14), dp(10));
        operationStatus = styledText("", 14,
                color(com.google.android.material.R.attr.colorOnSecondaryContainer, onSurface), false);
        operationStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusContent.addView(operationStatus);
        retryWhatsAppButton = filledButton("Retry download", () -> {
            String packId = retryWhatsAppPackId;
            if (packId != null) requestImport(() -> importWhatsAppCatalogLink(packId));
        });
        retryWhatsAppButton.setMinHeight(dp(48));
        retryWhatsAppButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        retryParams.topMargin = dp(8);
        statusContent.addView(retryWhatsAppButton, retryParams);
        statusBanner.addView(statusContent);
        addFull(page, statusBanner, 10);

        libraryWarning = styledText(getString(R.string.unreadable_saved_packs), 14, onSurfaceVariant, false);
        libraryWarning.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        libraryWarning.setVisibility(View.GONE);
        addFull(page, libraryWarning, 12);

        librarySectionHeader = stackActions ? column() : row();
        LinearLayout sectionTitle = column();
        sectionTitle.addView(styledText("Library", 28, onSurface, true));
        sectionCount = styledText("", 13, onSurfaceVariant, false);
        addFull(sectionTitle, sectionCount, 2);
        syncAllButton = tonalButton("Sync all", this::syncAll);
        syncAllButton.setMinHeight(dp(48));
        if (stackActions) {
            addFull(librarySectionHeader, sectionTitle, 0);
            addFull(librarySectionHeader, syncAllButton, 8);
        } else {
            addWeighted(librarySectionHeader, sectionTitle, 0);
            librarySectionHeader.addView(syncAllButton);
        }
        addFull(page, librarySectionHeader, 20);

        library = column();
        addFull(page, library, 10);
        librarySectionHeader.setVisibility(View.GONE);
        drawLibrary();
    }

    private boolean shouldStackLibraryControls() {
        var configuration = getResources().getConfiguration();
        return configuration.screenWidthDp < 360 || configuration.fontScale > 1.2f;
    }

    private void renderLibrary() {
        if (isDestroyed() || isFinishing()) return;
        if (libraryLoading) {
            libraryRefreshPending = true;
            return;
        }
        libraryLoading = true;
        boolean initialLoad = libraryState == null;
        libraryExecutor.execute(() -> {
            var snapshot = store.snapshot();
            boolean telegramConnected = SyncEngine.session(this) != null;
            List<LibraryRow> rows = new ArrayList<>(snapshot.sources().size());
            long now = System.currentTimeMillis();
            for (var source : snapshot.sources()) {
                String checkedAgo = source.checkedAt() == 0 ? "" : DateUtils.getRelativeTimeSpanString(
                        source.checkedAt(), now, DateUtils.MINUTE_IN_MILLIS).toString();
                rows.add(new LibraryRow(source, previewFilesFor(source, 4),
                        whatsAppResume.clientFor(source.name()) != null, checkedAgo));
            }
            List<String> savedOrder = SyncEngine.savedPackOrder(this);
            var items = PackOrder.mergeAndSort(
                    rows,
                    row -> row.source().name(),
                    row -> row.source().title(),
                    row -> !row.source().packs().isEmpty(),
                    new ArrayList<>(pendingRemotePacks),
                    savedOrder);
            var loaded = new LibraryState(items, snapshot.hasUnreadablePacks(), telegramConnected, coverRevision);
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                libraryLoading = false;
                if (libraryRefreshPending) {
                    libraryRefreshPending = false;
                    renderLibrary();
                    if (!initialLoad) return;
                }
                if (libraryState != null && !busy) {
                    Set<String> previous = new LinkedHashSet<>();
                    for (var item : libraryState.items()) {
                        if (!item.isPending()) previous.add(item.ready().source().name());
                    }
                    for (var item : loaded.items()) {
                        if (!item.isPending() && !previous.contains(item.ready().source().name())) {
                            revealNames.add(item.ready().source().name());
                        }
                    }
                }
                libraryState = loaded;
                if (!busy && !revealNames.isEmpty()) displayedLibrary = null;
                if (openGallery != null) {
                    StickerGallery gallery = openGallery;
                    gallery.refresh(loaded.items().stream()
                            .filter(item -> !item.isPending())
                            .map(item -> item.ready().source())
                            .filter(source -> source.name().equals(gallery.sourceName))
                            .findFirst().orElse(null));
                }
                drawLibrary();
                if (initialLoad) {
                    drainPendingImports();
                    if (telegramConnected) syncBotPacks();
                }
            });
            if (initialLoad) SyncJob.schedule(getApplicationContext());
        });
    }

    private void drawLibrary() {
        boolean ready = libraryState != null;
        addPackButton.setEnabled(ready && !busy);
        importFileButton.setEnabled(ready && !busy);
        settingsButton.setEnabled(ready && !busy);

        if (!ready || (libraryState.equals(displayedLibrary) && displayedBusy == busy)) return;
        displayedLibrary = libraryState;
        displayedBusy = busy;
        var items = libraryState.items();
        boolean hasTrackedTelegram = items.stream().anyMatch(item -> item.isPending() || !item.ready().source().isFile());
        syncAllButton.setVisibility(hasTrackedTelegram || libraryState.telegramConnected() ? View.VISIBLE : View.GONE);
        syncAllButton.setEnabled(!busy && libraryState.telegramConnected());

        libraryWarning.setVisibility(libraryState.unreadable() ? View.VISIBLE : View.GONE);
        librarySectionHeader.setVisibility(items.isEmpty() ? View.GONE : View.VISIBLE);
        sectionCount.setText(getResources().getQuantityString(
                R.plurals.library_pack_count, items.size(), items.size()));

        if (packDetail != null) packDetail.dismiss();
        galleryRevision = new Object();
        library.removeAllViews();
        if (items.isEmpty()) {
            if (!libraryState.unreadable()) renderEmptyState();
            return;
        }

        int columns = shouldStackLibraryControls() ? 2 : 3;
        for (int i = 0; i < items.size(); i += columns) {
            LinearLayout strip = row();
            strip.setGravity(Gravity.TOP);
            strip.setWeightSum(columns);
            strip.setBaselineAligned(false);
            for (int j = 0; j < columns && i + j < items.size(); j++) {
                var item = items.get(i + j);
                View tile = item.isPending()
                        ? pendingPackTile(item.pending(), i + j)
                        : packTile(item.ready(), i + j);
                addWeighted(strip, tile, j == 0 ? 0 : 8);
            }
            addFull(library, strip, i == 0 ? 0 : 10);
        }
        if (!busy && !libraryLoading) revealNames.clear();
    }

    private CircularProgressIndicator syncRing(int size) {
        CircularProgressIndicator ring = new CircularProgressIndicator(this);
        ring.setTrackThickness(dp(3));
        ring.setIndicatorSize(dp(size));
        ring.setIndicatorInset(0);
        ring.setIndeterminate(true);
        return ring;
    }

    private View packTile(LibraryRow item, int index) {
        var source = item.source();
        LinearLayout tile = column();
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout cover = new FrameLayout(this);
        int fill = color(com.google.android.material.R.attr.colorSurfaceContainerLow, Color.WHITE);
        if (index % 3 != 0) {
            int tint = index % 3 == 1 ? color(com.google.android.material.R.attr.colorTertiary, fill)
                    : getColor(R.color.fiesta_purple);
            fill = androidx.core.graphics.ColorUtils.blendARGB(fill, tint, .13f);
        }
        GradientDrawable shape = roundedRect(fill, 16, Color.TRANSPARENT);
        float big = dp(36), small = dp(12);
        shape.setCornerRadii(switch (index % 3) {
            case 0 -> new float[]{big,big,big,big,small,small,small,small};
            case 1 -> new float[]{small,small,big,big,small,small,big,big};
            default -> new float[]{big,big,small,small,big,big,small,small};
        });
        cover.setBackground(shape);
        ImageView art = new ImageView(this);
        art.setPadding(dp(12), dp(12), dp(12), dp(12));
        art.setScaleType(ImageView.ScaleType.FIT_CENTER);
        cover.addView(art);
        if (item.previews().isEmpty()) art.setImageResource(R.drawable.party_panda);
        else if (revealNames.contains(source.name()) && source.error().isEmpty()) {
            Object revision = galleryRevision;
            loadStickerPreview(art, item.previews().get(0), () -> revision == galleryRevision,
                    () -> revealCover(art));
        } else loadStickerPreview(art, item.previews().get(0));
        boolean syncing = syncingNames.contains(source.name());
        if (syncing) {
            art.setAlpha(.28f);
            cover.addView(syncRing(36), new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        }
        tile.addView(cover, new LinearLayout.LayoutParams(-1, dp(104)));
        TextView title = styledText(source.title(), 14,
                color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK), true);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setGravity(Gravity.CENTER);
        addFull(tile, title, 6);
        String label = syncing ? "Syncing…" : !source.error().isEmpty() ? "Needs attention"
                : item.whatsAppInProgress() ? "Resume import" : source.retiredParts() > 0 ? "Parts replaced"
                : source.packs().isEmpty() ? "Waiting for sync" : source.stickerCount() + " stickers";
        TextView meta = styledText(label, 12,
                color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY), false);
        meta.setGravity(Gravity.CENTER);
        addFull(tile, meta, 2);
        tile.setOnClickListener(v -> showPackDetail(item));
        tile.setFocusable(true);
        return tile;
    }

    private void revealCover(ImageView art) {
        art.post(() -> {
            if (!art.isAttachedToWindow()) return;
            int x = art.getWidth() / 2, y = art.getHeight() / 2;
            android.view.ViewAnimationUtils.createCircularReveal(art, x, y, 0,
                    (float) Math.hypot(x, y)).setDuration(420).start();
            art.setScaleX(.85f);
            art.setScaleY(.85f);
            art.animate().scaleX(1).scaleY(1).setDuration(420)
                    .setInterpolator(new android.view.animation.OvershootInterpolator()).start();
        });
    }

    private void renderEmptyState() {
        int ink = color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK);
        ImageView panda = new ImageView(this);
        panda.setImageResource(R.drawable.party_panda);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(152), dp(152));
        params.gravity = Gravity.CENTER_HORIZONTAL;
        params.topMargin = dp(36);
        library.addView(panda, params);
        TextView title = styledText("Start your library", 26, ink, true);
        title.setGravity(Gravity.CENTER);
        addFull(library, title, 18);
        TextView hint = styledText("Send stickers to the Telegram bot, add a pack from a link, or import a file.", 16, ink, false);
        hint.setGravity(Gravity.CENTER);
        addFull(library, hint, 8);
    }

    private View pendingPackTile(ServerClient.TrackedBotPack pack, int index) {
        LinearLayout tile = column();
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout cover = new FrameLayout(this);
        int fill = color(com.google.android.material.R.attr.colorSurfaceContainerLow, Color.WHITE);
        if (index % 3 != 0) {
            int tint = index % 3 == 1 ? color(com.google.android.material.R.attr.colorTertiary, fill)
                    : getColor(R.color.fiesta_purple);
            fill = androidx.core.graphics.ColorUtils.blendARGB(fill, tint, .13f);
        }
        GradientDrawable shape = roundedRect(fill, 16, Color.TRANSPARENT);
        float big = dp(36), small = dp(12);
        shape.setCornerRadii(switch (index % 3) {
            case 0 -> new float[]{big,big,big,big,small,small,small,small};
            case 1 -> new float[]{small,small,big,big,small,small,big,big};
            default -> new float[]{big,big,small,small,big,big,small,small};
        });
        cover.setBackground(shape);
        ImageView art = new ImageView(this);
        art.setPadding(dp(12), dp(12), dp(12), dp(12));
        art.setScaleType(ImageView.ScaleType.FIT_CENTER);
        Bitmap remoteCover = remoteCoverImages.get(PackOrder.normalizeKey(pack.reference()));
        if (remoteCover != null) {
            art.setImageBitmap(remoteCover);
        } else {
            art.setImageResource(R.drawable.party_panda);
        }
        art.setAlpha(.28f);
        cover.addView(art);
        cover.addView(syncRing(36), new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        tile.addView(cover, new LinearLayout.LayoutParams(-1, dp(104)));
        TextView title = styledText(pack.title(), 14,
                color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK), true);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setGravity(Gravity.CENTER);
        addFull(tile, title, 6);
        String label = pack.stickerCount() > 0 ? pack.stickerCount() + " stickers" : "Downloading…";
        TextView meta = styledText(label, 12,
                color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY), false);
        meta.setGravity(Gravity.CENTER);
        addFull(tile, meta, 2);
        return tile;
    }

    private void showPackDetail(LibraryRow row) {
        ScrollView scroll = new ScrollView(this);
        AlertDialog detail = new MaterialAlertDialogBuilder(this).setView(scroll)
                .setPositiveButton("Close", null).create();
        PackStore.Source source = row.source();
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
        overflow.setMinWidth(dp(48));
        overflow.setMinimumWidth(dp(48));
        overflow.setMinHeight(dp(48));
        overflow.setMinimumHeight(dp(48));
        overflow.setPadding(dp(10), dp(4), dp(10), dp(4));
        overflow.setEnabled(!busy);
        headerRow.addView(overflow);
        body.addView(headerRow);

        List<File> previews = row.previews();
        if (!previews.isEmpty()) {
            LinearLayout mosaic = row();
            mosaic.setContentDescription("View stickers in " + source.title());
            mosaic.setOnClickListener(view -> showStickerGallery(source));
            mosaic.setFocusable(true);
            TypedValue ripple = new TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                    && ripple.resourceId != 0) {
                mosaic.setForeground(ContextCompat.getDrawable(this, ripple.resourceId));
            }
            for (File file : previews) {
                ImageView preview = new ImageView(this);
                preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
                preview.setPadding(dp(6), dp(6), dp(6), dp(6));
                preview.setBackground(roundedRect(mosaicBg, 10, Color.TRANSPARENT));
                preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                loadStickerPreview(preview, file);
                LinearLayout.LayoutParams tile = new LinearLayout.LayoutParams(0, dp(62), 1f);
                if (mosaic.getChildCount() > 0) tile.setMarginStart(dp(6));
                mosaic.addView(preview, tile);
            }
            mosaic.setWeightSum(4f);
            addFull(body, mosaic, 10);
            addFull(body, tonalButton("View all stickers", () -> showStickerGallery(source)), 8);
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
        if (!row.checkedAgo().isEmpty()) sourceLabel += " · " + row.checkedAgo();

        LinearLayout footer = column();
        TextView srcView = styledText(sourceLabel, 12, onSurfaceVariant, false);
        addFull(footer, srcView, 0);

        if (!source.packs().isEmpty()) {
            if (!source.isFile()) {
                MaterialButton syncBtn = tonalButton("Sync", () -> { detail.dismiss(); syncOne(source); });
                syncBtn.setContentDescription("Sync " + source.title());
                syncBtn.setMinHeight(dp(48));
                syncBtn.setEnabled(!busy);
                addFull(footer, syncBtn, 8);
            }
            MaterialButton sendBtn = filledButton("Send to…", () -> showSendDestinations(source));
            sendBtn.setContentDescription("Send " + source.title() + " to a provider");
            sendBtn.setMinHeight(dp(48));
            sendBtn.setEnabled(!busy);
            addFull(footer, sendBtn, 8);
        }
        addFull(body, footer, 12);
        if (!source.packs().isEmpty() && row.whatsAppInProgress()) {
            MaterialButton resume = tonalButton("Resume WhatsApp import", () -> { detail.dismiss(); resumeWhatsAppImport(source.name()); });
            resume.setMinHeight(dp(48));
            resume.setEnabled(!busy);
            addFull(body, resume, 8);
        }

        card.addView(body);
        scroll.addView(card);
        packDetail = detail;
        showDialog(detail, () -> {
            if (packDetail == detail) packDetail = null;
        });
    }

    private void loadStickerPreview(ImageView preview, File file) {
        Object revision = galleryRevision;
        loadStickerPreview(preview, file, () -> revision == galleryRevision);
    }

    private static final class PreviewRequest {
        volatile boolean replaced;
    }

    private static void clearStickerPreview(ImageView preview) {
        if (preview.getTag() instanceof PreviewRequest previous) previous.replaced = true;
        preview.setTag(null);
        preview.setImageDrawable(null);
    }

    private void loadStickerPreview(ImageView preview, File file, BooleanSupplier current) {
        loadStickerPreview(preview, file, current, () -> {});
    }

    private void loadStickerPreview(ImageView preview, File file, BooleanSupplier current, Runnable ready) {
        String key = file.getPath();
        Bitmap cached = PREVIEWS.get(key);
        if (cached != null) {
            preview.setImageBitmap(cached);
            ready.run();
            return;
        }
        var request = new PreviewRequest();
        preview.setTag(request);
        previewExecutor.execute(() -> {
            if (request.replaced || !current.getAsBoolean()) return;
            Bitmap bitmap = PREVIEWS.get(key);
            if (bitmap == null) {
                bitmap = decodePreview(key);
                if (bitmap == null) return;
                PREVIEWS.put(key, bitmap);
            }
            Bitmap loaded = bitmap;
            runOnUiThread(() -> {
                if (!isDestroyed() && !request.replaced && current.getAsBoolean()) {
                    preview.setImageBitmap(loaded);
                    ready.run();
                }
            });
        });
    }

    private static Bitmap decodePreview(String path) {
        try (FileInputStream input = new FileInputStream(path)) {
            var descriptor = input.getFD();
            var options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFileDescriptor(descriptor, null, options);
            int longestSide = Math.max(options.outWidth, options.outHeight);
            if (longestSide <= 0) return null;
            options.inJustDecodeBounds = false;
            options.inSampleSize = previewSampleSize(longestSide);
            return BitmapFactory.decodeFileDescriptor(descriptor, null, options);
        } catch (IOException missing) {
            return null;
        }
    }

    private static int previewSampleSize(int longestSide) {
        int sampleSize = 1;
        while (longestSide / sampleSize > 128) sampleSize *= 2;
        return sampleSize;
    }

    private List<File> previewFilesFor(PackStore.Source source, int maxCount) {
        List<File> result = new ArrayList<>();
        int remaining = source.stickerCount();
        originals:
        for (PackStore.Pack pack : source.packs()) {
            for (PackStore.Sticker sticker : pack.stickers()) {
                if (remaining-- == 0) break originals;
                try {
                    File file = store.asset(source.name(), sticker.file());
                    if (file.isFile()) {
                        result.add(file);
                        if (result.size() >= maxCount) return result;
                    }
                } catch (IllegalArgumentException ignored) {
                    // Ignore invalid asset paths in saved metadata.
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

    private void showStickerGallery(PackStore.Source source) {
        if (source == null || source.packs().isEmpty()) {
            showStatus("This pack has no stickers to view.", true);
            return;
        }

        StickerGallery gallery = new StickerGallery(source);
        openGallery = gallery;
        showDialog(gallery.dialog, () -> {
            gallery.previewRevision = null;
            if (openGallery == gallery) openGallery = null;
        });
    }

    private final class StickerGallery extends BaseAdapter {
        private final String sourceName;
        private final GridView grid;
        private final Spinner rangeSelector;
        private final AlertDialog dialog;
        private final int tileColor;
        private List<PackStore.Sticker> stickers;
        private List<StickerRange> ranges = Collections.emptyList();
        private StickerRange visibleRange;
        private String title;
        private volatile Object previewRevision = new Object();

        StickerGallery(PackStore.Source source) {
            sourceName = source.name();
            title = source.title();
            stickers = source.originalStickers();
            visibleRange = new StickerRange(0, 0, stickers.size());
            tileColor = color(com.google.android.material.R.attr.colorSurfaceContainerLow, Color.rgb(236, 242, 238));

            rangeSelector = new Spinner(MainActivity.this, Spinner.MODE_DIALOG);
            rangeSelector.setPrompt(getString(R.string.gallery_sticker_range));
            rangeSelector.setMinimumHeight(dp(48));
            updateRanges(source);
            rangeSelector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                    if (position >= ranges.size()) return;
                    StickerRange selected = ranges.get(position);
                    if (!visibleRange.equals(selected)) {
                        visibleRange = selected;
                        updateGrid(0, 0);
                    }
                }

                @Override public void onNothingSelected(AdapterView<?> parent) {}
            });

            grid = new GridView(MainActivity.this);
            grid.setNumColumns(GridView.AUTO_FIT);
            grid.setColumnWidth(dp(80));
            grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
            grid.setHorizontalSpacing(dp(8));
            grid.setVerticalSpacing(dp(8));
            grid.setPadding(dp(20), dp(12), dp(20), dp(8));
            grid.setClipToPadding(false);
            grid.setAdapter(this);

            LinearLayout content = column();
            LinearLayout.LayoutParams selectorLayout = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            selectorLayout.setMarginStart(dp(20));
            selectorLayout.setMarginEnd(dp(20));
            content.addView(rangeSelector, selectorLayout);
            content.addView(grid, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            dialog = new MaterialAlertDialogBuilder(MainActivity.this)
                    .setTitle(title)
                    .setView(content)
                    .setPositiveButton("Close", null)
                    .create();
        }

        void refresh(PackStore.Source source) {
            if (source == null || source.packs().isEmpty()) {
                dialog.dismiss();
                showStatus("This sticker pack is no longer available.", true);
                return;
            }
            if (!title.equals(source.title())) {
                title = source.title();
                dialog.setTitle(title);
            }
            List<PackStore.Sticker> updatedStickers = source.originalStickers();
            boolean stickersChanged = !stickers.equals(updatedStickers);
            StickerRange previousRange = visibleRange;
            stickers = updatedStickers;
            updateRanges(source);
            if (!stickersChanged && previousRange.equals(visibleRange)) return;

            boolean samePart = previousRange.part() == visibleRange.part();
            View first = grid.getChildAt(0);
            int offset = samePart && first != null ? first.getTop() - grid.getPaddingTop() : 0;
            updateGrid(samePart ? grid.getFirstVisiblePosition() : 0, offset);
        }

        private void updateRanges(PackStore.Source source) {
            List<StickerRange> updatedRanges = new ArrayList<>();
            updatedRanges.add(new StickerRange(0, 0, stickers.size()));
            int start = 0;
            for (int index = 0; index < source.packs().size() && start < stickers.size(); index++) {
                int end = Math.min(start + source.packs().get(index).stickers().size(), stickers.size());
                if (start < end) updatedRanges.add(new StickerRange(index + 1, start, end));
                start = end;
            }
            if (ranges.equals(updatedRanges)) return;
            ranges = updatedRanges;
            int selected = 0;
            if (ranges.size() > 2) {
                for (int index = 1; index < ranges.size(); index++) {
                    if (ranges.get(index).part() == visibleRange.part()) {
                        selected = index;
                        break;
                    }
                }
            }
            visibleRange = ranges.get(selected);
            rangeSelector.setVisibility(ranges.size() > 2 ? View.VISIBLE : View.GONE);
            List<String> labels = new ArrayList<>();
            labels.add(getString(R.string.gallery_all_stickers));
            for (int index = 1; index < ranges.size(); index++) {
                StickerRange range = ranges.get(index);
                labels.add(getString(R.string.gallery_part, range.part(), range.start() + 1, range.end()));
            }
            ArrayAdapter<String> options = new ArrayAdapter<>(MainActivity.this,
                    android.R.layout.simple_spinner_item, labels);
            options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            rangeSelector.setAdapter(options);
            rangeSelector.setSelection(selected);
        }

        private void updateGrid(int position, int offset) {
            previewRevision = new Object();
            notifyDataSetChanged();
            if (getCount() > 0) grid.setSelectionFromTop(Math.min(position, getCount() - 1), offset);
        }

        @Override public int getCount() { return visibleRange.end() - visibleRange.start(); }
        @Override public PackStore.Sticker getItem(int position) { return stickers.get(visibleRange.start() + position); }
        @Override public long getItemId(int position) { return visibleRange.start() + position; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            ImageView image;
            if (recycled instanceof ImageView existing) {
                image = existing;
            } else {
                image = new ImageView(MainActivity.this);
                image.setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(88)));
                image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                image.setPadding(dp(8), dp(8), dp(8), dp(8));
                image.setBackground(roundedRect(tileColor, 12, Color.TRANSPARENT));
            }
            PackStore.Sticker sticker = getItem(position);
            String label = "Sticker " + (visibleRange.start() + position + 1) + " of " + stickers.size();
            if (!TextUtils.isEmpty(sticker.emoji())) label += ", " + sticker.emoji().replace(",", " ");
            image.setContentDescription(label);
            clearStickerPreview(image);
            Object revision = previewRevision;
            if (revision != null) {
                try {
                    loadStickerPreview(image, store.asset(sourceName, sticker.file()),
                            () -> revision == previewRevision);
                } catch (IllegalArgumentException ignored) {
                    // Keep the original position visible if a saved asset path is invalid.
                }
            }
            return image;
        }
    }

    private void showDialog(AlertDialog dialog) {
        showDialog(dialog, () -> {});
    }

    private void showDialog(AlertDialog dialog, Runnable didDismiss) {
        dialogs.add(dialog);
        dialog.setOnDismissListener(dismissed -> {
            dialogs.remove(dismissed);
            didDismiss.run();
            library.post(this::drainPendingImports);
        });
        dialog.show();
    }

    private void showSettings() {
        String[] options = SyncEngine.bundledServerUrl().isEmpty()
                ? new String[]{"Telegram account", "Sticker Fiesta server", "Privacy policy"}
                : new String[]{"Telegram account", "Privacy policy"};
        showDialog(new MaterialAlertDialogBuilder(this)
                .setTitle("Settings")
                .setItems(options, (dialog, index) -> {
                    if (index == 0) showTelegramSettings(null);
                    else if (index == options.length - 1) showPrivacyPolicy();
                    else showServerUrlDialog(null);
                })
                .setNegativeButton("Close", null)
                .create());
    }

    private void showPrivacyPolicy() {
        WebView document = new WebView(this);
        document.setBackgroundColor(Color.TRANSPARENT);
        var settings = document.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true);
        document.loadUrl("file:///android_asset/PrivacyPolicy.html");

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Privacy policy")
                .setView(document)
                .setPositiveButton("Close", null)
                .create();
        showDialog(dialog, () -> {
            if (document.getParent() instanceof ViewGroup parent) parent.removeView(document);
            document.destroy();
        });
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
    }

    private void showImportSources() {
        loadProviderCatalog("Checking import sources…", this::presentImportSources);
    }

    private void presentImportSources(ServerClient.ProvidersCatalog catalog) {
        boolean signedIn = SyncEngine.session(this) != null;
        Runnable openTelegram = () -> showTrackTelegramDialog("");
        List<ImportSource> sources = new ArrayList<>();
        List<ImportSource> needsSetup = new ArrayList<>();
        boolean telegramNeedsSetup = catalog != null && catalog.sources().stream()
                .anyMatch(entry -> "telegram".equals(entry.id()) && !entry.configured());
        if (telegramNeedsSetup) {
            needsSetup.add(importSetupRequired("Telegram"));
        } else {
            sources.add(new ImportSource("Telegram", signedIn ? openTelegram : () -> showTelegramSettings(openTelegram)));
        }
        sources.add(new ImportSource("WhatsApp", this::showWhatsAppGetDialog));
        if (catalog == null) {
            for (LinkSource source : LINK_SOURCES) sources.add(serverImportSource(source));
        } else {
            Set<String> seen = new LinkedHashSet<>(List.of("telegram", "whatsapp"));
            for (var entry : catalog.sources()) {
                if (!entry.isDisplayable() || !seen.add(entry.id())) continue;
                LinkSource source = LINK_SOURCES.stream().filter(known -> known.id().equals(entry.id())).findFirst()
                        .orElseGet(() -> new LinkSource(entry.id(), entry.label(),
                                entry.hint().isEmpty() ? "Pack link or ID" : entry.hint(), entry.description()));
                if (entry.configured()) {
                    sources.add(serverImportSource(source));
                } else {
                    needsSetup.add(importSetupRequired(source.label()));
                }
            }
        }
        sources.addAll(needsSetup);

        showDialog(new MaterialAlertDialogBuilder(this)
                .setTitle("Choose a source")
                .setItems(sources.stream().map(ImportSource::name).toArray(String[]::new),
                        (dialog, index) -> sources.get(index).open().run())
                .setNegativeButton("Cancel", null)
                .create());
    }

    private ImportSource serverImportSource(LinkSource source) {
        return new ImportSource(source.label(), () -> showServerProviderGetDialog(
                source.id(), "Get from " + source.label(), source.hint(), source.instructions()));
    }

    private ImportSource importSetupRequired(String provider) {
        return new ImportSource(provider + " · Setup required", () -> showProviderSetupRequired(provider, "importing"));
    }

    private void showSendDestinations(PackStore.Source source) {
        String[] actions = {"Add to WhatsApp", "Publish to a provider", "Export a file"};
        showDialog(new MaterialAlertDialogBuilder(this)
                .setTitle("Send " + source.title())
                .setItems(actions, (dialog, index) -> {
                    switch (index) {
                        case 0 -> chooseWhatsAppPart(source);
                        case 1 -> choosePublishingDestination(source);
                        case 2 -> chooseFileExport(source);
                    }
                })
                .setNegativeButton("Cancel", null)
                .create());
    }

    private void chooseWhatsAppPart(PackStore.Source source) {
        List<PackStore.Pack> parts = source.packs();
        if (parts.isEmpty() || checkingWhatsAppParts) return;
        chooseWhatsAppClient(parts.get(0), client -> {
            WhatsAppHandoff handoff = new WhatsAppHandoff(source.name(), client);
            boolean resuming = client.equals(whatsAppResume.clientFor(source.name()));
            if (parts.size() == 1 && !resuming) launchWhatsAppImport(parts.get(0), handoff);
            else showWhatsAppParts(handoff, resuming, null);
        });
    }

    private void resumeWhatsAppImport(String name) {
        if (checkingWhatsAppParts) return;
        PackStore.Source source = store.find(name);
        String client = whatsAppResume.clientFor(name);
        if (source == null || source.packs().isEmpty()) {
            showStatus("This pack is no longer available in your library.", true);
            return;
        }
        if (client == null) {
            chooseWhatsAppPart(source);
            return;
        }
        Intent intent = whatsAppImportIntent(source.packs().get(0)).setPackage(client);
        if (intent.resolveActivity(getPackageManager()) == null) {
            chooseWhatsAppPart(source);
            return;
        }
        showWhatsAppParts(new WhatsAppHandoff(name, client), true, null);
    }

    private void showWhatsAppParts(WhatsAppHandoff handoff, boolean returningFromWhatsApp, String notice) {
        if (checkingWhatsAppParts) return;
        checkingWhatsAppParts = true;
        String client = handoff.client();
        String clientName = whatsappClientName(client);
        String authority = WhatsAppStickerProvider.authority(this);
        showStatus("Checking parts in " + clientName + "…", false);
        whatsappExecutor.execute(() -> {
            PackStore.Source source = store.find(handoff.source());
            List<WhatsAppInstallStatus.Part> parts = new ArrayList<>();
            if (source != null) {
                for (PackStore.Pack pack : source.packs()) {
                    if (Thread.currentThread().isInterrupted()) return;
                    var status = WhatsAppInstallStatus.query(getContentResolver(), client, authority, pack.id());
                    parts.add(new WhatsAppInstallStatus.Part(pack, status));
                }
            }
            PackStore.Source latest = store.find(handoff.source());
            runOnUiThread(() -> {
                checkingWhatsAppParts = false;
                if (isFinishing() || isDestroyed()) return;
                if (latest == null || latest.packs().isEmpty()) {
                    showStatus("This pack is no longer in your library.", true);
                    return;
                }
                if (source == null || !latest.packs().equals(source.packs())) {
                    showWhatsAppParts(handoff, returningFromWhatsApp, "Pack updated. Choose a part again.");
                    return;
                }
                String progress = WhatsAppInstallStatus.progressLabel(parts, clientName);
                var returnState = WhatsAppInstallStatus.returningState(parts,
                        whatsAppResume.revisionFor(handoff.source(), client));
                if (returningFromWhatsApp && returnState == WhatsAppInstallStatus.ReturnState.COMPLETE) {
                    whatsAppResume.clear(handoff.source(), client);
                    renderLibrary();
                    showStatus(progress + ".", false);
                    return;
                }
                boolean reviewUpdate = returnState == WhatsAppInstallStatus.ReturnState.REVIEW_UPDATE;
                boolean canFinishReview = reviewUpdate
                        && parts.stream().allMatch(part -> part.status() == WhatsAppInstallStatus.ADDED);
                String[] labels = WhatsAppInstallStatus.partLabels(parts, clientName, reviewUpdate);
                showStatus(null, false);
                String heading = reviewUpdate ? "Pack updated during import"
                        : (notice == null ? progress : notice + "\n" + progress);
                var builder = new MaterialAlertDialogBuilder(this)
                        .setTitle(heading)
                        .setItems(labels, (dialog, index) -> launchWhatsAppImport(parts.get(index).pack(), handoff))
                        .setNegativeButton(canFinishReview ? "Finish review" : "Done", (dialog, index) -> {
                            if (!canFinishReview) return;
                            PackStore.Source reviewed = store.find(handoff.source());
                            if (reviewed == null || !reviewed.packs().equals(latest.packs())) {
                                showWhatsAppParts(handoff, false, "Pack updated. Choose a part again.");
                                return;
                            }
                            whatsAppResume.clear(handoff.source(), client);
                            renderLibrary();
                        });
                int next = WhatsAppInstallStatus.firstNotAddedPartIndex(parts);
                if (next >= 0) {
                    builder.setPositiveButton("Add Part " + (next + 1),
                            (unused, which) -> launchWhatsAppImport(parts.get(next).pack(), handoff));
                }
                showDialog(builder.create());
            });
        });
    }

    private void choosePublishingDestination(PackStore.Source source) {
        if (SyncEngine.lastServerUrl(this).isEmpty()) {
            showServerUrlDialog(() -> choosePublishingDestination(source));
            return;
        }
        loadProviderCatalog("Checking publishing destinations…",
                catalog -> showPublishingOptions(source,
                        receiverOptions(catalog == null ? null : catalog.publishingReceivers(), PUBLISH_DESTINATIONS)));
    }

    private void loadProviderCatalog(String label, Consumer<ServerClient.ProvidersCatalog> present) {
        if (busy) return;
        String serverUrl = SyncEngine.lastServerUrl(this);
        if (serverUrl.isEmpty()) {
            present.accept(null);
            return;
        }
        runWork(label, () -> {
            ServerClient.ProvidersCatalog catalog;
            try {
                catalog = SyncEngine.clientForServer(this, serverUrl).getProviders();
            } catch (IOException unavailable) {
                catalog = null;
            }
            var result = catalog;
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed() && serverUrl.equals(SyncEngine.lastServerUrl(this))) {
                    present.accept(result);
                }
            });
            return catalog == null ? "Could not check provider availability. Showing built-in options." : null;
        });
    }

    private static List<ReceiverOption> receiverOptions(List<ServerClient.ProviderEntry> entries, ExportTarget[] builtIn) {
        List<ReceiverOption> options = new ArrayList<>();
        if (entries == null) {
            for (ExportTarget target : builtIn) options.add(new ReceiverOption(target, true));
            return options;
        }
        for (var entry : entries) {
            String hint = entry.targetHint().isEmpty() ? "Destination" : entry.targetHint();
            ExportTarget target = java.util.Arrays.stream(builtIn)
                    .filter(known -> known.id().equals(entry.id())).findFirst()
                    .orElseGet(() -> new ExportTarget(entry.id(), entry.label(), entry.description(), hint));
            options.add(new ReceiverOption(target, entry.configured()));
        }
        return options;
    }

    private void showPublishingOptions(PackStore.Source source, List<ReceiverOption> options) {
        var picker = new MaterialAlertDialogBuilder(this).setTitle("Publish to a provider");
        if (options.isEmpty()) {
            showDialog(picker.setMessage("This Sticker Fiesta server lists no publishing destinations.")
                    .setPositiveButton("OK", null).create());
            return;
        }
        String[] labels = options.stream().map(ReceiverOption::label).toArray(String[]::new);
        showDialog(picker.setItems(labels, (dialog, index) -> {
                    var option = options.get(index);
                    if (option.configured()) {
                        showPublishTargetDialog(source, option.target());
                    } else {
                        showProviderSetupRequired(option.target().label(), "publishing");
                    }
                })
                .setNegativeButton("Cancel", null).create());
    }

    private void showProviderSetupRequired(String provider, String action) {
        showDialog(new MaterialAlertDialogBuilder(this).setTitle(provider)
                .setMessage("Ask your Sticker Fiesta server operator to configure " + provider + " before " + action + ".")
                .setPositiveButton("OK", null).create());
    }

    private void chooseFileExport(PackStore.Source source) {
        String conversion = SyncEngine.lastServerUrl(this).isEmpty()
                ? "Set up server for conversion" : "Convert for another app";
        showDialog(new MaterialAlertDialogBuilder(this)
                .setTitle("Export a file")
                .setItems(new String[]{"Save Sticker Fiesta backup", conversion}, (dialog, index) -> {
                    if (index == 0) chooseBackupFile(source);
                    else chooseFileConversion(source);
                })
                .setNegativeButton("Cancel", null)
                .create());
    }

    private void chooseFileConversion(PackStore.Source source) {
        if (SyncEngine.lastServerUrl(this).isEmpty()) {
            showServerUrlDialog(() -> chooseFileConversion(source));
            return;
        }
        loadProviderCatalog("Checking export formats…", catalog -> showFileConversionOptions(source,
                receiverOptions(catalog == null ? null : catalog.fileExportReceivers(), FILE_EXPORTS)));
    }

    private void showFileConversionOptions(PackStore.Source source, List<ReceiverOption> options) {
        var picker = new MaterialAlertDialogBuilder(this).setTitle("Convert for another app");
        if (options.isEmpty()) {
            showDialog(picker.setMessage("This Sticker Fiesta server lists no conversion formats.")
                    .setPositiveButton("OK", null).create());
            return;
        }
        String[] labels = options.stream().map(ReceiverOption::label).toArray(String[]::new);
        showDialog(picker.setItems(labels, (dialog, index) -> {
                    var option = options.get(index);
                    var target = option.target();
                    if (option.configured()) sendPackViaServer(source, target.id(), "", target.label());
                    else showProviderSetupRequired(target.label(), "converting files");
                })
                .setNegativeButton("Cancel", null)
                .create());
    }

    private void chooseBackupFile(PackStore.Source source) {
        if (busy || pendingBackupSource != null) return;
        String filename = source.title().replaceAll("[/\\\\:*?\"<>|\\p{C}\\p{Zl}\\p{Zp}]", "_").trim();
        if (filename.isEmpty()) filename = "Sticker pack";
        if (filename.codePointCount(0, filename.length()) > 50) {
            filename = filename.substring(0, filename.offsetByCodePoints(0, 50)).trim();
        }
        pendingBackupSource = source.name();
        try {
            backupFileLauncher.launch(filename + ".stickerfiesta");
        } catch (ActivityNotFoundException error) {
            pendingBackupSource = null;
            showStatus("Android could not open the save picker.", true);
            drainPendingImports();
        }
    }

    private void saveOfflinePack(Uri destination) {
        String sourceName = pendingBackupSource;
        pendingBackupSource = null;
        if (sourceName == null || destination == null) {
            drainPendingImports();
            return;
        }
        if (!android.content.ContentResolver.SCHEME_CONTENT.equals(destination.getScheme())) {
            showStatus("Sticker Fiesta could not write to the selected location.", true);
            drainPendingImports();
            return;
        }
        runWork("Saving sticker pack…", () -> {
            try {
                PackStore.Source source = store.find(sourceName);
                if (source == null) throw new IOException("This sticker pack is no longer available.");
                try (var backup = PackFile.stageExport(this, store, source, PackFile.ExportPurpose.BACKUP);
                     var output = getContentResolver().openOutputStream(destination, "wt")) {
                    if (output == null) throw new IOException("Could not write to the selected location.");
                    Files.copy(backup.path(), output);
                }
                return "Saved \"" + source.title() + "\".";
            } catch (IOException | SecurityException error) {
                // ACTION_CREATE_DOCUMENT creates a new file, so remove an incomplete backup when supported.
                try {
                    if (DocumentsContract.isDocumentUri(this, destination)) {
                        DocumentsContract.deleteDocument(getContentResolver(), destination);
                    }
                } catch (IOException | RuntimeException ignored) {
                }
                if (error instanceof IOException io) throw io;
                throw new IOException("Sticker Fiesta could not write to the selected location.", error);
            }
        });
    }

    private void showWhatsAppGetDialog() {
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), dp(4));
        form.addView(styledText(
                "Paste a public WhatsApp pack link or pick a WhatsApp pack archive.",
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
        showDialog(dialog);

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
        setBusy(true, WhatsAppCatalogImport.FETCHING_MESSAGE);
        catalogImport.start(this, rawLink);
    }

    private void showServerProviderGetDialog(String providerId, String title, String hint, String description) {
        String serverUrl = SyncEngine.lastServerUrl(this);
        if (serverUrl.isEmpty()) {
            showServerUrlDialog(this::showImportSources);
            return;
        }
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), dp(4));
        if (!description.isEmpty()) form.addView(styledText(description, 14, muted, false));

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
        showDialog(dialog);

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
            PackStore.Source saved = PackFile.importDownloadedPack(this, providerId, null,
                    output -> client.fetchMobilePack(providerId, reference, "", output));
            return "Imported \"" + saved.title() + "\" from " + saved.providerLabel() + ".";
        });
    }

    private void showPublishTargetDialog(PackStore.Source source, ExportTarget destination) {
        String serverUrl = SyncEngine.lastServerUrl(this);
        if (serverUrl.isEmpty()) {
            showServerUrlDialog(() -> choosePublishingDestination(source));
            return;
        }
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), dp(4));
        if (!destination.description().isEmpty()) form.addView(styledText(destination.description(), 14, muted, false));

        TextInputLayout inputLayout = new TextInputLayout(this);
        inputLayout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        inputLayout.setBoxCornerRadii(dp(14), dp(14), dp(14), dp(14));
        inputLayout.setHint(destination.targetHint());

        TextInputEditText field = new TextInputEditText(inputLayout.getContext());
        field.setSingleLine(true);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        inputLayout.addView(field);
        addFull(form, inputLayout, 14);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(destination.label())
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Publish", null)
                .create();
        showDialog(dialog);

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String target = field.getText() == null ? "" : field.getText().toString().trim();
            if (target.isEmpty()) {
                inputLayout.setError("Enter the destination target.");
                return;
            }
            dialog.dismiss();
            sendPackViaServer(source, destination.id(), target, destination.label());
        });
    }

    private void sendPackViaServer(PackStore.Source source, String receiverId, String target, String label) {
        if (busy) return;
        String serverUrl = SyncEngine.lastServerUrl(this);
        if (serverUrl.isEmpty()) {
            showServerUrlDialog(() -> sendPackViaServer(source, receiverId, target, label));
            return;
        }
        String failureTitle = target.isEmpty() ? "Could not export pack" : "Check publishing status";
        runWork("Sending \"" + source.title() + "\" to " + label + "…", null, failureTitle, () -> {
            PackStore.Source current = store.find(source.name());
            if (current == null) throw new IOException("This sticker pack is no longer available.");
            ServerClient client = SyncEngine.clientForServer(this, serverUrl);
            ServerClient.SendResult result;
            try (var pack = PackFile.stageExport(this, store, current, PackFile.ExportPurpose.TRANSFER)) {
                result = client.sendPackToReceiver(pack.path(), receiverId, target, current.title());
            }
            String provider = switch (receiverId) {
                case "telegram", "telegram-update" -> "Telegram";
                default -> label;
            };
            String publicationUrl = result.publicationUrl();
            if (!publicationUrl.isEmpty()) {
                runOnUiThread(() -> showPublishedPackDialog(provider, publicationUrl, result));
                return "Published to " + provider + ".";
            }
            if (!result.publishResult().isEmpty()) {
                runOnUiThread(() -> showProviderReportDialog(provider, result));
                return "Response received from " + provider + ".";
            }
            runOnUiThread(() -> showDownloadReadyDialog(result));
            return result.downloadNotice().isEmpty() ? "Export ready." : result.downloadNotice();
        });
    }

    private void showPublishedPackDialog(String provider, String url, ServerClient.SendResult result) {
        if (isFinishing() || isDestroyed()) return;
        var dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Published to " + provider)
                .setNegativeButton("Close", null)
                .setPositiveButton("Open in " + provider, (d, w) -> openExternal(url));
        String guidance = exportDownloadDetails("", result);
        if (!guidance.isEmpty()) dialog.setMessage(guidance);
        if (!result.downloadUrl().isEmpty()) {
            dialog.setNeutralButton("Downloads", (d, w) -> openExportDownload(result));
        }
        showDialog(dialog.create());
    }

    private void showProviderReportDialog(String provider, ServerClient.SendResult result) {
        if (isFinishing() || isDestroyed()) return;
        var builder = new MaterialAlertDialogBuilder(this)
                .setTitle("Response from " + provider)
                .setMessage(exportDownloadDetails(result.publishResult(), result))
                .setNeutralButton("Copy report", null)
                .setNegativeButton("Close", null);
        if (!result.downloadUrl().isEmpty()) builder.setPositiveButton("Download export", null);
        AlertDialog dialog = builder.create();
        showDialog(dialog);
        TextView message = dialog.findViewById(android.R.id.message);
        if (message != null) message.setTextIsSelectable(true);
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            var clipboard = getSystemService(ClipboardManager.class);
            if (clipboard == null) return;
            clipboard.setPrimaryClip(ClipData.newPlainText("Provider report", result.publishResult()));
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                Toast.makeText(this, "Report copied.", Toast.LENGTH_SHORT).show();
            }
        });
        if (!result.downloadUrl().isEmpty()) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> openExportDownload(result));
        }
    }

    private void showDownloadReadyDialog(ServerClient.SendResult result) {
        if (isFinishing() || isDestroyed()) return;
        int count = result.stickerCount();
        int fileCount = result.downloads().size();
        int firstPart = fileCount > 0 ? result.downloads().get(0).partNumber() : 0;
        boolean hasBundle = result.hasBundleDownload();
        boolean hasChoices = result.hasDownloadChoices();
        String fileType = firstPart > 0 ? "part" : "file";
        String details = hasChoices
                ? fileCount + " " + fileType + (fileCount == 1 ? "" : "s")
                : firstPart > 0 ? result.downloads().get(0).label() : result.downloadName();
        if (count > 0 && result.downloadNotice().isEmpty()) {
            details += "\n" + count + (count == 1 ? " sticker" : " stickers");
        }
        String downloadLabel = "Download";
        if (hasBundle) downloadLabel = "Download all (ZIP)";
        else if (hasChoices) downloadLabel = "Download files";
        else if (firstPart > 0) downloadLabel = "Download Part " + firstPart;
        var builder = new MaterialAlertDialogBuilder(this)
                .setTitle(result.downloadNotice().isEmpty() ? "Export ready" : "Available downloads")
                .setMessage(exportDownloadDetails(details, result))
                .setNegativeButton("Close", null)
                .setPositiveButton(downloadLabel, null);
        if (hasBundle) {
            builder.setNeutralButton(firstPart > 0 ? "Individual parts" : "Individual files",
                    (d, w) -> showExportDownloadChoices(result, false));
        }
        AlertDialog dialog = builder.create();
        showDialog(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (hasBundle) openExternal(result.downloadUrl());
            else openExportDownload(result);
        });
    }

    private static String exportDownloadDetails(String summary, ServerClient.SendResult result) {
        var paragraphs = new ArrayList<String>();
        if (!summary.isEmpty()) paragraphs.add(summary);
        if (!result.downloadNotice().isEmpty()) paragraphs.add(result.downloadNotice());
        if (!result.handoffInstructions().isEmpty()) paragraphs.add(result.handoffInstructions());
        return String.join("\n\n", paragraphs);
    }

    private void openExportDownload(ServerClient.SendResult result) {
        if (!result.hasDownloadChoices()) {
            openExternal(result.downloadUrl());
            return;
        }
        showExportDownloadChoices(result, result.hasBundleDownload());
    }

    private void showExportDownloadChoices(ServerClient.SendResult result, boolean includeBundle) {
        List<String> labels = new ArrayList<>();
        if (includeBundle) labels.add("Download all (ZIP)");
        for (var file : result.downloads()) labels.add(file.label());
        showDialog(new MaterialAlertDialogBuilder(this)
                .setTitle("Choose a download")
                .setItems(labels.toArray(new String[0]), (dialog, index) -> {
                    int fileIndex = includeBundle ? index - 1 : index;
                    openExternal(fileIndex < 0 ? result.downloadUrl() : result.downloads().get(fileIndex).url());
                })
                .setNegativeButton("Close", null)
                .create());
    }

    private void showServerUrlDialog(Runnable afterSave) {
        showServerUrlDialog(afterSave, null);
    }

    private void showServerUrlDialog(Runnable afterSave, Runnable cancelImport) {
        boolean forFileImport = cancelImport != null;
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));
        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), dp(4));
        String description = forFileImport
                ? "This file needs a Sticker Fiesta server for conversion."
                : "Enter your Sticker Fiesta server address to enable Telegram, Signal, Discord, Matrix, Slack, Teams, and cross-platform exports.";
        form.addView(styledText(description, 14, muted, false));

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
                .setNegativeButton("Cancel", (ignored, which) -> {
                    if (forFileImport) cancelImport.run();
                })
                .setPositiveButton("Save", null)
                .create();
        if (forFileImport) dialog.setOnCancelListener(ignored -> cancelImport.run());
        showDialog(dialog);

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String raw = field.getText() == null ? "" : field.getText().toString().trim();
            if (forFileImport && raw.isEmpty()) {
                inputLayout.setError("Enter a server address.");
                return;
            }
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
        showDialog(dialog);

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

    private void sourceActions(PackStore.Source source) {
        List<String> labels = new ArrayList<>();
        List<Runnable> handlers = new ArrayList<>();
        if (!source.packs().isEmpty()) {
            labels.add("View stickers");
            handlers.add(() -> showStickerGallery(source));
            labels.add("Send to provider…");
            handlers.add(() -> showSendDestinations(source));
        }
        if (!source.isFile()) {
            labels.add("Sync now");
            handlers.add(() -> syncOne(source));
        }
        labels.add(source.isFile() ? "Remove pack" : "Stop tracking");
        handlers.add(() -> confirmRemoval(source));
        showDialog(new MaterialAlertDialogBuilder(this)
                .setTitle(source.title())
                .setItems(labels.toArray(new String[0]), (dialog, which) -> handlers.get(which).run())
                .create());
    }

    private void confirmRemoval(PackStore.Source source) {
        String message = source.isFile()
                ? "Sticker Fiesta will delete this imported pack from its library. Any copy already added to WhatsApp stays there."
                : "Sticker Fiesta will stop checking this pack and remove its local copies. Any copy already added to WhatsApp stays there.";
        showDialog(new MaterialAlertDialogBuilder(this)
                .setTitle((source.isFile() ? "Remove " : "Stop tracking ") + source.title() + "?")
                .setMessage(message)
                .setNegativeButton("Cancel", null)
                .setPositiveButton(source.isFile() ? "Remove" : "Stop tracking", (dialog, which) ->
                        runWork("Removing pack…", () -> {
                            store.remove(source.name());
                            whatsAppResume.clear(source.name());
                            SyncJob.schedule(this);
                            SyncEngine.notifyProvider(this, Collections.emptyList(), source.packs());
                            SyncEngine.notifyChange(this);
                            return source.isFile() ? "Pack removed." : "Stopped tracking " + source.title() + ".";
                        }))
                .create());
    }

    private void addTelegramPack(String name) {
        if (busy) return;
        SyncEngine.Session session = SyncEngine.session(this);
        if (session == null) {
            showTelegramSettings(() -> addTelegramPack(name));
            return;
        }
        runWork("Preparing the pack…", () -> {
            try {
                SyncEngine.addTelegramPack(this, name, session, () -> false);
            } finally {
                SyncJob.schedule(this);
            }
            return "Pack is ready.";
        });
    }

    private void syncBotPacks() {
        if (busy || syncingBotPacks || isDestroyed() || isFinishing()) return;
        SyncEngine.Session session = SyncEngine.session(this);
        if (session == null) return;
        syncingBotPacks = true;
        SyncEngine.QUEUE.execute(() -> {
            try {
                ServerClient client;
                try {
                    client = new ServerClient(session.serverUrl(), session.sessionToken());
                } catch (IllegalArgumentException ignored) {
                    return;
                }
                List<ServerClient.TrackedBotPack> remotePacks;
                try {
                    remotePacks = client.trackedTelegramPacks();
                } catch (IOException ignored) {
                    return;
                }
                SyncEngine.Session active = SyncEngine.session(this);
                if (active == null || !active.equals(session)) return;

                List<PackStore.Source> localSources = store.list();
                Set<String> existingReady = new LinkedHashSet<>();
                List<String> orderKeys = new ArrayList<>();
                for (PackStore.Source source : localSources) {
                    String key = PackOrder.normalizeKey(source.name());
                    orderKeys.add(key);
                    if (!source.isFile() && !source.packs().isEmpty()) {
                        existingReady.add(key);
                    }
                }
                List<ServerClient.TrackedBotPack> missing = new ArrayList<>();
                for (ServerClient.TrackedBotPack pack : remotePacks) {
                    String key = PackOrder.normalizeKey(pack.reference());
                    if (existingReady.add(key)) {
                        missing.add(pack);
                        orderKeys.add(key);
                    }
                }
                if (missing.isEmpty()) return;

                SyncEngine.recordPackOrder(this, orderKeys);
                pendingRemotePacks.clear();
                pendingRemotePacks.addAll(missing);
                runOnUiThread(() -> {
                    setBusy(true, "Syncing " + missing.size() + (missing.size() == 1 ? " pack…" : " packs…"));
                    renderLibrary();
                });

                List<Future<?>> coverTasks = new ArrayList<>();
                for (ServerClient.TrackedBotPack pack : missing) {
                    String coverPath = pack.coverUrl();
                    if (coverPath == null || coverPath.isEmpty()) continue;
                    String key = PackOrder.normalizeKey(pack.reference());
                    if (remoteCoverImages.containsKey(key)) continue;
                    coverTasks.add(coverExecutor.submit(() -> {
                        try {
                            byte[] data = client.fetchCover(coverPath);
                            Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length);
                            if (bitmap != null) {
                                remoteCoverImages.put(key, bitmap);
                                coverRevision++;
                                runOnUiThread(this::renderLibrary);
                            }
                        } catch (IOException ignored) {
                        }
                    }));
                }

                int imported = 0;
                try {
                    var completion = new ExecutorCompletionService<String>(SyncEngine.PACK_SYNC_POOL);
                    int nextIndex = 0;
                    int inFlight = 0;
                    int limit = Math.min(SyncEngine.PACK_SYNC_CONCURRENCY, missing.size());
                    while (nextIndex < limit) {
                        String ref = missing.get(nextIndex++).reference();
                        completion.submit(() -> {
                            try {
                                SyncEngine.syncRemoteTelegramPack(this, ref, session, () -> isDestroyed());
                                return ref;
                            } catch (IOException error) {
                                return "";
                            }
                        });
                        inFlight++;
                    }
                    while (inFlight > 0) {
                        Future<String> finished = completion.take();
                        inFlight--;
                        String completedRef = "";
                        try {
                            completedRef = finished.get();
                        } catch (Exception ignored) {
                        }
                        if (!completedRef.isEmpty()) {
                            imported++;
                            String key = PackOrder.normalizeKey(completedRef);
                            pendingRemotePacks.removeIf(p -> PackOrder.normalizeKey(p.reference()).equals(key));
                            runOnUiThread(this::renderLibrary);
                        }
                        if (nextIndex < missing.size() && !isDestroyed()) {
                            String ref = missing.get(nextIndex++).reference();
                            completion.submit(() -> {
                                try {
                                    SyncEngine.syncRemoteTelegramPack(this, ref, session, () -> isDestroyed());
                                    return ref;
                                } catch (IOException error) {
                                    return "";
                                }
                            });
                            inFlight++;
                        }
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    for (Future<?> task : coverTasks) task.cancel(true);
                    pendingRemotePacks.clear();
                    SyncJob.schedule(this);
                }

                int finalImported = imported;
                runOnUiThread(() -> {
                    setBusy(false, null);
                    if (finalImported > 0) {
                        showStatus("Synced " + finalImported + " new "
                                + (finalImported == 1 ? "pack" : "packs") + " from Telegram bot.", false);
                    }
                    renderLibrary();
                });
            } finally {
                runOnUiThread(() -> {
                    syncingBotPacks = false;
                    if (busy) setBusy(false, null);
                });
            }
        });
    }

    private void syncOne(PackStore.Source source) {
        if (busy || source.isFile()) return;
        SyncEngine.Session session = SyncEngine.session(this);
        if (session == null) {
            showTelegramSettings(() -> syncOne(source));
            return;
        }
        syncingNames.add(source.name());
        runWork("Checking " + source.title() + "…", () -> {
            var result = SyncEngine.sync(this, source, session, () -> false);
            if (result == null) throw new IOException("This pack is no longer in your library.");
            return result.updated() ? "Updated " + result.title() + "." : result.title() + " is up to date.";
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
            syncBotPacks();
            return;
        }
        for (var source : sources) syncingNames.add(source.name());
        runWork("Checking all tracked packs…", () -> {
            IOException firstError = null;
            int checked = 0;
            int updated = 0;
            var completion = new ExecutorCompletionService<SyncEngine.SyncResult>(SyncEngine.PACK_SYNC_POOL);
            int nextIndex = 0;
            int inFlight = 0;
            int limit = Math.min(SyncEngine.PACK_SYNC_CONCURRENCY, sources.size());
            while (nextIndex < limit) {
                PackStore.Source source = sources.get(nextIndex++);
                completion.submit(() -> SyncEngine.sync(this, source, session, () -> isDestroyed()));
                inFlight++;
            }
            while (inFlight > 0) {
                try {
                    Future<SyncEngine.SyncResult> finished = completion.take();
                    inFlight--;
                    SyncEngine.SyncResult result = finished.get();
                    if (result != null) {
                        checked++;
                        if (result.updated()) updated++;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception failed) {
                    Throwable cause = failed.getCause();
                    if (firstError == null) {
                        firstError = cause instanceof IOException io ? io
                                : new IOException("Could not sync a pack.", cause);
                    }
                }
                if (nextIndex < sources.size() && !isDestroyed()) {
                    PackStore.Source source = sources.get(nextIndex++);
                    completion.submit(() -> SyncEngine.sync(this, source, session, () -> isDestroyed()));
                    inFlight++;
                }
            }
            if (firstError != null) throw firstError;
            if (checked == 0) return "No tracked Telegram packs yet.";
            if (updated == 0) return "All checked packs are up to date.";
            return "Updated " + getResources().getQuantityString(R.plurals.library_pack_count, updated, updated) + ".";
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
            showDialog(new MaterialAlertDialogBuilder(this)
                    .setTitle("Telegram account")
                    .setView(form)
                    .setNeutralButton("Delete account", (dialog, which) -> confirmAccountDeletion(session))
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
                    .create());
            return;
        }

        form.addView(styledText(
                "Sign in through the Sticker Fiesta Telegram bot to sync packs. Tap Connect with Telegram, then tap Start in Telegram.",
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
        showDialog(dialog);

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

    private void confirmAccountDeletion(SyncEngine.Session session) {
        showDialog(new MaterialAlertDialogBuilder(this)
                .setTitle("Delete Sticker Fiesta account?")
                .setMessage("This removes linked sign-ins, tracked packs, and exports from the server. Packs saved on this device stay here.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete account", (dialog, which) -> runWork("Deleting account…", () -> {
                    new ServerClient(session.serverUrl(), session.sessionToken()).deleteAccount();
                    SyncEngine.saveSession(this, null);
                    SyncJob.schedule(this);
                    return "Account deleted.";
                }))
                .create());
    }

    private void startTelegramSignIn(String serverUrl, Runnable afterConnect) {
        cancelTelegramSignIn();
        int attempt = authAttempt;
        showStatus("Starting Telegram sign-in…", false);
        progress.setVisibility(View.VISIBLE);
        authPollTask = authExecutor.submit(() -> {
            ServerClient client = new ServerClient(serverUrl, "");
            ServerClient.LoginChallenge challenge;
            try {
                challenge = client.startTelegramLogin();
            } catch (IOException error) {
                String message = error.getMessage() == null ? "Could not start Telegram sign-in." : error.getMessage();
                runOnUiThread(() -> finishTelegramSignIn(attempt, null, message, null));
                return;
            }

            if (Thread.currentThread().isInterrupted()) return;
            runOnUiThread(() -> {
                if (!isCurrentAuthAttempt(attempt)) return;
                if (!busy) progress.setVisibility(View.GONE);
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
                    runOnUiThread(() -> finishTelegramSignIn(attempt, session, "", afterConnect));
                    return;
                }
                if (!result.isPending()) break;
            }
            if (!Thread.currentThread().isInterrupted()) {
                runOnUiThread(() -> finishTelegramSignIn(attempt, null,
                        "Sign-in expired. Open Add from a link to reconnect Telegram.", null));
            }
        });
    }

    private boolean isCurrentAuthAttempt(int attempt) {
        return authPollTask != null && authAttempt == attempt && !isFinishing() && !isDestroyed();
    }

    private void finishTelegramSignIn(int attempt, SyncEngine.Session session, String error, Runnable afterConnect) {
        if (!isCurrentAuthAttempt(attempt)) return;
        authPollTask = null;
        dismissAuthWaitDialog();
        if (!busy) progress.setVisibility(View.GONE);
        if (session == null) {
            showStatus(error, true);
        } else {
            try {
                SyncEngine.saveSession(this, session);
                SyncJob.schedule(this);
                showStatus("Signed in as " + session.displayName() + ".", false);
                renderLibrary();
                if (afterConnect != null) {
                    afterConnect.run();
                } else {
                    syncBotPacks();
                }
            } catch (IOException saveError) {
                showStatus("Could not save Telegram sign-in.", true);
            }
        }
        drainPendingImports();
    }

    private void showAuthWaitDialog(ServerClient.LoginChallenge challenge) {
        dismissAuthWaitDialog();
        authWaitDialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Finish in Telegram")
                .setMessage("Telegram should open @" + challenge.botUsername()
                        + ". Tap Start there, then come back here — Sticker Fiesta will connect automatically.")
                .setNeutralButton("Open Telegram again", null)
                .setNegativeButton("Cancel", (dialog, which) -> cancelTelegramSignIn())
                .setOnCancelListener(dialog -> cancelTelegramSignIn())
                .create();
        authWaitDialog.show();
        authWaitDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> openExternal(challenge.botUrl()));
    }

    private void dismissAuthWaitDialog() {
        if (authWaitDialog != null) {
            authWaitDialog.dismiss();
            authWaitDialog = null;
        }
    }

    private void cancelTelegramSignIn() {
        authAttempt += 1;
        if (authPollTask != null) {
            authPollTask.cancel(true);
            authPollTask = null;
            if (!busy) progress.setVisibility(View.GONE);
        }
        dismissAuthWaitDialog();
        library.post(this::drainPendingImports);
    }

    private void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this, "Could not open external link.", Toast.LENGTH_LONG).show();
        }
    }

    private Intent whatsAppImportIntent(PackStore.Pack pack) {
        return new Intent(WhatsAppStickerProvider.IMPORT_ACTION)
                .putExtra("sticker_pack_id", pack.id())
                .putExtra("sticker_pack_authority", WhatsAppStickerProvider.authority(this))
                .putExtra("sticker_pack_name", pack.title());
    }

    private static String whatsappClientName(String client) {
        return CLIENTS[1].equals(client) ? "WhatsApp Business" : "WhatsApp";
    }

    private void chooseWhatsAppClient(PackStore.Pack pack, Consumer<String> choose) {
        Intent intent = whatsAppImportIntent(pack);
        List<String> supported = new ArrayList<>();
        for (String client : CLIENTS) {
            if (new Intent(intent).setPackage(client).resolveActivity(getPackageManager()) != null) {
                supported.add(client);
            }
        }
        if (supported.isEmpty()) {
            showDialog(new MaterialAlertDialogBuilder(this)
                    .setTitle("WhatsApp is unavailable")
                    .setMessage("Install or update WhatsApp or WhatsApp Business on this phone, then try again.")
                    .setPositiveButton("OK", null)
                    .create());
        } else if (supported.size() == 1) {
            choose.accept(supported.get(0));
        } else {
            showDialog(new MaterialAlertDialogBuilder(this)
                    .setTitle("Add sticker pack to")
                    .setItems(supported.stream().map(MainActivity::whatsappClientName).toArray(String[]::new),
                            (dialog, which) -> choose.accept(supported.get(which)))
                    .create());
        }
    }

    private void launchWhatsAppImport(PackStore.Pack pack, WhatsAppHandoff handoff) {
        if (checkingWhatsAppParts) return;
        PackStore.Source current = currentWhatsAppSource(pack, handoff);
        if (current == null) return;
        boolean resuming = handoff.client().equals(whatsAppResume.clientFor(handoff.source()));
        if (current.packs().size() == 1 && !resuming) {
            openWhatsAppImporter(pack, handoff, false, null);
            return;
        }
        checkingWhatsAppParts = true;
        showStatus("Preparing WhatsApp import…", false);
        whatsappExecutor.execute(() -> {
            WhatsAppResumeStore.Attempt attempt;
            try {
                attempt = whatsAppResume.remember(handoff.source(), handoff.client(),
                        WhatsAppInstallStatus.revision(current.packs()));
            } catch (IOException error) {
                attempt = null;
            }
            WhatsAppResumeStore.Attempt savedAttempt = attempt;
            runOnUiThread(() -> {
                checkingWhatsAppParts = false;
                if (isFinishing() || isDestroyed()) {
                    whatsAppResume.restore(savedAttempt);
                    return;
                }
                PackStore.Source latest = currentWhatsAppSource(pack, handoff);
                if (latest == null) {
                    whatsAppResume.restore(savedAttempt);
                    return;
                }
                showStatus(null, false);
                if (savedAttempt == null) {
                    Toast.makeText(this, "Could not save the import shortcut.", Toast.LENGTH_LONG).show();
                }
                openWhatsAppImporter(pack, handoff, true, savedAttempt);
            });
        });
    }

    private PackStore.Source currentWhatsAppSource(PackStore.Pack pack, WhatsAppHandoff handoff) {
        PackStore.Source current = store.find(handoff.source());
        if (current == null || current.packs().isEmpty()) {
            showStatus("This pack is no longer available in your library.", true);
            return null;
        }
        if (!WhatsAppInstallStatus.isCurrentPart(current, pack)) {
            showWhatsAppParts(handoff, false, "Pack updated. Choose a part again.");
            return null;
        }
        return current;
    }

    private void openWhatsAppImporter(PackStore.Pack pack, WhatsAppHandoff handoff, boolean trackProgress,
                                     WhatsAppResumeStore.Attempt attempt) {
        try {
            pendingWhatsAppHandoff = trackProgress ? handoff : null;
            whatsAppImportLauncher.launch(whatsAppImportIntent(pack).setPackage(handoff.client()));
        } catch (ActivityNotFoundException | SecurityException error) {
            whatsAppResume.restore(attempt);
            pendingWhatsAppHandoff = null;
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

    private void requestPackFile(Uri uri, String preferredProvider) {
        requestImport(() -> importPackFile(uri, preferredProvider, null));
    }

    private void requestPackFiles(List<Uri> files) {
        if (files.size() < 2) {
            requestPackFile(files.isEmpty() ? null : files.get(0), "files");
            return;
        }
        ImportBatch batch = new ImportBatch(files.size());
        for (int index = 0; index < files.size(); index++) {
            Uri file = files.get(index);
            ImportBatch.Item item = batch.item(index);
            pendingImports.addLast(() -> importPackFile(file, "files", item));
        }
        processQueuedImports();
    }

    private void importPackFile(Uri uri, String preferredProvider, ImportBatch.Item item) {
        runWork("Importing sticker pack…", item, () -> {
            if (uri == null || !android.content.ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
                throw new IOException("Sticker Fiesta could not open this pack file.");
            }
            String displayName = queryDisplayName(uri);
            if (item != null) item.setFilename(displayName);
            try {
                return readPackFile(uri, displayName, preferredProvider);
            } catch (SecurityException denied) {
                throw new IOException("Choose this file again to grant access.", denied);
            }
        });
    }

    private String readPackFile(Uri uri, String displayName, String preferredProvider) throws IOException {
        String lowerName = displayName.toLowerCase(Locale.ROOT);
        if (lowerName.endsWith(".wastickers")) {
            return importOtherFile(uri, displayName, preferredProvider, true);
        }
        if (lowerName.endsWith(".stickerfiesta") || PACK_MIME.equals(getContentResolver().getType(uri))) {
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("Could not open the selected pack file.");
                PackStore.Source saved = PackFile.importPack(this, input, preferredProvider);
                return "Imported \"" + saved.title() + "\".";
            }
        }
        return importOtherFile(uri, displayName, preferredProvider, false);
    }

    private String importOtherFile(Uri uri, String displayName, String preferredProvider, boolean explicitWhatsApp) throws IOException {
        Path snapshot = Files.createTempFile(getCacheDir().toPath(), "selected-pack-", ".tmp");
        boolean awaitingDecision = false;
        try {
            long size = copySelectedFile(uri, snapshot);
            boolean isZip = explicitWhatsApp;
            if (!explicitWhatsApp) {
                try (var input = new BufferedInputStream(Files.newInputStream(snapshot))) {
                    input.mark(2);
                    int firstByte = input.read();
                    if (firstByte == '{') {
                        input.reset();
                        PackStore.Source saved = PackFile.importPack(this, input, preferredProvider);
                        return "Imported \"" + saved.title() + "\".";
                    }
                    isZip = firstByte == 'P' && input.read() == 'K';
                }
            }
            String source = preferredProvider;
            if (isZip) {
                try {
                    PackStore.Source saved = PackFile.importWastickers(this, snapshot, !explicitWhatsApp);
                    return "Imported \"" + saved.title() + "\" from WhatsApp.";
                } catch (PackFile.CreatorSelectionRequired selection) {
                    awaitingDecision = true;
                    throw new FileImportDecision(displayName, snapshot, size, "whatsapp", selection.choices(), id -> {
                        var saved = PackFile.importWastickers(this, snapshot, true, id);
                        return "Imported \"" + saved.title() + "\" from WhatsApp.";
                    });
                } catch (PackFile.ArchiveWithoutMetadata archive) {
                    if (explicitWhatsApp) throw archive;
                    if (archive.chatExport()) source = "whatsapp";
                } catch (PackFile.InvalidWhatsAppBundle invalid) {
                    throw invalid;
                } catch (IOException unsupported) {
                    if (explicitWhatsApp) throw unsupported;
                    // Fall through to server conversion (WhatsApp chat export ZIP, LINE ZIP, portable ZIP)
                }
            }
            awaitingDecision = true;
            throw new FileImportDecision(displayName, snapshot, size, source, List.of(), null);
        } finally {
            if (!awaitingDecision) snapshot.toFile().delete();
        }
    }

    private void chooseArchivePack(FileImportDecision decision, ImportBatch.Item item) {
        var labels = decision.choices.stream().map(PackFile.CreatorPackChoice::displayLabel).toArray(String[]::new);
        var dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Choose a pack in this archive")
                .setItems(labels, (confirmation, index) -> {
                    if (!acceptFileImport(confirmation)) return;
                    String selection = decision.choices.get(index).id();
                    runWork("Importing sticker pack…", item, () -> {
                        try {
                            return decision.select.importPack(selection);
                        } finally {
                            decision.discard();
                        }
                    });
                })
                .setNegativeButton("Cancel", null)
                .create();
        showFileImportDialog(dialog, decision, item, "Import canceled.");
    }

    private void confirmFileUpload(FileImportDecision upload, ImportBatch.Item item) {
        String serverUrl = SyncEngine.lastServerUrl(this);
        if (serverUrl.isEmpty()) {
            showServerUrlDialog(() -> confirmFileUpload(upload, item), () -> cancelFileImport(upload, item, "Upload canceled."));
            return;
        }
        String visibleName = ImportBatch.displayFilename(upload.filename);
        if (visibleName.isEmpty()) visibleName = "Selected file";
        Uri destination = Uri.parse(serverUrl);
        String server = destination.getScheme() + "://" + destination.getEncodedAuthority();
        String size = android.text.format.Formatter.formatShortFileSize(this, upload.size);
        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Upload file for conversion?")
                .setMessage(visibleName + " (" + size + ")\n\nThe full file will be sent to " + server + ".")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Upload and import", (confirmation, which) -> {
                    if (!acceptFileImport(confirmation)) return;
                    runWork("Uploading to your Sticker Fiesta server…", item, () -> importUploadedFile(upload, serverUrl));
                })
                .create();
        showFileImportDialog(dialog, upload, item, "Upload canceled.");
    }

    private String importUploadedFile(FileImportDecision upload, String serverUrl) throws IOException {
        boolean awaitingChoice = false;
        try {
            var client = SyncEngine.clientForServer(this, serverUrl);
            try {
                var saved = PackFile.importDownloadedPack(this, upload.source, null,
                        output -> client.uploadArchiveForMobile(upload.filename, upload.snapshot, "", upload.source, output));
                return "Imported \"" + saved.title() + "\".";
            } catch (ServerClient.ArchiveSelectionRequired selection) {
                awaitingChoice = true;
                throw new FileImportDecision(upload.filename, upload.snapshot, upload.size, upload.source, selection.choices(), id -> {
                    var saved = PackFile.importDownloadedPack(this, upload.source, null, output ->
                            client.finishArchiveForMobile(upload.filename, upload.snapshot, "", upload.source, selection, id, output));
                    return "Imported \"" + saved.title() + "\".";
                });
            }
        } finally {
            if (!awaitingChoice) upload.discard();
        }
    }

    private boolean acceptFileImport(android.content.DialogInterface confirmation) {
        if (fileImportDialog != confirmation || isFinishing() || isDestroyed()) return false;
        fileImportDialog.setOnDismissListener(null);
        fileImportDialog = null;
        pendingFileImport = null;
        return true;
    }

    private void showFileImportDialog(AlertDialog dialog, FileImportDecision decision, ImportBatch.Item item, String canceledMessage) {
        dialog.setOnDismissListener(ignored -> {
            if (fileImportDialog != dialog) return;
            fileImportDialog = null;
            cancelFileImport(decision, item, canceledMessage);
        });
        fileImportDialog = dialog;
        dialog.show();
    }

    private void cancelFileImport(FileImportDecision decision, ImportBatch.Item item, String message) {
        if (pendingFileImport != decision) return;
        pendingFileImport = null;
        decision.discard();
        finishImportWork(item, ImportBatch.Outcome.CANCELED, message);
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

    private long copySelectedFile(Uri uri, Path snapshot) throws IOException {
        try (InputStream input = getContentResolver().openInputStream(uri);
             var output = Files.newOutputStream(snapshot)) {
            if (input == null) throw new IOException("Could not open the selected file.");
            long size = 0;
            byte[] buf = new byte[8192];
            int n;
            while ((n = input.read(buf)) != -1) {
                if (n > PackFile.MAX_FILE_BYTES - size) {
                    throw new IOException("The selected file exceeds 128 MiB.");
                }
                output.write(buf, 0, n);
                size += n;
            }
            return size;
        }
    }

    private void handleWhatsAppImportResult(ActivityResult result) {
        WhatsAppHandoff handoff = pendingWhatsAppHandoff;
        pendingWhatsAppHandoff = null;
        if (handoff != null) renderLibrary();
        Intent data = result.getData();
        String error = data == null ? null : data.getStringExtra("validation_error");
        if (error != null && !error.isEmpty()) {
            showStatus(error, true);
        } else if (handoff != null) {
            showWhatsAppParts(handoff, true, null);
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
                requestImport(() -> handleSharedText(uri.toString()));
            } else {
                requestPackFile(uri, "files");
            }
            return;
        }
        if (Intent.ACTION_SEND.equals(action) && type != null && !type.startsWith("text/")) {
            Uri file = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri.class);
            if (file == null && intent.getClipData() != null) file = intent.getClipData().getItemAt(0).getUri();
            requestPackFile(file, "files");
            return;
        }
        if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            var files = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri.class);
            if (files == null) {
                files = new ArrayList<>();
            }
            if (files.isEmpty() && intent.getClipData() != null) {
                for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
                    files.add(intent.getClipData().getItemAt(i).getUri());
                }
            }
            requestPackFiles(files);
            return;
        }
        if (Intent.ACTION_SEND.equals(action) && "text/plain".equals(type)) {
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (text != null && !text.trim().isEmpty()) requestImport(() -> handleSharedText(text.trim()));
        }
    }

    private void handleSharedText(String text) {
        SharedPackLink.Route route;
        try {
            route = SharedPackLink.resolve(text);
        } catch (IllegalArgumentException error) {
            showStatus(error.getMessage(), true);
            return;
        }
        String reference = route == null ? text : route.reference();
        if (route != null && !route.provider().equals("telegram")) {
            if (route.provider().equals("whatsapp")) importWhatsAppCatalogLink(reference);
            else importFromServerProvider(route.provider(), reference);
            return;
        }
        try {
            String name = TelegramClient.packName(reference);
            if (SyncEngine.session(this) != null) {
                addTelegramPack(name);
            } else {
                showTrackTelegramDialog(reference);
            }
        } catch (IllegalArgumentException ignored) {
            showStatus("Choose a source under Add from a link and paste a sticker pack link.", false);
        }
    }

    private boolean importIsBlocked() {
        return libraryState == null || busy || pendingBackupSource != null || authPollTask != null || !dialogs.isEmpty();
    }

    private void requestImport(Runnable action) {
        pendingImports.addLast(action);
        processQueuedImports();
    }

    private void processQueuedImports() {
        if (libraryState != null && importIsBlocked()) {
            showStatus("Pack import queued.", false);
        }
        drainPendingImports();
    }

    private void drainPendingImports() {
        while (!importIsBlocked() && !isFinishing() && !isDestroyed() && !pendingImports.isEmpty()) {
            pendingImports.removeFirst().run();
        }
    }

    private void runWork(String label, Work work) {
        runWork(label, null, work);
    }

    private void runWork(String label, ImportBatch.Item item, Work work) {
        runWork(label, item, null, work);
    }

    private void runWork(String label, ImportBatch.Item item, String failureTitle, Work work) {
        setBusy(true, label);
        SyncEngine.QUEUE.execute(() -> {
            String message = null;
            boolean error = false;
            FileImportDecision decision = null;
            try {
                message = work.run();
            } catch (FileImportDecision confirmation) {
                decision = confirmation;
            } catch (IOException | IllegalArgumentException failure) {
                error = true;
                message = failure.getMessage() == null ? "Could not finish updating the sticker pack." : failure.getMessage();
            }
            String finalMessage = message;
            boolean finalError = error;
            FileImportDecision finalDecision = decision;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    if (finalDecision != null) finalDecision.discard();
                    return;
                }
                if (finalDecision != null) {
                    pendingFileImport = finalDecision;
                    progress.setVisibility(View.GONE);
                    showStatus(null, false);
                    if (finalDecision.choices.isEmpty()) confirmFileUpload(finalDecision, item);
                    else chooseArchivePack(finalDecision, item);
                } else {
                    if (finalError && failureTitle != null) {
                        showDialog(new MaterialAlertDialogBuilder(this)
                                .setTitle(failureTitle)
                                .setMessage(finalMessage)
                                .setPositiveButton("Close", null)
                                .create());
                    }
                    finishImportWork(item, finalError ? ImportBatch.Outcome.FAILED : ImportBatch.Outcome.IMPORTED,
                            finalMessage);
                }
            });
        });
    }

    private void finishImportWork(ImportBatch.Item item, ImportBatch.Outcome outcome, String message) {
        ImportBatch.Status status = item == null ? new ImportBatch.Status(message, outcome == ImportBatch.Outcome.FAILED)
                : item.finish(outcome, message);
        finishWork(status.text(), status.error(), null);
    }

    private void finishWork(String message, boolean error, String retryPackId) {
        var completed = new LinkedHashSet<>(syncingNames);
        syncingNames.clear();
        setBusy(false, null);
        if (!error) revealNames.addAll(completed);
        showStatus(message, error, retryPackId);
        drainPendingImports();
    }

    private void setBusy(boolean active, String message) {
        busy = active;
        progressLabel.setText(syncingNames.isEmpty() ? "Working…" : "Syncing packs…");
        progress.setVisibility(active ? View.VISIBLE : View.GONE);
        showStatus(message, false);
        drawLibrary();
        if (!active) renderLibrary();
    }

    private void showStatus(String message, boolean error) {
        showStatus(message, error, null);
    }

    private void showStatus(String message, boolean error, String retryPackId) {
        retryWhatsAppPackId = retryPackId;
        retryWhatsAppButton.setVisibility(retryPackId == null ? View.GONE : View.VISIBLE);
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
