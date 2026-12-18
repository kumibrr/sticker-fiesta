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
import java.util.LinkedHashMap;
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
    private static final Map<Integer, Bitmap> ARTWORK_CACHE = new ConcurrentHashMap<>();
    private static final java.util.concurrent.ThreadPoolExecutor PREVIEW_POOL = createPreviewPool();
    private static volatile Future<LibraryState> startupPreload;

    private static java.util.concurrent.ThreadPoolExecutor createPreviewPool() {
        int threads = Math.max(4, Math.min(6, Runtime.getRuntime().availableProcessors()));
        var pool = new java.util.concurrent.ThreadPoolExecutor(
                threads, threads, 20, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    static void preloadAtAppStart(Context appContext) {
        Context app = appContext.getApplicationContext();
        startupPreload = PREVIEW_POOL.submit(() -> {
            PackStore packStore = new PackStore(app);
            WhatsAppResumeStore resumeStore = new WhatsAppResumeStore(app);
            LibraryState state = loadLibraryState(app, packStore, resumeStore, Collections.emptyList(), 0);
            // Warm tiny badge/logo bitmaps and first screen of cover thumbnails in parallel before Frame 1.
            PREVIEW_POOL.execute(() -> {
                cachedArtworkBitmap(app, R.drawable.party_panda, 160);
                cachedArtworkBitmap(app, R.drawable.brand_telegram, 96);
                cachedArtworkBitmap(app, R.drawable.brand_whatsapp, 96);
            });
            int warmed = 0;
            for (var item : state.items()) {
                if (item.isPending() || item.ready().previews().isEmpty()) continue;
                String path = item.ready().previews().get(0).getPath();
                if (PREVIEWS.get(path) == null) {
                    PREVIEW_POOL.execute(() -> {
                        if (PREVIEWS.get(path) == null) {
                            Bitmap bitmap = decodePreview(path);
                            if (bitmap != null) PREVIEWS.put(path, bitmap);
                        }
                    });
                }
                if (++warmed >= 12) break;
            }
            return state;
        });
    }

    private static Bitmap cachedArtworkBitmap(Context context, int resId, int targetPx) {
        Bitmap existing = ARTWORK_CACHE.get(resId);
        if (existing != null) return existing;
        var opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeResource(context.getResources(), resId, opts);
        int longest = Math.max(opts.outWidth, opts.outHeight);
        int sample = 1;
        while (longest / (sample * 2) >= targetPx) sample *= 2;
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = sample;
        Bitmap decoded = BitmapFactory.decodeResource(context.getResources(), resId, opts);
        if (decoded != null) ARTWORK_CACHE.putIfAbsent(resId, decoded);
        return decoded != null ? ARTWORK_CACHE.get(resId) : null;
    }

    private static LibraryState loadLibraryState(
            Context context, PackStore store, WhatsAppResumeStore whatsAppResume,
            List<ServerClient.TrackedBotPack> pendingRemote, int coverRev) {
        var snapshot = store.snapshot();
        boolean telegramConnected = SyncEngine.session(context) != null;
        List<LibraryRow> rows = new ArrayList<>(snapshot.sources().size());
        for (var source : snapshot.sources()) {
            rows.add(new LibraryRow(source, previewFilesFor(store, source, 1),
                    whatsAppResume.clientFor(source.name()) != null, ""));
        }
        List<String> savedOrder = SyncEngine.savedPackOrder(context);
        var items = PackOrder.mergeAndSort(
                rows,
                row -> row.source().name(),
                row -> row.source().title(),
                row -> !row.source().packs().isEmpty(),
                pendingRemote,
                savedOrder);
        return new LibraryState(items, snapshot.hasUnreadablePacks(), telegramConnected, coverRev);
    }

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
    private final Map<AlertDialog, View> screenPages = new LinkedHashMap<>();

    private PackStore store;
    private WhatsAppResumeStore whatsAppResume;
    private WhatsAppCatalogImport catalogImport;
    private MaterialButton addPackButton;
    private MaterialButton settingsButton;
    private MaterialButton syncAllButton;
    private TextView sectionCount;
    private TextView libraryWarning;
    private LinearLayout librarySectionHeader;
    private LinearLayout library;
    private LinearLayout progress;
    private TextView progressLabel;
    private AlertDialog packDetail;
    private PackStore.Source detailSource;
    private String importedName;

    private void openImportedPack(String name) {
        if (isDestroyed() || isFinishing() || !pendingImports.isEmpty()) return;
        importedName = name;
        renderLibrary();
    }

    private void finishNavigation(LibraryState loaded) {
        if (importedName == null || busy || !dialogs.isEmpty() || !pendingImports.isEmpty()) return;
        for (var item : loaded.items()) {
            if (!item.isPending() && importedName.equalsIgnoreCase(item.ready().source().name())) {
                importedName = null;
                showPackDetail(item.ready());
                return;
            }
        }
    }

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
    private MaterialButton botShortcut;
    private FrameLayout rootFrame;
    private View brandLogo;
    private Runnable refreshOpenPackWhatsAppStatus;
    private Runnable celebrateOpenPackDetail;
    private boolean openPackAlreadyUpToDate;
    private boolean pendingWhatsAppWasAlreadyComplete;
    private AlertDialog openWhatsAppDialog;
    private FrameLayout openWhatsAppRoot;
    private LinearLayout openWhatsAppPage;
    private int lastWhatsAppProgress;
    private final int colorSeed = new java.util.Random().nextInt(10_000);
    private final Map<Integer, Integer> tileColorCache = new java.util.HashMap<>();
    private final Map<String, Integer> packShapeCache = new java.util.HashMap<>();
    private boolean checkingWhatsAppParts;
    private WhatsAppHandoff permissionHandoff;
    private final ActivityResultLauncher<String> notificationPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), allowed -> {
                var handoff = permissionHandoff;
                permissionHandoff = null;
                if (handoff != null) showWhatsAppParts(handoff, false, null);
            });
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
    private final ExecutorService previewExecutor = PREVIEW_POOL;
    private final ExecutorService coverExecutor = Executors.newFixedThreadPool(4);
    private boolean skipFirstStartRefresh;
    private int cachedOnSurface;
    private int cachedOnSurfaceVariant;
    private int[] cachedPackPalette;
    private boolean cachedNightMode;
    private int cachedDarkBase;
    private final List<ServerClient.TrackedBotPack> pendingRemotePacks = new CopyOnWriteArrayList<>();
    private final Map<String, Bitmap> remoteCoverImages = new ConcurrentHashMap<>();
    private final Map<String, ImageView> pendingCoverViews = new java.util.HashMap<>();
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
        configureEdgeToEdge(getWindow());
        if (state != null) {
            pendingImportProvider = state.getString(STATE_IMPORT_PROVIDER, "files");
            pendingBackupSource = state.getString(STATE_BACKUP_SOURCE);
            if (state.containsKey("permissionSource")) permissionHandoff = new WhatsAppHandoff(
                    state.getString("permissionSource"), state.getString("permissionClient"));
            String source = state.getString(STATE_WHATSAPP_SOURCE);
            String client = state.getString(STATE_WHATSAPP_CLIENT);
            if (source != null && client != null) pendingWhatsAppHandoff = new WhatsAppHandoff(source, client);
        }
        store = new PackStore(this);
        whatsAppResume = new WhatsAppResumeStore(this);
        catalogImport = new ViewModelProvider(this).get(WhatsAppCatalogImport.class);
        createScreen();
        startInitialLibraryLoad();
        if (catalogImport.isRunning()) setBusy(true, WhatsAppCatalogImport.FETCHING_MESSAGE);
        catalogImport.completion().observe(this, result -> {
            if (result == null || isFinishing()) return;
            catalogImport.acknowledge();
            finishWork(result.message(), result.error(), result.retryPackId());
            if (result.name() != null) openImportedPack(result.name());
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
        if (permissionHandoff != null) {
            state.putString("permissionSource", permissionHandoff.source());
            state.putString("permissionClient", permissionHandoff.client());
        }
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
        screenPages.clear();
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
        coverExecutor.shutdownNow();
        whatsappExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(SyncEngine.CHANGED);
        ContextCompat.registerReceiver(this, updated, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        if (skipFirstStartRefresh) {
            skipFirstStartRefresh = false;
            return;
        }
        renderLibrary();
    }

    @Override protected void onResume() {
        super.onResume();
        if (returningFromBot) {
            returningFromBot = false;
            syncBotPacks();
        }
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
        cachedOnSurface = onSurface;
        cachedOnSurfaceVariant = onSurfaceVariant;
        cachedNightMode = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        cachedDarkBase = cachedNightMode
                ? color(com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.rgb(49, 38, 32))
                : 0;
        int primaryCont = color(com.google.android.material.R.attr.colorPrimaryContainer, getColor(R.color.pack_mint));
        int secondaryCont = color(com.google.android.material.R.attr.colorSecondaryContainer, getColor(R.color.pack_sky));
        int tertiaryCont = color(com.google.android.material.R.attr.colorTertiaryContainer, getColor(R.color.pack_rose));
        cachedPackPalette = new int[]{
                primaryCont,
                tertiaryCont,
                secondaryCont,
                androidx.core.graphics.ColorUtils.blendARGB(primaryCont, tertiaryCont, 0.5f),
                androidx.core.graphics.ColorUtils.blendARGB(secondaryCont, primaryCont, 0.45f),
                androidx.core.graphics.ColorUtils.blendARGB(tertiaryCont, secondaryCont, 0.5f),
        };
        getWindow().getDecorView().setBackgroundColor(surface);
        ScrollView scroll = new ScrollView(this) {
            private float start;
            private boolean pulling;

            @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN -> {
                        start = event.getY();
                        pulling = !canScrollVertically(-1) && !busy && libraryState != null
                                && libraryState.telegramConnected();
                    }
                    case android.view.MotionEvent.ACTION_CANCEL, android.view.MotionEvent.ACTION_POINTER_DOWN -> pulling = false;
                    case android.view.MotionEvent.ACTION_UP -> {
                        if (pulling && !canScrollVertically(-1) && event.getY() - start > dp(90)) {
                            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                            post(MainActivity.this::syncAll);
                        }
                        pulling = false;
                    }
                }
                return super.dispatchTouchEvent(event);
            }
        };
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setBackgroundColor(surface);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(surface);

        LinearLayout page = column();

        scroll.addView(page);
        root.addView(scroll);
        setContentView(root);

        boolean stackActions = shouldStackLibraryControls();
        LinearLayout topBar = row();
        ImageView logo = new ImageView(this);
        Bitmap cachedPanda = cachedArtworkBitmap(this, R.drawable.party_panda, 160);
        if (cachedPanda != null) logo.setImageBitmap(cachedPanda);
        else logo.setImageResource(R.drawable.party_panda);
        logo.setContentDescription("Celebrate");
        rootFrame = root;
        brandLogo = logo;
        logo.setOnClickListener(v -> celebrate(root, logo));
        topBar.addView(logo, new LinearLayout.LayoutParams(dp(36), dp(36)));
        TextView brand = styledText("Sticker Fiesta", 20, color(androidx.appcompat.R.attr.colorPrimary, onSurface), true);
        brand.setOnClickListener(v -> celebrate(root, logo));
        addWeighted(topBar, brand, 8);
        addPackButton = iconButton("Add pack", R.drawable.ic_add, () -> {
            var menu = new androidx.appcompat.widget.PopupMenu(this, addPackButton);
            menu.getMenu().add("Add from a link").setOnMenuItemClickListener(item -> { showImportSources(); return true; });
            menu.getMenu().add("Import file").setOnMenuItemClickListener(item -> { openPackFile("files"); return true; });
            menu.show();
        });
        settingsButton = iconButton("Settings", R.drawable.ic_gear, this::showSettings);
        topBar.addView(addPackButton);
        topBar.addView(settingsButton);
        page.addView(topBar);

        progress = row();
        progress.setBackground(roundedRect(color(com.google.android.material.R.attr.colorPrimaryContainer,
                surface), 40, Color.TRANSPARENT));
        progress.setElevation(dp(6));
        progress.setPadding(dp(18), dp(12), dp(18), dp(12));
        progress.addView(expressiveSpinner(24, false), new LinearLayout.LayoutParams(dp(24), dp(24)));
        progressLabel = styledText("Working…", 14,
                color(com.google.android.material.R.attr.colorOnPrimaryContainer, onSurface), true);
        progressLabel.setPadding(dp(10), 0, 0, 0);
        progress.addView(progressLabel);
        progress.setVisibility(View.GONE);
        FrameLayout.LayoutParams pill = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        pill.bottomMargin = dp(18);
        root.addView(progress, pill);
        page.setPadding(dp(18), dp(14), dp(18), dp(92));
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            var bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()
                    | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            page.setPadding(dp(18) + bars.left, dp(14) + bars.top, dp(18) + bars.right, dp(92) + bars.bottom);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) progress.getLayoutParams();
            lp.bottomMargin = dp(18) + bars.bottom;
            progress.setLayoutParams(lp);
            return insets;
        });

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
        var sectionTitle = row();
        sectionTitle.addView(styledText("My packs", 25, onSurface, true));
        sectionCount = styledText("", 14, color(androidx.appcompat.R.attr.colorPrimary, onSurface), true);
        sectionCount.setBackground(roundedRect(color(com.google.android.material.R.attr.colorPrimaryContainer, surface), 20, 0));
        sectionCount.setPadding(dp(10), dp(3), dp(10), dp(3));
        var countLayout = new LinearLayout.LayoutParams(-2, -2);
        countLayout.setMarginStart(dp(8));
        sectionTitle.addView(sectionCount, countLayout);
        syncAllButton = iconButton("Sync all", R.drawable.ic_sync, this::syncAll);
        topBar.addView(syncAllButton);
        int botBg = color(androidx.appcompat.R.attr.colorPrimary, Color.rgb(34, 158, 217));
        int botFg = color(com.google.android.material.R.attr.colorOnPrimary, Color.WHITE);
        botShortcut = filledButton("Telegram Bot", this::openBot);
        botShortcut.setIconResource(R.drawable.ic_plane);
        botShortcut.setIconTint(ColorStateList.valueOf(botFg));
        botShortcut.setIconSize(dp(20));
        botShortcut.setPadding(dp(16), 0, dp(16), 0);
        botShortcut.setBackgroundTintList(ColorStateList.valueOf(botBg));
        botShortcut.setTextColor(botFg);
        if (stackActions) {
            addFull(librarySectionHeader, sectionTitle, 0);
            librarySectionHeader.addView(botShortcut);
        } else {
            addWeighted(librarySectionHeader, sectionTitle, 0);
            librarySectionHeader.addView(botShortcut);
        }
        addFull(page, librarySectionHeader, 18);

        library = column();
        addFull(page, library, 10);
        librarySectionHeader.setVisibility(View.GONE);
        drawLibrary();
    }

    private void celebrate(FrameLayout root, View logo) {
        logo.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        int[] origin = new int[2], offset = new int[2];
        logo.getLocationInWindow(origin);
        root.getLocationInWindow(offset);
        float x = origin[0] - offset[0] + logo.getWidth() / 2f;
        float y = origin[1] - offset[1] + logo.getHeight() / 2f;
        int[] colors = {getColor(R.color.fiesta_purple), color(com.google.android.material.R.attr.colorTertiary, Color.MAGENTA),
                color(com.google.android.material.R.attr.colorSecondary, Color.YELLOW)};
        for (int i = 0; i < 32; i++) {
            var piece = new View(this);
            piece.setBackground(roundedRect(colors[i % colors.length], 2, Color.TRANSPARENT));
            root.addView(piece, new FrameLayout.LayoutParams(dp(6), dp(10)));
            piece.setX(x);
            piece.setY(y);
            float dx = (float) (root.getWidth() * (Math.random() * 1.1 - .1));
            float lift = dp(50) + (float) Math.random() * dp(200);
            var anim = android.animation.ValueAnimator.ofFloat(0, 1);
            anim.setDuration(950 + i * 12L);
            anim.setInterpolator(new android.view.animation.LinearInterpolator());
            anim.addUpdateListener(value -> {
                float t = (float) value.getAnimatedValue();
                piece.setX(x + dx * t);
                piece.setY(y - lift * t + root.getHeight() * t * t);
                piece.setRotation(720 * t);
                piece.setAlpha(Math.min(1, (1 - t) * 4));
            });
            anim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator animation) { root.removeView(piece); }
            });
            anim.start();
        }
    }

    private void celebrateBar(FrameLayout root, View bar) {
        bar.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        int[] origin = new int[2], offset = new int[2];
        bar.getLocationInWindow(origin);
        root.getLocationInWindow(offset);
        float barLeft = origin[0] - offset[0];
        float barWidth = Math.max(1, bar.getWidth());
        float barY = origin[1] - offset[1] + bar.getHeight() / 2f;
        int[] colors = {
                getColor(R.color.fiesta_purple),
                color(com.google.android.material.R.attr.colorTertiary, Color.MAGENTA),
                color(com.google.android.material.R.attr.colorSecondary, Color.YELLOW),
                getColor(R.color.whatsapp_action),
        };
        int count = 48;
        float gravity = Math.max(dp(480), root.getHeight() * 0.65f);
        for (int i = 0; i < count; i++) {
            var piece = new View(this);
            piece.setBackground(roundedRect(colors[i % colors.length], 2, Color.TRANSPARENT));
            int w = dp(5 + (i % 3));
            int h = dp(8 + (i % 4));
            root.addView(piece, new FrameLayout.LayoutParams(w, h));
            float frac = (i + (float) Math.random()) / count;
            float startX = barLeft + barWidth * frac - w / 2f;
            float startY = barY + (float) ((Math.random() - 0.5) * Math.max(dp(4), bar.getHeight())) - h / 2f;
            piece.setX(startX);
            piece.setY(startY);
            float dx = (frac - 0.5f) * dp(120) + (float) ((Math.random() - 0.5) * dp(110));
            float lift = dp(90) + (float) Math.random() * dp(180);
            float spin = ((i & 1) == 0 ? 1f : -1f) * (420f + (float) Math.random() * 480f);
            float wobbleAmp = dp(8) + (float) Math.random() * dp(14);
            float wobbleFreq = 4f + (float) Math.random() * 4f;
            var anim = android.animation.ValueAnimator.ofFloat(0, 1);
            anim.setDuration(900 + (long) (Math.random() * 450));
            anim.setStartDelay((long) (Math.random() * 90));
            anim.setInterpolator(new android.view.animation.LinearInterpolator());
            anim.addUpdateListener(value -> {
                float t = (float) value.getAnimatedValue();
                float sway = (float) Math.sin(t * wobbleFreq * Math.PI) * wobbleAmp * t;
                piece.setX(startX + dx * t + sway);
                piece.setY(startY - lift * t + gravity * t * t);
                piece.setRotation(spin * t);
                piece.setAlpha(Math.min(1f, (1f - t) * 4f));
            });
            anim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator animation) { root.removeView(piece); }
            });
            anim.start();
        }
    }

    private boolean shouldStackLibraryControls() {
        var configuration = getResources().getConfiguration();
        return configuration.screenWidthDp < 360 || configuration.fontScale > 1.2f;
    }

    private void startInitialLibraryLoad() {
        skipFirstStartRefresh = true;
        Future<LibraryState> preloaded = startupPreload;
        startupPreload = null;
        if (preloaded != null && preloaded.isDone()) {
            try {
                LibraryState loaded = preloaded.get();
                if (loaded != null) {
                    applyLoadedLibrary(loaded, true);
                    return;
                }
            } catch (Exception ignored) {
                // Fall back to regular async load below.
            }
        }
        renderLibrary(preloaded);
    }

    private void renderLibrary() {
        renderLibrary(null);
    }

    private void renderLibrary(Future<LibraryState> preloaded) {
        if (isDestroyed() || isFinishing()) return;
        if (libraryLoading) {
            libraryRefreshPending = true;
            return;
        }
        libraryLoading = true;
        boolean initialLoad = libraryState == null;
        libraryExecutor.execute(() -> {
            LibraryState loaded = null;
            if (preloaded != null) {
                try {
                    loaded = preloaded.get();
                } catch (Exception ignored) {
                    loaded = null;
                }
            }
            if (loaded == null) {
                loaded = loadLibraryState(this, store, whatsAppResume,
                        new ArrayList<>(pendingRemotePacks), coverRevision);
            }
            LibraryState result = loaded;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                libraryLoading = false;
                if (libraryRefreshPending) {
                    libraryRefreshPending = false;
                    renderLibrary();
                    if (!initialLoad) return;
                }
                applyLoadedLibrary(result, initialLoad);
            });
        });
    }

    private void applyLoadedLibrary(LibraryState loaded, boolean initialLoad) {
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
        finishNavigation(loaded);
        if (initialLoad) {
            drainPendingImports();
            boolean hasTracked = loaded.items().stream()
                    .anyMatch(item -> item.isPending() || !item.ready().source().isFile());
            boolean connected = loaded.telegramConnected();
            // Defer background sync & JobScheduler IPC until after the first frame is on screen.
            rootFrame.postDelayed(() -> {
                if (isDestroyed() || isFinishing()) return;
                libraryExecutor.execute(() -> SyncJob.schedule(getApplicationContext(), connected, hasTracked));
                if (connected) syncBotPacks();
            }, 350);
        }
    }

    private void drawLibrary() {
        boolean ready = libraryState != null;
        addPackButton.setEnabled(ready && !busy);
        settingsButton.setEnabled(ready && !busy);
        botShortcut.setEnabled(ready && !busy && authPollTask == null);

        if (!ready || (libraryState.equals(displayedLibrary) && displayedBusy == busy)) return;
        displayedLibrary = libraryState;
        displayedBusy = busy;
        var items = libraryState.items();
        boolean onboarding = items.isEmpty() && !libraryState.unreadable() && !libraryState.telegramConnected()
                && !getPreferences(MODE_PRIVATE).getBoolean("introduced", false);
        botShortcut.setVisibility(onboarding ? View.GONE : View.VISIBLE);
        addPackButton.setVisibility(onboarding ? View.GONE : View.VISIBLE);
        boolean hasTrackedTelegram = items.stream().anyMatch(item -> item.isPending() || !item.ready().source().isFile());
        syncAllButton.setVisibility(hasTrackedTelegram || libraryState.telegramConnected() ? View.VISIBLE : View.GONE);
        syncAllButton.setEnabled(!busy && libraryState.telegramConnected());

        libraryWarning.setVisibility(libraryState.unreadable() ? View.VISIBLE : View.GONE);
        librarySectionHeader.setVisibility(onboarding ? View.GONE : View.VISIBLE);
        sectionCount.setText(String.valueOf(items.size()));

        if (packDetail != null && items.stream().noneMatch(item ->
                !item.isPending() && item.ready().source().name().equals(detailSource == null ? null : detailSource.name()))) {
            packDetail.dismiss();
        }
        galleryRevision = new Object();
        pendingCoverViews.clear();
        library.removeAllViews();
        if (items.isEmpty()) {
            if (!libraryState.unreadable()) renderEmptyState(onboarding);
            return;
        }

        int columns = shouldStackLibraryControls() ? 2 : 3;
        int[] assignedShapes = new int[items.size()];
        for (int idx = 0; idx < items.size(); idx++) {
            var item = items.get(idx);
            String key = item.isPending() ? item.pending().reference() : item.ready().source().name();
            int base = ExpressiveShapes.indexForKey(key);
            int left = (idx % columns > 0) ? assignedShapes[idx - 1] : -1;
            int above = (idx >= columns) ? assignedShapes[idx - columns] : -1;
            int shape = base;
            for (int tries = 0; tries < ExpressiveShapes.count(); tries++) {
                if (shape != left && shape != above) break;
                shape = (shape + 1) % ExpressiveShapes.count();
            }
            assignedShapes[idx] = shape;
            packShapeCache.put(key, shape);
        }
        for (int i = 0; i < items.size(); i += columns) {
            LinearLayout strip = row();
            strip.setGravity(Gravity.TOP);
            strip.setWeightSum(columns);
            strip.setBaselineAligned(false);
            for (int j = 0; j < columns && i + j < items.size(); j++) {
                var item = items.get(i + j);
                View tile = item.isPending()
                        ? pendingPackTile(item.pending(), i + j, assignedShapes[i + j])
                        : packTile(item.ready(), i + j, assignedShapes[i + j]);
                addWeighted(strip, tile, j == 0 ? 0 : 8);
            }
            addFull(library, strip, i == 0 ? 0 : 10);
        }
        if (!busy && !libraryLoading) revealNames.clear();
    }

    private ExpressiveShapes.ExpressiveLoadingView expressiveSpinner(int indicatorDp, boolean contained) {
        int containerDp = contained ? indicatorDp + 14 : indicatorDp;
        int onPrimaryCont = color(com.google.android.material.R.attr.colorOnPrimaryContainer, cachedOnSurface);
        int primaryCont = color(com.google.android.material.R.attr.colorPrimaryContainer, Color.WHITE);
        return new ExpressiveShapes.ExpressiveLoadingView(
                this, dp(indicatorDp), dp(containerDp),
                onPrimaryCont, contained ? primaryCont : Color.TRANSPARENT);
    }

    private int packTint(int index) {
        return tileColorCache.computeIfAbsent(index, k ->
                cachedPackPalette[Math.floorMod(k * 31 + colorSeed * 17, cachedPackPalette.length)]);
    }

    private int providerArt(String provider) {
        return switch (provider) {
            case "telegram" -> R.drawable.brand_telegram;
            case "whatsapp" -> R.drawable.brand_whatsapp;
            case "signal" -> R.drawable.brand_signal;
            case "discord" -> R.drawable.brand_discord;
            default -> 0;
        };
    }

    private ImageView artwork(int resource, int radius) {
        ImageView icon = new ImageView(this);
        int targetPx = resource == R.drawable.party_panda ? 160 : 96;
        Bitmap cached = cachedArtworkBitmap(this, resource, targetPx);
        if (cached != null) icon.setImageBitmap(cached);
        else icon.setImageResource(resource);
        icon.setBackground(roundedRect(Color.WHITE, radius, 0));
        icon.setClipToOutline(true);
        icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
        return icon;
    }

    private void addCover(LinearLayout tile, FrameLayout cover, String provider) {
        int resource = providerArt(provider);
        if (resource != 0) {
            var badge = new FrameLayout.LayoutParams(dp(21), dp(21), Gravity.TOP | Gravity.END);
            badge.setMargins(dp(7), dp(7), dp(7), 0);
            cover.addView(artwork(resource, 7), badge);
        }
        tile.addView(cover, new LinearLayout.LayoutParams(-1, dp(112)));
    }

    private MaterialButton iconButton(String name, int icon, Runnable action) {
        var button = new MaterialButton(this, null, com.google.android.material.R.attr.materialIconButtonStyle);
        button.setContentDescription(name);
        button.setIconResource(icon);
        button.setIconSize(dp(24));
        button.setIconPadding(0);
        button.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
        button.setIconTint(ColorStateList.valueOf(color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK)));
        button.setPadding(0, 0, 0, 0);
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private View packTile(LibraryRow item, int index, int shapeIndex) {
        var source = item.source();
        int tint = packTint(index);
        LinearLayout tile = column();
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout cover = new FrameLayout(this);
        var shapeClip = new ExpressiveShapes.ShapeClipLayout(this, shapeIndex, tint);
        ImageView art = new ImageView(this);
        art.setPadding(dp(10), dp(10), dp(10), dp(10));
        art.setScaleType(ImageView.ScaleType.FIT_CENTER);
        shapeClip.addView(art, new FrameLayout.LayoutParams(-1, -1));
        cover.addView(shapeClip, new FrameLayout.LayoutParams(-1, -1));
        if (item.previews().isEmpty()) {
            Bitmap cachedPanda = cachedArtworkBitmap(this, R.drawable.party_panda, 160);
            if (cachedPanda != null) art.setImageBitmap(cachedPanda);
            else art.setImageResource(R.drawable.party_panda);
        } else if (revealNames.contains(source.name()) && source.error().isEmpty()) {
            Object revision = galleryRevision;
            loadStickerPreview(art, item.previews().get(0), () -> revision == galleryRevision,
                    () -> revealCover(art));
        } else loadStickerPreview(art, item.previews().get(0));
        boolean syncing = syncingNames.contains(source.name());
        if (syncing) {
            art.setAlpha(.28f);
            shapeClip.addView(expressiveSpinner(30, true), new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER));
        }
        addCover(tile, cover, source.effectiveProvider());
        TextView title = styledText(source.title(), 14, cachedOnSurface, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setGravity(Gravity.CENTER);
        addFull(tile, title, 6);
        String statusLabel = syncing ? "Syncing…" : !source.error().isEmpty() ? "Needs attention"
                : item.whatsAppInProgress() ? "Resume import" : source.retiredParts() > 0 ? "Parts replaced"
                : source.packs().isEmpty() ? "Waiting for sync" : "";
        if (!statusLabel.isEmpty()) {
            TextView meta = styledText(statusLabel, 12, cachedOnSurfaceVariant, false);
            meta.setGravity(Gravity.CENTER);
            addFull(tile, meta, 2);
        }
        tile.setContentDescription(statusLabel.isEmpty() ? source.title() : source.title() + ", " + statusLabel);
        tile.setOnClickListener(v -> {
            android.graphics.Rect shapeRect = screenRectOf(shapeClip);
            android.graphics.Rect stickerRect = screenRectOf(art);
            stickerRect.inset(dp(10), dp(10));
            showPackDetail(item, shapeIndex, tint, shapeRect, stickerRect);
        });
        if (!source.packs().isEmpty()) {
            tile.setOnLongClickListener(v -> {
                if (busy) return false;
                showSendDestinations(source);
                return true;
            });
        }
        tile.setFocusable(true);
        return tile;
    }

    private static android.graphics.Rect screenRectOf(View view) {
        int[] loc = new int[2];
        view.getLocationOnScreen(loc);
        return new android.graphics.Rect(loc[0], loc[1], loc[0] + view.getWidth(), loc[1] + view.getHeight());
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

    private void renderEmptyState(boolean onboarding) {
        int ink = color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK);
        ImageView panda = new ImageView(this);
        panda.setImageResource(R.drawable.party_panda);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(152), dp(152));
        params.gravity = Gravity.CENTER_HORIZONTAL;
        params.topMargin = dp(36);
        library.addView(panda, params);
        if (onboarding) {
            var welcome = styledText("Welcome to Sticker Fiesta", 26, ink, true);
            welcome.setGravity(Gravity.CENTER);
            addFull(library, welcome, 16);
            var intro = styledText("Send a sticker to our Telegram bot. Its whole pack will appear here, ready for WhatsApp or sharing.", 16, ink, false);
            intro.setGravity(Gravity.CENTER);
            addFull(library, intro, 12);
            addFull(library, filledButton("Continue with Telegram", this::connectTelegram), 20);
            addFull(library, tonalButton("Skip for now", () -> {
                getPreferences(MODE_PRIVATE).edit().putBoolean("introduced", true).apply();
                displayedLibrary = null;
                drawLibrary();
            }), 8);
            return;
        }
        TextView title = styledText("Start your library", 26, ink, true);
        title.setGravity(Gravity.CENTER);
        addFull(library, title, 18);
        TextView hint = styledText("Send stickers to the Telegram bot, add a pack from a link, or import a file.", 16, ink, false);
        hint.setGravity(Gravity.CENTER);
        addFull(library, hint, 8);
    }

    private View pendingPackTile(ServerClient.TrackedBotPack pack, int index, int shapeIndex) {
        LinearLayout tile = column();
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout cover = new FrameLayout(this);
        var shapeClip = new ExpressiveShapes.ShapeClipLayout(this, shapeIndex, packTint(index));
        ImageView art = new ImageView(this);
        art.setPadding(dp(10), dp(10), dp(10), dp(10));
        art.setScaleType(ImageView.ScaleType.FIT_CENTER);
        String pendingKey = PackOrder.normalizeKey(pack.reference());
        Bitmap remoteCover = remoteCoverImages.get(pendingKey);
        if (remoteCover != null) {
            art.setImageBitmap(remoteCover);
        } else {
            Bitmap cachedPanda = cachedArtworkBitmap(this, R.drawable.party_panda, 160);
            if (cachedPanda != null) art.setImageBitmap(cachedPanda);
            else art.setImageResource(R.drawable.party_panda);
        }
        pendingCoverViews.put(pendingKey, art);
        art.setAlpha(.28f);
        shapeClip.addView(art, new FrameLayout.LayoutParams(-1, -1));
        shapeClip.addView(expressiveSpinner(30, true), new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER));
        cover.addView(shapeClip, new FrameLayout.LayoutParams(-1, -1));
        addCover(tile, cover, "telegram");
        TextView title = styledText(pack.title(), 14, cachedOnSurface, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setGravity(Gravity.CENTER);
        addFull(tile, title, 6);
        TextView meta = styledText("Downloading…", 12, cachedOnSurfaceVariant, false);
        meta.setGravity(Gravity.CENTER);
        addFull(tile, meta, 2);
        return tile;
    }

    private MaterialButton actionRow(String label, int icon, int ink, boolean forward, Runnable action) {
        var button = (MaterialButton) getLayoutInflater().inflate(R.layout.pack_action, null);
        button.setText(label);
        button.setAllCaps(false);
        button.setSingleLine(false);
        button.setTextSize(16);
        button.setTextColor(ink);
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setCornerRadius(dp(16));
        button.setPadding(dp(12), dp(12), dp(12), dp(12));
        button.setMinimumHeight(dp(60));
        button.setIconResource(icon);
        button.setIconSize(dp(24));
        button.setIconPadding(dp(16));
        button.setIconTint(ColorStateList.valueOf(ink));
        if (forward) {
            var arrow = ContextCompat.getDrawable(this, R.drawable.ic_next).mutate();
            arrow.setTint(color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY));
            arrow.setAlpha(145);
            arrow.setAutoMirrored(true);
            arrow.setBounds(0, 0, dp(18), dp(18));
            button.setCompoundDrawablesRelative(button.getIcon(), null, arrow, null);
        }
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private View expressiveIconBadge(int iconRes, int iconTint, int containerColor) {
        FrameLayout box = new FrameLayout(this);
        box.setBackground(roundedRect(containerColor, 14, Color.TRANSPARENT));
        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setColorFilter(iconTint);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER);
        box.addView(icon, lp);
        box.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(42)));
        return box;
    }

    private LinearLayout expressiveListRow(
            View leading, String title, String subtitle, int titleColor, int subtitleColor,
            boolean forward, Runnable onClick, TextView[] subtitleOut) {
        LinearLayout item = row();
        item.setPadding(dp(16), dp(14), dp(16), dp(14));
        item.setMinimumHeight(dp(68));
        item.setFocusable(true);
        item.setClickable(true);
        if (leading != null) item.addView(leading);
        LinearLayout textCol = column();
        TextView titleView = styledText(title, 16, titleColor, true);
        textCol.addView(titleView);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView subView = styledText(subtitle, 13, subtitleColor, false);
            addFull(textCol, subView, 2);
            if (subtitleOut != null && subtitleOut.length > 0) subtitleOut[0] = subView;
        }
        addWeighted(item, textCol, leading != null ? 14 : 0);
        if (forward) {
            ImageView arrow = new ImageView(this);
            arrow.setImageResource(R.drawable.ic_next);
            arrow.setColorFilter(subtitleColor);
            arrow.setAlpha(.65f);
            item.addView(arrow, new LinearLayout.LayoutParams(dp(18), dp(18)));
        }
        item.setOnClickListener(v -> onClick.run());
        return item;
    }

    private void addExpressiveGroup(LinearLayout parent, List<View> rows, int containerColor, int topMarginDp) {
        if (rows.isEmpty()) return;
        int rippleColor = androidx.core.graphics.ColorUtils.setAlphaComponent(
                color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK), 26);
        float outer = dp(24);
        float inner = dp(6);
        for (int i = 0; i < rows.size(); i++) {
            View rowView = rows.get(i);
            boolean first = (i == 0);
            boolean last = (i == rows.size() - 1);
            float topR = first ? outer : inner;
            float botR = last ? outer : inner;
            float[] radii = {topR, topR, topR, topR, botR, botR, botR, botR};
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(containerColor);
            bg.setCornerRadii(radii);
            GradientDrawable mask = new GradientDrawable();
            mask.setColor(Color.WHITE);
            mask.setCornerRadii(radii);
            rowView.setBackground(new android.graphics.drawable.RippleDrawable(
                    ColorStateList.valueOf(rippleColor), bg, mask));
            rowView.setClipToOutline(true);
            addFull(parent, rowView, first ? topMarginDp : 3);
        }
    }

    private void addExpressiveSectionHeader(LinearLayout parent, String title, int color, int topMarginDp) {
        TextView heading = styledText(title, 15, color, true);
        heading.setPadding(dp(10), 0, dp(10), 0);
        androidx.core.view.ViewCompat.setAccessibilityHeading(heading, true);
        addFull(parent, heading, topMarginDp);
    }

    private void showPackDetail(LibraryRow row) {
        int index = 0;
        if (libraryState != null) {
            for (var item : libraryState.items()) {
                if (row.equals(item.ready())) break;
                index++;
            }
        }
        String key = row.source().name();
        Integer cachedShape = packShapeCache.get(key);
        int shapeIndex = cachedShape != null ? cachedShape : ExpressiveShapes.indexForKey(key);
        showPackDetail(row, shapeIndex, packTint(index), null, null);
    }

    private void showPackDetail(LibraryRow row, int shapeIndex, int tint,
                                android.graphics.Rect originShapeRect,
                                android.graphics.Rect originStickerRect) {
        PackStore.Source source = row.source();
        boolean animateHero = originShapeRect != null && originStickerRect != null
                && !originShapeRect.isEmpty() && android.animation.ValueAnimator.areAnimatorsEnabled();
        FrameLayout detailRoot = new FrameLayout(this);
        detailRoot.setClipChildren(false);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setClipChildren(false);
        detailRoot.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        AlertDialog detail = screen("", detailRoot, true, false, !animateHero);
        int surface = color(com.google.android.material.R.attr.colorSurface, Color.WHITE);
        int cardSurface = cachedNightMode
                ? color(com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.rgb(42, 34, 30))
                : color(com.google.android.material.R.attr.colorSurfaceContainerLowest, Color.WHITE);
        int ink = color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK);
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY);
        int accent = color(androidx.appcompat.R.attr.colorPrimary, ink);
        int iconContainer = color(com.google.android.material.R.attr.colorSecondaryContainer, tint);
        int onIconContainer = color(com.google.android.material.R.attr.colorOnSecondaryContainer, ink);
        int errorColor = color(androidx.appcompat.R.attr.colorError, Color.RED);
        int errorContainer = color(com.google.android.material.R.attr.colorErrorContainer,
                androidx.core.graphics.ColorUtils.setAlphaComponent(errorColor, 36));
        int onErrorContainer = color(com.google.android.material.R.attr.colorOnErrorContainer, errorColor);

        boolean darkQuadrant = androidx.core.graphics.ColorUtils.calculateLuminance(tint) < 0.42;
        int heroInk = darkQuadrant ? Color.WHITE : Color.rgb(28, 22, 19);
        int heroMuted = androidx.core.graphics.ColorUtils.setAlphaComponent(heroInk, 185);

        // Update status bar icon contrast against the top-left quadrant tint.
        var detailWindow = detail.getWindow();
        if (detailWindow != null) {
            var controller = androidx.core.view.WindowCompat.getInsetsController(detailWindow, detailWindow.getDecorView());
            if (controller != null) controller.setAppearanceLightStatusBars(!darkQuadrant);
        }

        FrameLayout scrollCanvas = new FrameLayout(this);
        scrollCanvas.setClipChildren(false);
        scroll.addView(scrollCanvas, new FrameLayout.LayoutParams(-1, -2));

        var heroShape = new ExpressiveShapes.HeroQuadrantView(this, shapeIndex, tint);
        scrollCanvas.addView(heroShape, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout contentCol = column();
        contentCol.setClipChildren(false);
        scrollCanvas.addView(contentCol, new FrameLayout.LayoutParams(-1, -2));

        // Top hero header sitting inside the giant top-left scalloped quadrant (matches sketch).
        LinearLayout heroHeader = column();
        heroHeader.setClipChildren(false);
        heroHeader.setClipToPadding(false);
        LinearLayout topBar = row();
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        var backBtn = new MaterialButton(this, null, com.google.android.material.R.attr.materialIconButtonStyle);
        backBtn.setContentDescription("Back");
        backBtn.setIconResource(androidx.appcompat.R.drawable.abc_ic_ab_back_material);
        backBtn.setIconSize(dp(24));
        backBtn.setIconPadding(0);
        backBtn.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
        backBtn.setIconTint(ColorStateList.valueOf(heroInk));
        backBtn.setPadding(0, 0, 0, 0);
        backBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        topBar.addView(backBtn);

        TextView titleView = styledText(source.title(), 24, heroInk, true);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setPadding(dp(4), 0, dp(44), 0);
        androidx.core.view.ViewCompat.setAccessibilityHeading(titleView, true);
        addWeighted(topBar, titleView, 2);
        heroHeader.addView(topBar, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout heroArtRow = new LinearLayout(this) {
            @Override protected void dispatchDraw(android.graphics.Canvas canvas) {
                android.graphics.Path mask = heroShape.currentPath();
                if (!mask.isEmpty()) {
                    int save = canvas.save();
                    float ox = heroHeader.getLeft() + getLeft();
                    float oy = heroHeader.getTop() + getTop();
                    canvas.translate(-ox, -oy);
                    canvas.clipPath(mask);
                    canvas.translate(ox, oy);
                    super.dispatchDraw(canvas);
                    canvas.restoreToCount(save);
                    return;
                }
                super.dispatchDraw(canvas);
            }
        };
        heroArtRow.setOrientation(LinearLayout.HORIZONTAL);
        heroArtRow.setClipChildren(false);
        heroArtRow.setClipToPadding(false);
        heroArtRow.setGravity(Gravity.CENTER_VERTICAL);
        heroArtRow.setPadding(dp(18), dp(12), dp(24), dp(8));
        heroShape.setMaskedTarget(heroArtRow);

        ImageView cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (!row.previews().isEmpty()) {
            File main = row.previews().get(0);
            Bitmap cachedCover = PREVIEWS.get(main.getPath());
            if (cachedCover != null) cover.setImageBitmap(cachedCover);
            else {
                Bitmap panda = cachedArtworkBitmap(this, R.drawable.party_panda, 160);
                if (panda != null) cover.setImageBitmap(panda);
            }
            previewExecutor.execute(() -> {
                Bitmap bitmap = BitmapFactory.decodeFile(main.getPath());
                if (bitmap != null) runOnUiThread(() -> { if (detail.isShowing()) cover.setImageBitmap(bitmap); });
            });
            cover.setContentDescription("View stickers in " + source.title());
            cover.setOnClickListener(v -> showStickerGallery(source));
        } else {
            Bitmap panda = cachedArtworkBitmap(this, R.drawable.party_panda, 160);
            if (panda != null) cover.setImageBitmap(panda);
            else cover.setImageResource(R.drawable.party_panda);
        }
        int coverSize = dp(shouldStackLibraryControls() ? 104 : 126);
        heroArtRow.addView(cover, new LinearLayout.LayoutParams(coverSize, coverSize));

        LinearLayout heroMeta = column();
        LinearLayout originRow = row();
        int logo = providerArt(source.effectiveProvider());
        if (logo != 0) originRow.addView(artwork(logo, 6), new LinearLayout.LayoutParams(dp(18), dp(18)));
        addWeighted(originRow, styledText(source.providerLabel(), 14, heroInk, true), logo == 0 ? 0 : 6);
        heroMeta.addView(originRow);
        int stickerCount = source.stickerCount();
        String countText = stickerCount > 0
                ? stickerCount + (stickerCount == 1 ? " sticker" : " stickers")
                : "Waiting for sync";
        addFull(heroMeta, styledText(countText, 13, heroMuted, false), 4);
        String updated = source.checkedAt() == 0 ? "Not synced yet" : "Updated " +
                java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                        .format(new java.util.Date(source.checkedAt()));
        addFull(heroMeta, styledText(updated, 12, heroMuted, false), 2);
        addWeighted(heroArtRow, heroMeta, 14);
        heroHeader.addView(heroArtRow, new LinearLayout.LayoutParams(-1, -2));
        contentCol.addView(heroHeader, new LinearLayout.LayoutParams(-1, -2));

        // Expressive segmented list body right below the scalloped quadrant.
        LinearLayout listBody = column();
        contentCol.addView(listBody, new LinearLayout.LayoutParams(-1, -2));

        if (!source.error().isEmpty()) {
            LinearLayout errCard = column();
            errCard.setPadding(dp(16), dp(14), dp(16), dp(14));
            errCard.setBackground(roundedRect(errorContainer, 24, Color.TRANSPARENT));
            errCard.addView(styledText(source.error(), 14, onErrorContainer, false));
            addFull(listBody, errCard, 4);
        }
        if (source.retiredParts() > 0) {
            LinearLayout noticeCard = column();
            noticeCard.setPadding(dp(16), dp(12), dp(16), dp(12));
            noticeCard.setBackground(roundedRect(cardSurface, 20, Color.TRANSPARENT));
            noticeCard.addView(styledText(
                    "Some older parts were replaced. Remove them in WhatsApp if they’re still listed.",
                    13, muted, false));
            addFull(listBody, noticeCard, 8);
        }

        if (!source.packs().isEmpty()) {
            // 1. "Send to" right below the scalloped quadrant (matches sketch).
            addExpressiveSectionHeader(listBody, "Send to", accent, 6);
            List<View> sendRows = new ArrayList<>();

            int parts = source.packs().size();
            String initialStatus = row.whatsAppInProgress() ? "Resume import" : "Ready to add";
            if (parts > 1) initialStatus += " · " + parts + " parts";
            TextView[] statusOut = new TextView[1];
            View waLeading = artwork(R.drawable.brand_whatsapp, 12);
            waLeading.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(42)));
            LinearLayout whatsappRow = expressiveListRow(
                    waLeading, "WhatsApp", initialStatus, ink, muted, true,
                    () -> {
                        if (row.whatsAppInProgress()) resumeWhatsAppImport(source.name());
                        else chooseWhatsAppPart(source);
                    }, statusOut);
            whatsappRow.setContentDescription(row.whatsAppInProgress() ? "Resume WhatsApp import" : "Add to WhatsApp");
            TextView statusView = statusOut[0];
            if (parts > 0 && statusView != null) {
                var packList = source.packs();
                String authority = WhatsAppStickerProvider.authority(this);
                Runnable refreshStatus = () -> whatsappExecutor.execute(() -> {
                    String client = null;
                    for (String candidate : CLIENTS) {
                        if (whatsAppImportIntent(packList.get(0)).setPackage(candidate)
                                .resolveActivity(getPackageManager()) != null) {
                            client = candidate;
                            break;
                        }
                    }
                    if (client == null) return;
                    List<WhatsAppInstallStatus.Part> checked = new ArrayList<>();
                    for (PackStore.Pack pack : packList) {
                        if (Thread.currentThread().isInterrupted()) return;
                        var partStatus = WhatsAppInstallStatus.query(getContentResolver(), client, authority, pack.id());
                        checked.add(new WhatsAppInstallStatus.Part(pack, partStatus));
                    }
                    String label = WhatsAppInstallStatus.rowStatusLabel(checked);
                    boolean isUpToDate = "Up to date".equals(label);
                    if (parts > 1 && !isUpToDate) label += " · " + parts + " parts";
                    String finalLabel = label;
                    runOnUiThread(() -> {
                        openPackAlreadyUpToDate = isUpToDate;
                        if (!isDestroyed() && statusView.isAttachedToWindow()) {
                            statusView.setText(finalLabel);
                        }
                    });
                });
                refreshOpenPackWhatsAppStatus = refreshStatus;
                celebrateOpenPackDetail = () -> detailRoot.post(() -> celebrateBar(detailRoot, whatsappRow));
                if (!row.whatsAppInProgress()) refreshStatus.run();
            }
            sendRows.add(whatsappRow);

            sendRows.add(expressiveListRow(
                    expressiveIconBadge(R.drawable.ic_export, onIconContainer, iconContainer),
                    "Export a file", "Save backup or convert for other apps", ink, muted, true,
                    () -> chooseFileConversion(source), null));
            addExpressiveGroup(listBody, sendRows, cardSurface, 10);

            // 2. "Stickers" expressive segmented preview + gallery card.
            addExpressiveSectionHeader(listBody, "Stickers", accent, 20);
            List<View> stickerRows = new ArrayList<>();
            List<File> stripPreviews = previewFilesFor(store, source, 5);
            if (!stripPreviews.isEmpty()) {
                LinearLayout strip = row();
                strip.setPadding(dp(12), dp(14), dp(12), dp(14));
                for (File file : stripPreviews) {
                    var image = new ImageView(this);
                    image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    image.setPadding(dp(4), 0, dp(4), 0);
                    loadStickerPreview(image, file, () -> !isDestroyed());
                    strip.addView(image, new LinearLayout.LayoutParams(0, dp(60), 1));
                }
                strip.setWeightSum(5);
                strip.setContentDescription("Preview " + source.title());
                strip.setOnClickListener(v -> showStickerGallery(source));
                stickerRows.add(strip);
            }
            int count = source.stickerCount();
            LinearLayout galleryRow = expressiveListRow(
                    expressiveIconBadge(R.drawable.ic_grid, onIconContainer, iconContainer),
                    "View " + count + (count == 1 ? " sticker" : " stickers"),
                    "Browse, copy, or share individually", ink, muted, true,
                    () -> showStickerGallery(source), null);
            galleryRow.setContentDescription("View all stickers");
            stickerRows.add(galleryRow);
            addExpressiveGroup(listBody, stickerRows, cardSurface, 10);
        }

        // 3. "Pack" expressive segmented management group.
        addExpressiveSectionHeader(listBody, "Pack", accent, 20);
        List<View> manageRows = new ArrayList<>();
        if (!source.isFile()) {
            manageRows.add(expressiveListRow(
                    expressiveIconBadge(R.drawable.ic_sync, onIconContainer, iconContainer),
                    "Sync now", "Check Telegram for pack updates", ink, muted, false,
                    () -> { detail.dismiss(); syncOne(source); }, null));
            manageRows.add(expressiveListRow(
                    expressiveIconBadge(R.drawable.ic_rebuild, onIconContainer, iconContainer),
                    "Recreate sticker pack", "Re-download and rebuild all stickers", ink, muted, false,
                    () -> { detail.dismiss(); syncOne(source, true); }, null));
        }
        manageRows.add(expressiveListRow(
                expressiveIconBadge(R.drawable.ic_trash, onErrorContainer, errorContainer),
                source.isFile() ? "Remove pack" : "Stop tracking",
                source.isFile() ? "Delete this pack from your library" : "Remove from Sticker Fiesta",
                errorColor, muted, false, () -> confirmRemoval(source), null));
        addExpressiveGroup(listBody, manageRows, cardSurface, 10);

        // Apply edge-to-edge insets cleanly so quadrant covers status bar and "Send to" starts below scallops.
        final int[] topInsetRef = {0};
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(detailRoot, (view, insets) -> {
            var bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()
                    | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            topInsetRef[0] = bars.top;
            heroShape.setTopInsetPx(bars.top);
            heroHeader.setPadding(bars.left + dp(8), bars.top + dp(8), bars.right + dp(12), dp(12));
            int screenW = getResources().getDisplayMetrics().widthPixels;
            heroHeader.setMinimumHeight(bars.top + Math.round(screenW * 0.84f));
            listBody.setPadding(dp(16) + bars.left, dp(8), dp(16) + bars.right, dp(32) + bars.bottom);
            return insets;
        });

        // Shared-element hero morph animation from grid tile -> top-left quadrant (and reverse on back tap).
        final Runnable[] reverseDismiss = {detail::dismiss};
        if (animateHero) {
            View pageView = screenPages.get(detail);
            detailRoot.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    detailRoot.getViewTreeObserver().removeOnPreDrawListener(this);
                    if (topInsetRef[0] == 0) {
                        var rootInsets = androidx.core.view.ViewCompat.getRootWindowInsets(detailRoot);
                        if (rootInsets != null) {
                            int t = rootInsets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()
                                    | androidx.core.view.WindowInsetsCompat.Type.displayCutout()).top;
                            topInsetRef[0] = t;
                            heroShape.setTopInsetPx(t);
                        }
                    }
                    int[] rootLoc = new int[2];
                    detailRoot.getLocationOnScreen(rootLoc);
                    int[] coverLoc = new int[2];
                    cover.getLocationOnScreen(coverLoc);

                    float[] rest = new float[3];
                    heroShape.computeRestingTransform(detailRoot.getWidth(), rest);
                    float endCx = rest[0], endCy = rest[1], endR = rest[2];
                    float startCx = originShapeRect.exactCenterX() - rootLoc[0];
                    float startCy = originShapeRect.exactCenterY() - rootLoc[1];
                    float startR = Math.min(originShapeRect.width(), originShapeRect.height()) / 2f;

                    float endCoverCx = coverLoc[0] + cover.getWidth() / 2f;
                    float endCoverCy = coverLoc[1] + cover.getHeight() / 2f;
                    float startDx = originStickerRect.exactCenterX() - endCoverCx;
                    float startDy = originStickerRect.exactCenterY() - endCoverCy;
                    float startScale = Math.max(0.25f,
                            originStickerRect.width() / (float) Math.max(1, cover.getWidth()));

                    if (pageView != null) pageView.setBackgroundColor(Color.TRANSPARENT);
                    heroShape.setTransform(startCx, startCy, startR, 0f);
                    cover.setTranslationX(startDx);
                    cover.setTranslationY(startDy);
                    cover.setScaleX(startScale);
                    cover.setScaleY(startScale);
                    topBar.setAlpha(0f);
                    topBar.setTranslationY(dp(14));
                    heroMeta.setAlpha(0f);
                    heroMeta.setTranslationY(dp(16));
                    listBody.setAlpha(0f);
                    listBody.setTranslationY(dp(28));

                    var springCurve = new android.view.animation.PathInterpolator(0.08f, 0.88f, 0.18f, 1.015f);
                    var enterAnim = android.animation.ValueAnimator.ofFloat(0f, 1f);
                    enterAnim.setDuration(450);
                    enterAnim.setInterpolator(springCurve);
                    enterAnim.addUpdateListener(anim -> {
                        float t = (float) anim.getAnimatedValue();
                        float raw = anim.getAnimatedFraction();
                        heroShape.setTransform(
                                startCx + (endCx - startCx) * t,
                                startCy + (endCy - startCy) * t,
                                startR + (endR - startR) * t,
                                ExpressiveShapes.RESTING_ROTATION_DEG * t);
                        cover.setTranslationX(startDx * (1f - t));
                        cover.setTranslationY(startDy * (1f - t));
                        float s = startScale + (1f - startScale) * t;
                        cover.setScaleX(s);
                        cover.setScaleY(s);
                        if (pageView != null) {
                            int bgAlpha = Math.round(255f * Math.min(1f, raw / 0.55f));
                            pageView.setBackgroundColor(androidx.core.graphics.ColorUtils.setAlphaComponent(surface, bgAlpha));
                        }
                        float chromeT = Math.max(0f, Math.min(1f, (raw - 0.18f) / 0.72f));
                        float easeChrome = 1f - (1f - chromeT) * (1f - chromeT);
                        topBar.setAlpha(easeChrome);
                        topBar.setTranslationY(dp(14) * (1f - easeChrome));
                        heroMeta.setAlpha(easeChrome);
                        heroMeta.setTranslationY(dp(16) * (1f - easeChrome));
                        float listT = Math.max(0f, Math.min(1f, (raw - 0.24f) / 0.76f));
                        float easeList = 1f - (1f - listT) * (1f - listT);
                        listBody.setAlpha(easeList);
                        listBody.setTranslationY(dp(28) * (1f - easeList));
                    });
                    enterAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                        @Override public void onAnimationEnd(android.animation.Animator animation) {
                            heroShape.setResting();
                            if (pageView != null) pageView.setBackgroundColor(surface);
                            cover.setTranslationX(0f);
                            cover.setTranslationY(0f);
                            cover.setScaleX(1f);
                            cover.setScaleY(1f);
                            topBar.setAlpha(1f);
                            topBar.setTranslationY(0f);
                            heroMeta.setAlpha(1f);
                            heroMeta.setTranslationY(0f);
                            listBody.setAlpha(1f);
                            listBody.setTranslationY(0f);
                        }
                    });
                    enterAnim.start();

                    final boolean[] exiting = {false};
                    reverseDismiss[0] = () -> {
                        if (exiting[0]) return;
                        exiting[0] = true;
                        enterAnim.cancel();
                        if (scroll.getScrollY() > dp(24)) {
                            if (detailWindow != null) detailWindow.setWindowAnimations(R.style.StickerFiestaFadeAnimations);
                            detail.dismiss();
                            return;
                        }
                        var exitAnim = android.animation.ValueAnimator.ofFloat(0f, 1f);
                        exitAnim.setDuration(250);
                        exitAnim.setInterpolator(new android.view.animation.PathInterpolator(0.3f, 0f, 0.8f, 0.15f));
                        exitAnim.addUpdateListener(anim -> {
                            float t = (float) anim.getAnimatedValue();
                            heroShape.setTransform(
                                    endCx + (startCx - endCx) * t,
                                    endCy + (startCy - endCy) * t,
                                    endR + (startR - endR) * t,
                                    ExpressiveShapes.RESTING_ROTATION_DEG * (1f - t));
                            cover.setTranslationX(startDx * t);
                            cover.setTranslationY(startDy * t);
                            float s = 1f + (startScale - 1f) * t;
                            cover.setScaleX(s);
                            cover.setScaleY(s);
                            float fade = Math.max(0f, 1f - t * 2.2f);
                            topBar.setAlpha(fade);
                            heroMeta.setAlpha(fade);
                            listBody.setAlpha(fade);
                            if (pageView != null) {
                                int bgAlpha = Math.round(255f * (1f - t));
                                pageView.setBackgroundColor(androidx.core.graphics.ColorUtils.setAlphaComponent(surface, bgAlpha));
                            }
                        });
                        exitAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                            @Override public void onAnimationEnd(android.animation.Animator animation) {
                                if (detail.isShowing()) detail.dismiss();
                            }
                        });
                        exitAnim.start();
                    };
                    return false;
                }
            });
        }
        backBtn.setOnClickListener(v -> reverseDismiss[0].run());

        packDetail = detail;
        detailSource = source;
        showDialog(detail, () -> {
            if (packDetail == detail) {
                packDetail = null;
                detailSource = null;
                refreshOpenPackWhatsAppStatus = null;
                celebrateOpenPackDetail = null;
                openPackAlreadyUpToDate = false;
            }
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
        if (preview.getDrawable() instanceof android.graphics.drawable.Animatable animation) animation.stop();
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
        while (longestSide / sampleSize > 256) sampleSize *= 2;
        return sampleSize;
    }

    private static List<File> previewFilesFor(PackStore store, PackStore.Source source, int maxCount) {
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
        private boolean animated;
        private List<PackStore.Sticker> stickers;
        private List<StickerRange> ranges = Collections.emptyList();
        private StickerRange visibleRange;
        private String title;
        private volatile Object previewRevision = new Object();

        StickerGallery(PackStore.Source source) {
            sourceName = source.name();
            title = source.title();
            animated = source.packs().stream().anyMatch(PackStore.Pack::animated);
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
            grid.setColumnWidth(dp(100));
            grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
            grid.setHorizontalSpacing(dp(8));
            grid.setVerticalSpacing(dp(8));
            grid.setPadding(dp(20), dp(12), dp(20), dp(8));
            grid.setClipToPadding(false);
            grid.setRecyclerListener(view -> clearStickerPreview((ImageView) view));
            grid.setAdapter(this);
            LinearLayout content = column();
            LinearLayout.LayoutParams selectorLayout = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            selectorLayout.setMarginStart(dp(20));
            selectorLayout.setMarginEnd(dp(20));
            content.addView(rangeSelector, selectorLayout);
            content.addView(grid, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            dialog = screen(title, content);
            grid.setOnItemLongClickListener((parent, view, position, id) -> {
                var item = getItem(position);
                var menu = new androidx.appcompat.widget.PopupMenu(MainActivity.this, view);
                menu.getMenu().add("Expand").setOnMenuItemClickListener(action -> {
                    previewSticker(sourceName, new ArrayList<>(stickers.subList(visibleRange.start(), visibleRange.end())), position);
                    return true;
                });
                menu.getMenu().add("Copy sticker").setOnMenuItemClickListener(action -> {
                    shareSticker(sourceName, item, true, false, dialog);
                    return true;
                });
                if (animated) {
                    menu.getMenu().add("Copy as GIF").setOnMenuItemClickListener(action -> {
                        shareSticker(sourceName, item, true, true, dialog);
                        return true;
                    });
                }
                menu.getMenu().add("Share").setOnMenuItemClickListener(action -> {
                    shareSticker(sourceName, item, false, false, dialog);
                    return true;
                });
                menu.show();
                return true;
            });

            grid.setOnItemClickListener((parent, view, position, id) ->
                    previewSticker(sourceName, new ArrayList<>(stickers.subList(visibleRange.start(), visibleRange.end())), position));
        }

        void refresh(PackStore.Source source) {
            if (source == null || source.packs().isEmpty()) {
                dialog.dismiss();
                showStatus("This sticker pack is no longer available.", true);
                return;
            }
            if (!title.equals(source.title())) {
                title = source.title();
                com.google.android.material.appbar.MaterialToolbar toolbar = dialog.getWindow().getDecorView().findViewWithTag("screenToolbar");
                toolbar.setTitle(title);
            }
            animated = source.packs().stream().anyMatch(PackStore.Pack::animated);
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
                    var file = store.asset(sourceName, sticker.file());
                    if (animated && Build.VERSION.SDK_INT >= 28) {
                        var request = new PreviewRequest();
                        image.setTag(request);
                        previewExecutor.execute(() -> {
                            if (request.replaced || revision != previewRevision) return;
                            try {
                                var drawable = android.graphics.ImageDecoder.decodeDrawable(
                                        android.graphics.ImageDecoder.createSource(file),
                                        (decoder, info, src) -> decoder.setTargetSize(dp(88), dp(88)));
                                runOnUiThread(() -> {
                                    if (request.replaced || revision != previewRevision || isDestroyed()) return;
                                    image.setImageDrawable(drawable);
                                    if (drawable instanceof android.graphics.drawable.Animatable animation) animation.start();
                                });
                            } catch (IOException | RuntimeException ignored) {
                                runOnUiThread(() -> {
                                    if (!request.replaced && revision == previewRevision && !isDestroyed())
                                        loadStickerPreview(image, file, () -> revision == previewRevision);
                                });
                            }
                        });
                    } else loadStickerPreview(image, file, () -> revision == previewRevision);
                } catch (IllegalArgumentException ignored) {
                    // Keep the original position visible if a saved asset path is invalid.
                }
            }
            return image;
        }
    }

    private void previewSticker(String name, List<PackStore.Sticker> stickers, int position) {
        var content = column();
        var pager = new androidx.viewpager.widget.ViewPager(this);
        var dialog = screen("Sticker preview", content);
        var caption = styledText("", 18, color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK), true);
        caption.setGravity(Gravity.CENTER);
        caption.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.setPadding(dp(16), 0, dp(16), dp(20));
        content.addView(pager, new LinearLayout.LayoutParams(-1, 0, 1));
        pager.setAdapter(new androidx.viewpager.widget.PagerAdapter() {
            @Override public int getCount() { return stickers.size(); }
            @Override public boolean isViewFromObject(View view, Object item) { return view == item; }
            @Override public Object instantiateItem(ViewGroup parent, int index) {
                ImageView image = new ImageView(MainActivity.this);
                image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                image.setContentDescription("Sticker " + (index + 1));
                parent.addView(image);
                File file = store.asset(name, stickers.get(index).file());
                image.setOnLongClickListener(view -> {
                    previewExecutor.execute(() -> {
                        try {
                            var shared = StickerShare.prepare(MainActivity.this, file, false);
                            runOnUiThread(() -> {
                                if (view.isAttachedToWindow() && dialog.isShowing()) {
                                    view.startDragAndDrop(StickerShare.clip(MainActivity.this, shared),
                                            new View.DragShadowBuilder(view), null,
                                            View.DRAG_FLAG_GLOBAL | View.DRAG_FLAG_GLOBAL_URI_READ);
                                }
                            });
                        } catch (IOException error) {
                            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                                    "Couldn’t open this sticker.", Toast.LENGTH_SHORT).show());
                        }
                    });
                    return true;
                });
                previewExecutor.execute(() -> {
                    try {
                        android.graphics.drawable.Drawable drawable = Build.VERSION.SDK_INT >= 28
                                ? android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(file))
                                : android.graphics.drawable.Drawable.createFromPath(file.getPath());
                        runOnUiThread(() -> {
                            if (!dialog.isShowing() || image.getParent() == null) return;
                            image.setImageDrawable(drawable);
                            if (drawable instanceof android.graphics.drawable.Animatable animation) animation.start();
                        });
                    } catch (IOException | RuntimeException error) {
                        runOnUiThread(() -> {
                            if (dialog.isShowing()) image.setImageResource(android.R.drawable.ic_dialog_alert);
                        });
                    }
                });
                return image;
            }
            @Override public void destroyItem(ViewGroup parent, int index, Object item) {
                ImageView image = (ImageView) item;
                if (image.getDrawable() instanceof android.graphics.drawable.Animatable animation) animation.stop();
                parent.removeView(image);
            }
        });
        var nav = row();
        var previous = tonalButton("‹", () -> pager.setCurrentItem(pager.getCurrentItem() - 1));
        previous.setContentDescription("Previous sticker");
        var next = tonalButton("›", () -> pager.setCurrentItem(pager.getCurrentItem() + 1));
        next.setContentDescription("Next sticker");
        nav.addView(previous);
        addWeighted(nav, caption, 0);
        nav.addView(next);
        addFull(content, nav, 8);
        var gif = tonalButton("Copy as GIF", () -> shareSticker(name, stickers.get(pager.getCurrentItem()), true, true, dialog));
        var listener = new androidx.viewpager.widget.ViewPager.SimpleOnPageChangeListener() {
            @Override public void onPageSelected(int index) {
                gif.setVisibility(View.GONE);
                previewExecutor.execute(() -> {
                    try (var stream = new FileInputStream(store.asset(name, stickers.get(index).file()))) {
                        byte[] header = new byte[30];
                        if (stream.read(header) == header.length && AnimatedWebp.isAnimated(header)) {
                            runOnUiThread(() -> {
                                if (index == pager.getCurrentItem()) gif.setVisibility(View.VISIBLE);
                            });
                        }
                    } catch (IOException | IllegalArgumentException ignored) {}
                });
                String emoji = stickers.get(index).emoji();
                caption.setText((index + 1) + " of " + stickers.size() + (TextUtils.isEmpty(emoji) ? "" : "  " + emoji.replace(",", " ")));
                previous.setEnabled(index > 0);
                next.setEnabled(index + 1 < stickers.size());
            }
        };
        pager.addOnPageChangeListener(listener);
        pager.setCurrentItem(position, false);
        listener.onPageSelected(position);
        var actions = row();
        addWeighted(actions, tonalButton("Copy sticker", () -> shareSticker(name, stickers.get(pager.getCurrentItem()), true, false, dialog)), 0);
        addWeighted(actions, filledButton("Share", () -> shareSticker(name, stickers.get(pager.getCurrentItem()), false, false, dialog)), 8);
        addFull(content, actions, 16);
        addFull(content, gif, 8);
        showDialog(dialog, () -> pager.setAdapter(null));
    }

    private boolean preparingGif;

    private void shareSticker(String name, PackStore.Sticker sticker, boolean copy, boolean gif, AlertDialog dialog) {
        if (gif && preparingGif) return;
        if (gif) {
            preparingGif = true;
            Toast.makeText(this, "Preparing GIF…", Toast.LENGTH_SHORT).show();
        }
        previewExecutor.execute(() -> {
            try {
                File file = StickerShare.prepare(this, store.asset(name, sticker.file()), gif);
                runOnUiThread(() -> {
                    if (!dialog.isShowing() || isDestroyed()) return;
                    try {
                        StickerShare.send(this, file, copy);
                        if (copy && Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Sticker copied", Toast.LENGTH_SHORT).show();
                    } catch (ActivityNotFoundException | SecurityException error) {
                        Toast.makeText(this, "Couldn’t share this sticker.", Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (IOException | IllegalArgumentException error) {
                runOnUiThread(() -> Toast.makeText(this, gif ? "Couldn’t create a GIF." : "Sticker unavailable. Try syncing the pack.", Toast.LENGTH_SHORT).show());
            } finally {
                if (gif) runOnUiThread(() -> preparingGif = false);
            }
        });
    }

    private void showDialog(AlertDialog dialog) {
        showDialog(dialog, () -> {});
    }

    private void showDialog(AlertDialog dialog, Runnable didDismiss) {
        dialogs.add(dialog);
        dialog.setOnDismissListener(dismissed -> {
            dialogs.remove(dismissed);
            screenPages.remove(dismissed);
            didDismiss.run();
            library.post(this::drainPendingImports);
        });
        dialog.show();
    }

    private View previousScreenPage(AlertDialog current) {
        View previous = null;
        for (Map.Entry<AlertDialog, View> entry : screenPages.entrySet()) {
            if (entry.getKey() == current) break;
            if (entry.getKey().isShowing()) previous = entry.getValue();
        }
        if (previous != null) return previous;
        if (rootFrame != null && rootFrame.getChildCount() > 0) return rootFrame.getChildAt(0);
        return rootFrame;
    }

    private AlertDialog screen(String title, View content) {
        return screen(title, content, false);
    }

    private void configureEdgeToEdge(android.view.Window window) {
        if (window == null) return;
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 28) {
            var attrs = window.getAttributes();
            attrs.layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(attrs);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            window.setNavigationBarContrastEnforced(false);
            window.setStatusBarContrastEnforced(false);
        }
        boolean night = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        var controller = androidx.core.view.WindowCompat.getInsetsController(window, window.getDecorView());
        if (controller != null) {
            controller.setAppearanceLightStatusBars(!night);
            controller.setAppearanceLightNavigationBars(!night);
        }
    }

    private AlertDialog screen(String title, View content, boolean lightSheet) {
        return screen(title, content, lightSheet, true, true);
    }

    private AlertDialog screen(String title, View content, boolean lightSheet, boolean showToolbar, boolean fadeWindow) {
        AlertDialog dialog = new AlertDialog.Builder(this, R.style.StickerFiestaTheme).create();
        LinearLayout page = column();
        page.setBackgroundColor(color(com.google.android.material.R.attr.colorSurface, Color.WHITE));
        if (showToolbar) {
            ScrollView innerScroll = content instanceof ScrollView s ? s
                    : (content instanceof FrameLayout f && f.getChildCount() > 0 && f.getChildAt(0) instanceof ScrollView s ? s : null);
            if (innerScroll != null) innerScroll.setClipToPadding(false);
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(page, (view, insets) -> {
                var bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()
                        | androidx.core.view.WindowInsetsCompat.Type.displayCutout()
                        | androidx.core.view.WindowInsetsCompat.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, innerScroll != null ? 0 : bars.bottom);
                if (innerScroll != null && innerScroll.getChildCount() > 0) {
                    var body = innerScroll.getChildAt(0);
                    body.setPadding(body.getPaddingLeft(), body.getPaddingTop(), body.getPaddingRight(), dp(24) + bars.bottom);
                }
                return insets;
            });
            var bar = new com.google.android.material.appbar.MaterialToolbar(this);
            bar.setTitle(title);
            bar.setTag("screenToolbar");
            bar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material);
            bar.setNavigationContentDescription("Back");
            bar.setNavigationOnClickListener(v -> dialog.dismiss());
            page.addView(bar);
        }
        page.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        FrameLayout container = new FrameLayout(this);
        container.setClipChildren(false);
        container.setClipToPadding(false);
        View scrim = new View(this);
        scrim.setBackgroundColor(Color.BLACK);
        scrim.setAlpha(0f);
        container.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        container.addView(page, new FrameLayout.LayoutParams(-1, -1));
        screenPages.put(dialog, page);
        dialog.create();
        dialog.setContentView(container);
        if (Build.VERSION.SDK_INT >= 34) {
            // One clock keeps the outgoing page, shadow and destination in sync.
            class BackMotion extends android.view.ViewOutlineProvider
                    implements android.window.OnBackAnimationCallback, View.OnAttachStateChangeListener {
                final android.view.animation.Interpolator easing =
                        new android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f);
                android.animation.ValueAnimator settling;
                View destination;
                float radius, startY, direction, initialScale, initialX, initialY;
                boolean dragging, closing;

                @Override public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                }

                void render(float scale, float x, float y, float alpha, float depth) {
                    page.setScaleX(scale);
                    page.setScaleY(scale);
                    page.setTranslationX(x);
                    page.setTranslationY(y);
                    page.setAlpha(alpha);
                    radius = dp(28) * depth;
                    page.invalidateOutline();
                    page.setElevation(dp(10) * depth);
                    scrim.setAlpha(0.16f * depth * alpha);
                    if (destination != null) {
                        // Keep the destination covering the window throughout the peek.
                        float zoom = 1f + 0.04f * depth * alpha;
                        destination.setScaleX(zoom);
                        destination.setScaleY(zoom);
                        destination.setTranslationX(-direction * destination.getWidth() * (zoom - 1f) * 0.4f);
                    }
                }

                void stopSettling() {
                    var previous = settling;
                    settling = null;
                    if (previous != null) previous.cancel();
                }

                @Override public void onBackStarted(android.window.BackEvent event) {
                    if (closing) return;
                    stopSettling();
                    dragging = true;
                    startY = event.getTouchY();
                    direction = event.getSwipeEdge() == android.window.BackEvent.EDGE_LEFT ? 1f : -1f;
                    initialScale = page.getScaleX();
                    initialX = page.getTranslationX();
                    initialY = page.getTranslationY();
                    destination = previousScreenPage(dialog);
                }

                @Override public void onBackProgressed(android.window.BackEvent event) {
                    if (closing) return;
                    if (!dragging) onBackStarted(event);
                    float progress = Math.max(0f, Math.min(1f, event.getProgress()));
                    float p = progress * (2f - progress);
                    float scale = initialScale + (0.90f - initialScale) * p;
                    float travel = Math.max(0f, page.getWidth() * 0.05f - dp(8));
                    float dy = (event.getTouchY() - startY) * 0.10f;
                    float limit = Math.min(dp(20), page.getHeight() * 0.025f);
                    render(scale, initialX + (direction * travel - initialX) * p,
                            initialY + (Math.max(-limit, Math.min(limit, dy)) - initialY) * p,
                            1f, Math.min(1f, (1f - scale) * 10f));
                }

                void settle(boolean dismiss) {
                    dragging = false;
                    closing = dismiss;
                    float scale = page.getScaleX();
                    float x = page.getTranslationX(), y = page.getTranslationY();
                    float depth = radius / dp(28);
                    float endX = dismiss ? x + direction * page.getWidth() * 0.15f : 0f;
                    float endScale = dismiss ? scale - 0.045f : 1f;
                    settling = android.animation.ValueAnimator.ofFloat(0f, 1f);
                    settling.setDuration(dismiss ? 200 : 170);
                    settling.setInterpolator(easing);
                    settling.addUpdateListener(animation -> {
                        float t = animation.getAnimatedFraction();
                        render(scale + (endScale - scale) * t, x + (endX - x) * t,
                                y * (1f - t), dismiss ? 1f - t : 1f,
                                dismiss ? depth + (1f - depth) * t : depth * (1f - t));
                    });
                    settling.addListener(new android.animation.AnimatorListenerAdapter() {
                        @Override public void onAnimationEnd(android.animation.Animator animation) {
                            if (animation != settling) return;
                            settling = null;
                            destination = null;
                            if (dismiss && dialog.isShowing()) dialog.dismiss();
                        }
                    });
                    settling.start();
                }

                @Override public void onBackCancelled() {
                    if (dragging) settle(false);
                }

                @Override public void onBackInvoked() {
                    if (closing) return;
                    if (!dragging) {
                        dialog.dismiss();
                        return;
                    }
                    var window = dialog.getWindow();
                    if (window != null) window.setWindowAnimations(0);
                    settle(true);
                }

                @Override public void onViewAttachedToWindow(View view) {}
                @Override public void onViewDetachedFromWindow(View view) {
                    stopSettling();
                    if (destination != null) render(1f, 0f, 0f, 1f, 0f);
                    destination = null;
                }
            }
            BackMotion motion = new BackMotion();
            page.setOutlineProvider(motion);
            page.setClipToOutline(true);
            container.addOnAttachStateChangeListener(motion);
            dialog.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, motion);
        }
        var window = dialog.getWindow();
        if (window != null) {
            window.setLayout(-1, -1);
            window.setWindowAnimations(fadeWindow ? R.style.StickerFiestaFadeAnimations : 0);
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            configureEdgeToEdge(window);
        }
        return dialog;
    }

    private LinearLayout sheetBody(ScrollView scroll, int paper) {
        scroll.setFillViewport(true);
        LinearLayout body = column();
        var sheet = roundedRect(paper, 0, 0);
        float corner = dp(32);
        sheet.setCornerRadii(new float[]{corner,corner,corner,corner,0,0,0,0});
        body.setBackground(sheet);
        body.setPadding(dp(20), dp(24), dp(20), dp(24));
        scroll.addView(body);
        return body;
    }

    private void settingsSection(LinearLayout page, String title) {
        addFull(page, new com.google.android.material.divider.MaterialDivider(this), 12);
        var heading = styledText(title, 14, color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY), true);
        heading.setPadding(dp(12), 0, 0, 0);
        androidx.core.view.ViewCompat.setAccessibilityHeading(heading, true);
        addFull(page, heading, 22);
    }

    private void connectTelegram() {
        String url = SyncEngine.lastServerUrl(this);
        if (url.isEmpty()) showTelegramSettings(null);
        else startTelegramSignIn(url, null);
    }

    private void openBot() {
        String username = getPreferences(MODE_PRIVATE).getString("bot", "");
        if (SyncEngine.session(this) != null && username.matches("[A-Za-z0-9_]+")) {
            returningFromBot = true;
            openExternal("https://t.me/" + username);
        } else connectTelegram();
    }

    private void showSettings() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        AlertDialog dialog = screen("Settings", scroll, true);
        LinearLayout page = column();
        page.setPadding(dp(16), dp(8), dp(16), dp(32));
        scroll.addView(page, new FrameLayout.LayoutParams(-1, -2));

        int cardSurface = cachedNightMode
                ? color(com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.rgb(42, 34, 30))
                : color(com.google.android.material.R.attr.colorSurfaceContainerLowest, Color.WHITE);
        int ink = color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK);
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY);
        int accent = color(androidx.appcompat.R.attr.colorPrimary, ink);
        int primaryContainer = color(com.google.android.material.R.attr.colorPrimaryContainer, cardSurface);
        int onPrimaryContainer = color(com.google.android.material.R.attr.colorOnPrimaryContainer, ink);
        int iconContainer = color(com.google.android.material.R.attr.colorSecondaryContainer, cardSurface);
        int onIconContainer = color(com.google.android.material.R.attr.colorOnSecondaryContainer, ink);
        int errorColor = color(androidx.appcompat.R.attr.colorError, Color.RED);
        int errorContainer = color(com.google.android.material.R.attr.colorErrorContainer,
                androidx.core.graphics.ColorUtils.setAlphaComponent(errorColor, 36));
        int onErrorContainer = color(com.google.android.material.R.attr.colorOnErrorContainer, errorColor);

        var session = SyncEngine.session(this);
        var input = new TextInputLayout(this);
        input.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        float boxR = dp(16);
        input.setBoxCornerRadii(boxR, boxR, boxR, boxR);
        var field = new TextInputEditText(input.getContext());

        // Expressive Telegram account hero card.
        LinearLayout heroCard = row();
        heroCard.setBackground(roundedRect(primaryContainer, 28, Color.TRANSPARENT));
        heroCard.setPadding(dp(18), dp(18), dp(18), dp(18));
        var shapedBadge = new ExpressiveShapes.ShapeClipLayout(this, 0, Color.WHITE);
        ImageView tgIcon = new ImageView(this);
        Bitmap cachedTg = cachedArtworkBitmap(this, R.drawable.brand_telegram, 96);
        if (cachedTg != null) tgIcon.setImageBitmap(cachedTg);
        else tgIcon.setImageResource(R.drawable.brand_telegram);
        tgIcon.setScaleType(ImageView.ScaleType.CENTER_CROP);
        shapedBadge.addView(tgIcon, new FrameLayout.LayoutParams(-1, -1));
        heroCard.addView(shapedBadge, new LinearLayout.LayoutParams(dp(58), dp(58)));
        var account = column();
        var title = styledText("Telegram account", 20, onPrimaryContainer, true);
        androidx.core.view.ViewCompat.setAccessibilityHeading(title, true);
        account.addView(title);
        String subtitle = session == null ? "Send a sticker to the bot to sync its whole pack."
                : "Signed in as " + session.displayName();
        addFull(account, styledText(subtitle, 14,
                androidx.core.graphics.ColorUtils.setAlphaComponent(onPrimaryContainer, 200), false), 4);
        addWeighted(heroCard, account, 16);
        addFull(page, heroCard, 4);

        List<View> accountRows = new ArrayList<>();
        if (session != null) {
            accountRows.add(expressiveListRow(
                    expressiveIconBadge(R.drawable.ic_logout, onIconContainer, iconContainer),
                    "Sign out", "Disconnect Telegram on this device", ink, muted, false, () -> {
                        dialog.dismiss();
                        runWork("Signing out…", () -> {
                            try {
                                new ServerClient(session.serverUrl(), session.sessionToken()).logout();
                            } catch (IOException | IllegalArgumentException ignored) {}
                            SyncEngine.saveSession(this, null);
                            SyncJob.schedule(this);
                            return "Signed out of Telegram.";
                        });
                    }, null));
            accountRows.add(expressiveListRow(
                    expressiveIconBadge(R.drawable.ic_trash, onErrorContainer, errorContainer),
                    "Delete account", "Permanently remove your server account", errorColor, muted, false, () -> {
                        dialog.dismiss();
                        confirmAccountDeletion(session);
                    }, null));
        } else {
            accountRows.add(expressiveListRow(
                    expressiveIconBadge(R.drawable.ic_plane, onPrimaryContainer, primaryContainer),
                    "Connect with Telegram", "Sync all packs you send to the bot", accent, muted, true, () -> {
                        try {
                            String entered = field.getText() == null ? "" : field.getText().toString().trim();
                            String url = entered.isEmpty() ? SyncEngine.bundledServerUrl() : ServerClient.normalizeServerUrl(entered);
                            if (url.isEmpty()) throw new IllegalArgumentException("Enter a Sticker Fiesta server address.");
                            dialog.dismiss();
                            startTelegramSignIn(url, null);
                        } catch (IllegalArgumentException error) {
                            input.setError(error.getMessage());
                        }
                    }, null));
        }
        addExpressiveGroup(page, accountRows, cardSurface, 12);

        // Material 3 Expressive segmented server settings section.
        addExpressiveSectionHeader(page, "Sticker Fiesta server", accent, 22);
        List<View> serverRows = new ArrayList<>();
        LinearLayout serverInputCard = column();
        serverInputCard.setPadding(dp(16), dp(16), dp(16), dp(14));
        input.setHint("Server address");
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        field.setText(SyncEngine.lastServerUrl(this));
        input.addView(field);
        serverInputCard.addView(input, new LinearLayout.LayoutParams(-1, -2));
        String defaultHint = SyncEngine.bundledServerUrl().isEmpty()
                ? "Public WhatsApp links and local pack files work without a server."
                : "Leave blank to use the default Sticker Fiesta server.";
        addFull(serverInputCard, styledText(defaultHint
                + (session == null ? "" : " Changing servers signs you out."), 13, muted, false), 10);
        serverRows.add(serverInputCard);
        serverRows.add(expressiveListRow(
                expressiveIconBadge(R.drawable.ic_check, onIconContainer, iconContainer),
                "Save server address", "Apply and reconnect to this server", accent, muted, false, () -> {
                    try {
                        SyncEngine.saveServerUrl(this, field.getText().toString().trim());
                        SyncJob.schedule(this);
                        renderLibrary();
                        dialog.dismiss();
                        showSettings();
                        Toast.makeText(this, "Server settings saved", Toast.LENGTH_SHORT).show();
                    } catch (IOException | IllegalArgumentException error) {
                        input.setError(error.getMessage());
                    }
                }, null));
        addExpressiveGroup(page, serverRows, cardSurface, 10);

        // Material 3 Expressive segmented sticker keyboard section.
        addExpressiveSectionHeader(page, "Sticker keyboard", accent, 22);
        List<View> keyboardRows = new ArrayList<>();
        boolean keyboardEnabled = isStickerKeyboardEnabled();
        keyboardRows.add(expressiveListRow(
                expressiveIconBadge(R.drawable.ic_keyboard, onIconContainer, iconContainer),
                keyboardEnabled ? "Switch to Sticker keyboard" : "Enable Sticker keyboard",
                keyboardEnabled
                        ? "Enabled · Tap to open Android’s keyboard switcher"
                        : "Send stickers in Google Messages, Instagram, Telegram & more",
                ink, muted, true, () -> {
                    if (isStickerKeyboardEnabled()) {
                        var imm = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                        if (imm != null) imm.showInputMethodPicker();
                    } else {
                        try {
                            startActivity(new Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS));
                        } catch (ActivityNotFoundException error) {
                            Toast.makeText(this, "Open Android Settings → System → Keyboard.", Toast.LENGTH_LONG).show();
                        }
                    }
                }, null));
        if (keyboardEnabled) {
            keyboardRows.add(expressiveListRow(
                    expressiveIconBadge(R.drawable.ic_gear, onIconContainer, iconContainer),
                    "Manage keyboards", "Open Android on-screen keyboard settings", ink, muted, true, () -> {
                        try {
                            startActivity(new Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS));
                        } catch (ActivityNotFoundException ignored) {}
                    }, null));
        }
        addExpressiveGroup(page, keyboardRows, cardSurface, 10);

        // Material 3 Expressive segmented privacy section.
        addExpressiveSectionHeader(page, "Privacy", accent, 22);
        List<View> privacyRows = new ArrayList<>();
        privacyRows.add(expressiveListRow(
                expressiveIconBadge(R.drawable.ic_shield, onIconContainer, iconContainer),
                "Privacy policy", "How Sticker Fiesta handles your data", ink, muted, true,
                this::showPrivacyPolicy, null));
        addExpressiveGroup(page, privacyRows, cardSurface, 10);
        showDialog(dialog);
    }

    private boolean isStickerKeyboardEnabled() {
        var imm = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm == null) return false;
        String pkg = getPackageName();
        for (var info : imm.getEnabledInputMethodList()) {
            if (pkg.equals(info.getPackageName())) return true;
        }
        return false;
    }

    private void showPrivacyPolicy() {
        WebView document = new WebView(this);
        document.setBackgroundColor(Color.TRANSPARENT);
        var settings = document.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true);
        document.loadUrl("file:///android_asset/PrivacyPolicy.html");

        AlertDialog dialog = screen("Privacy policy", document);
        showDialog(dialog, () -> {
            if (document.getParent() instanceof ViewGroup parent) parent.removeView(document);
            document.destroy();
        });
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
        if (parts.size() > 1 && java.util.Arrays.stream(CLIENTS).noneMatch(client ->
                whatsAppImportIntent(parts.get(0)).setPackage(client).resolveActivity(getPackageManager()) != null)) {
            showWhatsAppParts(new WhatsAppHandoff(source.name(), CLIENTS[0]), false, null);
            return;
        }
        chooseWhatsAppClient(parts.get(0), client -> {
            WhatsAppHandoff handoff = new WhatsAppHandoff(source.name(), client);
            boolean resuming = client.equals(whatsAppResume.clientFor(source.name()));
            if (parts.size() == 1 && !resuming) {
                pendingWhatsAppWasAlreadyComplete = openPackAlreadyUpToDate;
                launchWhatsAppImport(parts.get(0), handoff);
            } else if (parts.size() > 1 && Build.VERSION.SDK_INT >= 33 && !resuming
                    && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    && !getPreferences(MODE_PRIVATE).getBoolean("askedProgress", false)) {
                getPreferences(MODE_PRIVATE).edit().putBoolean("askedProgress", true).apply();
                permissionHandoff = handoff;
                notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS);
            } else showWhatsAppParts(handoff, resuming, null);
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
                if (returningFromWhatsApp && refreshOpenPackWhatsAppStatus != null) {
                    refreshOpenPackWhatsAppStatus.run();
                }
                boolean wasAlreadyComplete = pendingWhatsAppWasAlreadyComplete;
                if (returningFromWhatsApp) pendingWhatsAppWasAlreadyComplete = false;
                boolean celebrateCompletion = returningFromWhatsApp && !wasAlreadyComplete
                        && returnState == WhatsAppInstallStatus.ReturnState.COMPLETE;
                if (returningFromWhatsApp && returnState == WhatsAppInstallStatus.ReturnState.COMPLETE) {
                    whatsAppResume.clear(handoff.source(), client);
                    ImportNotification.clear(this, handoff.source());
                    renderLibrary();
                }
                if (returningFromWhatsApp && parts.size() == 1
                        && (openWhatsAppDialog == null || !openWhatsAppDialog.isShowing())) {
                    showStatus(null, false);
                    if (celebrateCompletion && celebrateOpenPackDetail != null) {
                        celebrateOpenPackDetail.run();
                    }
                    return;
                }
                boolean reviewUpdate = returnState == WhatsAppInstallStatus.ReturnState.REVIEW_UPDATE;
                boolean canFinishReview = reviewUpdate
                        && parts.stream().allMatch(part -> part.status() == WhatsAppInstallStatus.ADDED);
                if (returningFromWhatsApp && !celebrateCompletion && client.equals(whatsAppResume.clientFor(handoff.source()))) {
                    ImportNotification.update(this, latest, parts, clientName);
                }
                boolean installed = whatsAppImportIntent(latest.packs().get(0)).setPackage(client)
                        .resolveActivity(getPackageManager()) != null;
                showStatus(null, false);
                boolean reusing = openWhatsAppDialog != null && openWhatsAppDialog.isShowing()
                        && openWhatsAppRoot != null && openWhatsAppPage != null;
                FrameLayout dialogRoot;
                AlertDialog dialog;
                LinearLayout page;
                if (reusing) {
                    dialogRoot = openWhatsAppRoot;
                    dialog = openWhatsAppDialog;
                    page = openWhatsAppPage;
                    page.removeAllViews();
                } else {
                    dialogRoot = new FrameLayout(this);
                    ScrollView scroll = new ScrollView(this);
                    dialogRoot.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
                    dialog = screen(clientName, dialogRoot);
                    page = column();
                    page.setPadding(dp(20), dp(12), dp(20), dp(32));
                    scroll.addView(page);
                    openWhatsAppDialog = dialog;
                    openWhatsAppRoot = dialogRoot;
                    openWhatsAppPage = page;
                }
                int ink = color(com.google.android.material.R.attr.colorOnSurface, Color.BLACK);
                page.addView(styledText(latest.title(), 26, ink, true));
                if (notice != null) addFull(page, styledText(notice, 14, ink, false), 8);
                if (reviewUpdate) addFull(page, styledText("Pack updated during import. Review the parts again.", 15, ink, true), 12);
                int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY);
                if (!installed) addFull(page, styledText("Install or update WhatsApp or WhatsApp Business to add these parts.", 15, muted, false), 8);
                var panel = column();
                panel.setPadding(dp(18), dp(20), dp(18), dp(20));
                panel.setBackground(roundedRect(color(com.google.android.material.R.attr.colorSurfaceContainerLowest, Color.WHITE), 26, 0));
                addFull(page, panel, 18);
                addFull(panel, styledText(progress, 16, ink, true), 0);
                int totalStickers = parts.stream().mapToInt(WhatsAppInstallStatus.Part::stickerCount).sum();
                int addedStickers = parts.stream().filter(part -> part.status() == WhatsAppInstallStatus.ADDED)
                        .mapToInt(WhatsAppInstallStatus.Part::stickerCount).sum();
                int scaledMax = Math.max(1, totalStickers * 100);
                int scaledFrom = reusing ? Math.min(scaledMax, lastWhatsAppProgress * 100) : 0;
                int scaledTo = addedStickers * 100;
                lastWhatsAppProgress = addedStickers;
                var bar = new com.google.android.material.progressindicator.LinearProgressIndicator(this);
                bar.setMax(scaledMax);
                bar.setProgress(scaledFrom);
                bar.setTrackThickness(dp(8));
                bar.setTrackCornerRadius(dp(4));
                bar.setIndicatorColor(getColor(R.color.whatsapp_action));
                bar.setTrackColor(getColor(R.color.pack_mint));
                addFull(panel, bar, 12);
                if (scaledTo != scaledFrom) {
                    var progressAnim = android.animation.ObjectAnimator.ofInt(bar, "progress", scaledFrom, scaledTo);
                    progressAnim.setDuration(460);
                    progressAnim.setInterpolator(new androidx.interpolator.view.animation.FastOutSlowInInterpolator());
                    if (celebrateCompletion) {
                        progressAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                            @Override public void onAnimationEnd(android.animation.Animator animation) {
                                if (bar.isAttachedToWindow()) celebrateBar(dialogRoot, bar);
                            }
                        });
                    }
                    bar.post(progressAnim::start);
                } else {
                    bar.setProgress(scaledTo);
                    if (celebrateCompletion) {
                        dialogRoot.post(() -> celebrateBar(dialogRoot, bar));
                    }
                }
                boolean allAddedBeforeClick = parts.stream().allMatch(part -> part.status() == WhatsAppInstallStatus.ADDED);
                int first = 1;
                for (int i = 0; i < parts.size(); i++) {
                    int index = i;
                    Runnable open = () -> {
                        pendingWhatsAppWasAlreadyComplete = allAddedBeforeClick;
                        launchWhatsAppImport(parts.get(index).pack(), handoff);
                        if (checkingWhatsAppParts) ImportNotification.update(this, latest, parts, clientName);
                    };
                    var part = parts.get(i);
                    int last = first + part.stickerCount() - 1;
                    addFull(panel, new com.google.android.material.divider.MaterialDivider(this), 18);
                    var line = row();
                    var icon = artwork(R.drawable.party_panda, 14);
                    icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    icon.setBackground(roundedRect(packTint(i), 14, 0));
                    loadStickerPreview(icon, store.asset(latest.name(), part.pack().stickers().get(0).file()), () -> !isDestroyed());
                    line.addView(icon, new LinearLayout.LayoutParams(dp(54), dp(54)));
                    var description = column();
                    description.addView(styledText("Part " + (i + 1), 18, ink, true));
                    addFull(description, styledText("Stickers " + first + "–" + last, 14, muted, false), 2);
                    addWeighted(line, description, 14);
                    addFull(panel, line, 16);
                    first = last + 1;
                    boolean added = part.status() == WhatsAppInstallStatus.ADDED;
                    if (added && !reviewUpdate) {
                        line.addView(styledText("Added", 14, getColor(R.color.whatsapp_action), true));
                        if (installed) {
                            var chevron = new ImageView(this);
                            chevron.setImageResource(R.drawable.ic_next);
                            chevron.setColorFilter(muted);
                            chevron.setAlpha(.6f);
                            var chevronLp = new LinearLayout.LayoutParams(dp(16), dp(16));
                            chevronLp.setMarginStart(dp(6));
                            line.addView(chevron, chevronLp);
                            line.setPadding(dp(4), dp(6), dp(4), dp(6));
                            TypedValue ripple = new TypedValue();
                            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)) {
                                line.setBackgroundResource(ripple.resourceId);
                            }
                            line.setFocusable(true);
                            line.setContentDescription("Part " + (i + 1) + ", added, open in " + clientName);
                            line.setOnClickListener(v -> open.run());
                        }
                    } else if (installed) {
                        var button = filledButton((added ? "Review in " : "Add to ") + clientName, open);
                        button.setBackgroundTintList(ColorStateList.valueOf(getColor(R.color.whatsapp_action)));
                        button.setTextColor(getColor(R.color.whatsapp_on_action));
                        button.setIconTint(ColorStateList.valueOf(getColor(R.color.whatsapp_on_action)));
                        button.setIconResource(added ? R.drawable.ic_sync : R.drawable.ic_add);
                        button.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
                        button.setMinHeight(dp(48));
                        button.setCornerRadius(dp(16));
                        addFull(panel, button, 12);
                    }
                }
                if (parts.size() > 1) addFull(page, styledText(
                        "WhatsApp allows up to 30 stickers per pack. Add each part separately to keep the full collection.", 14, muted, false), 16);
                if (canFinishReview) {
                    addFull(page, filledButton("Finish review", () -> {
                        dialog.dismiss();
                        PackStore.Source reviewed = store.find(handoff.source());
                        if (reviewed == null || !reviewed.packs().equals(latest.packs())) {
                            showWhatsAppParts(handoff, false, "Pack updated. Choose a part again.");
                            return;
                        }
                        whatsAppResume.clear(handoff.source(), client);
                        ImportNotification.clear(this, handoff.source());
                        renderLibrary();
                    }), 16);
                }
                if (!reusing) {
                    AlertDialog finalDialog = dialog;
                    showDialog(dialog, () -> {
                        if (openWhatsAppDialog == finalDialog) {
                            openWhatsAppDialog = null;
                            openWhatsAppRoot = null;
                            openWhatsAppPage = null;
                            lastWhatsAppProgress = 0;
                        }
                        if (refreshOpenPackWhatsAppStatus != null) refreshOpenPackWhatsAppStatus.run();
                    });
                }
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
            runOnUiThread(() -> openImportedPack(saved.name()));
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
                            ImportNotification.clear(this, source.name());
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
            runOnUiThread(() -> openImportedPack(name));
            return "Pack is ready.";
        });
    }

    private boolean refreshAfterBot;
    private boolean returningFromBot;

    private void syncBotPacks() {
        if (busy || syncingBotPacks || isDestroyed() || isFinishing()) return;
        SyncEngine.Session session = SyncEngine.session(this);
        if (session == null) return;
        syncingBotPacks = true;
        if (refreshAfterBot) setBusy(true, "Checking Telegram…");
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
                                runOnUiThread(() -> {
                                    ImageView target = pendingCoverViews.get(key);
                                    if (target != null && target.isAttachedToWindow()) {
                                        target.setImageBitmap(bitmap);
                                    }
                                });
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
                    int failed = missing.size() - finalImported;
                    if (failed > 0) {
                        showStatus(failed + (failed == 1 ? " pack couldn’t be downloaded." : " packs couldn’t be downloaded.")
                                + " Use Sync all to retry.", true);
                    } else if (finalImported > 0) {
                        showStatus("Synced " + finalImported + " new "
                                + (finalImported == 1 ? "pack" : "packs") + " from Telegram bot.", false);
                    }
                    renderLibrary();
                });
            } finally {
                runOnUiThread(() -> {
                    syncingBotPacks = false;
                    if (refreshAfterBot) {
                        refreshAfterBot = false;
                        if (!isDestroyed() && !isFinishing()) {
                            setBusy(false, null);
                            refreshTracked();
                        }
                    }
                    drainPendingImports();
                });
            }
        });
    }

    private void syncOne(PackStore.Source source) {
        syncOne(source, false);
    }

    private void syncOne(PackStore.Source source, boolean recreate) {
        if (busy || source.isFile()) return;
        SyncEngine.Session session = SyncEngine.session(this);
        if (session == null) {
            showTelegramSettings(() -> syncOne(source, recreate));
            return;
        }
        syncingNames.add(source.name());
        runWork((recreate ? "Recreating " : "Checking ") + source.title() + "…", () -> {
            var result = SyncEngine.sync(this, source, session, () -> false, recreate);
            if (recreate && result != null) {
                PREVIEWS.evictAll();
                return "Sticker pack recreated.";
            }
            if (result == null) throw new IOException("This pack is no longer in your library.");
            return result.updated() ? "Updated " + result.title() + "." : result.title() + " is up to date.";
        });
    }

    private void syncAll() {
        if (busy || syncingBotPacks) return;
        SyncEngine.Session session = SyncEngine.session(this);
        if (session == null) {
            showTelegramSettings(this::syncAll);
            return;
        }
        refreshAfterBot = true;
        syncBotPacks();
    }

    private void refreshTracked() {
        var session = SyncEngine.session(this);
        if (session == null) return;
        var sources = store.tracked();
        if (sources.isEmpty()) return;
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
        String bundledServer = SyncEngine.bundledServerUrl();
        int muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant, Color.rgb(67, 81, 75));

        LinearLayout form = column();
        form.setPadding(dp(24), dp(10), dp(24), dp(4));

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
                getPreferences(MODE_PRIVATE).edit().putString("bot", challenge.botUsername()).apply();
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
                getPreferences(MODE_PRIVATE).edit().putBoolean("introduced", true).apply();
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
            openWhatsAppImporter(pack, handoff, true, null);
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
            ImportNotification.clear(this, handoff.source());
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
                runOnUiThread(() -> openImportedPack(saved.name()));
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
                        runOnUiThread(() -> openImportedPack(saved.name()));
                        return "Imported \"" + saved.title() + "\".";
                    }
                    isZip = firstByte == 'P' && input.read() == 'K';
                }
            }
            String source = preferredProvider;
            if (isZip) {
                try {
                    PackStore.Source saved = PackFile.importWastickers(this, snapshot, !explicitWhatsApp);
                    runOnUiThread(() -> openImportedPack(saved.name()));
                    return "Imported \"" + saved.title() + "\" from WhatsApp.";
                } catch (PackFile.CreatorSelectionRequired selection) {
                    awaitingDecision = true;
                    throw new FileImportDecision(displayName, snapshot, size, "whatsapp", selection.choices(), id -> {
                        var saved = PackFile.importWastickers(this, snapshot, true, id);
                        runOnUiThread(() -> openImportedPack(saved.name()));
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
                runOnUiThread(() -> openImportedPack(saved.name()));
                return "Imported \"" + saved.title() + "\".";
            } catch (ServerClient.ArchiveSelectionRequired selection) {
                awaitingChoice = true;
                throw new FileImportDecision(upload.filename, upload.snapshot, upload.size, upload.source, selection.choices(), id -> {
                    var saved = PackFile.importDownloadedPack(this, upload.source, null, output ->
                            client.finishArchiveForMobile(upload.filename, upload.snapshot, "", upload.source, selection, id, output));
                    runOnUiThread(() -> openImportedPack(saved.name()));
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
            if (handoff != null) ImportNotification.clear(this, handoff.source());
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
        if (ImportNotification.RESUME.equals(action) && intent.getData() != null) {
            String name = intent.getData().getLastPathSegment();
            if (name != null && whatsAppResume.clientFor(name) != null && pendingWhatsAppHandoff == null) {
                if (packDetail != null) packDetail.dismiss();
                requestImport(() -> resumeWhatsAppImport(name));
            }
            return;
        }
        String type = intent.getType();
        if (Intent.ACTION_VIEW.equals(action)) {
            Uri uri = intent.getData();
            if (uri != null && "stickerfiesta".equals(uri.getScheme()) && "pack".equals(uri.getHost())) {
                String name = uri.getLastPathSegment();
                try {
                    if (uri.getPathSegments().size() != 1 || !TelegramClient.packName(name).equals(name)) return;
                    requestImport(() -> {
                        for (var item : libraryState.items()) {
                            if (!item.isPending() && name.equalsIgnoreCase(item.ready().source().name())) {
                                showPackDetail(item.ready());
                                return;
                            }
                        }
                        showTrackTelegramDialog(name);
                    });
                } catch (IllegalArgumentException invalid) {
                    showStatus("Invalid Telegram pack link.", true);
                }
                return;
            }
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
        if (item != null || outcome != ImportBatch.Outcome.IMPORTED) importedName = null;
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
