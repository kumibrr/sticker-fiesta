package dev.wussat.stickers;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class MainActivity extends Activity {
    private static final int INK = Color.rgb(21, 37, 31);
    private static final int MUTED = Color.rgb(72, 94, 83);
    private static final int GREEN = Color.rgb(19, 108, 84);
    private static final int SURFACE = Color.rgb(244, 247, 241);
    private static final int BORDER = Color.rgb(214, 227, 219);
    private static final int PALE_GREEN = Color.rgb(231, 244, 234);
    private static final int ERROR = Color.rgb(151, 52, 43);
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
    private EditText link;
    private Button track;
    private Button syncAll;
    private Button importFile;
    private LinearLayout library;
    private ProgressBar progress;
    private TextView operationStatus;
    private TextView connectionStatus;
    private boolean busy;
    private Uri pendingPackFile;
    private final ExecutorService authExecutor = Executors.newSingleThreadExecutor();
    private Future<?> authPollTask;
    private AlertDialog authWaitDialog;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        store = new PackStore(this);
        createScreen();
        if (state == null) receiveIntent(getIntent());
        SyncJob.schedule(this);
    }

    @Override protected void onDestroy() {
        cancelTelegramSignIn();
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
        getWindow().setStatusBarColor(SURFACE);
        getWindow().setNavigationBarColor(SURFACE);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(SURFACE);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var system = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(system.left, system.top, system.right, system.bottom);
            }
            return insets;
        });

        LinearLayout page = column();
        page.setPadding(dp(20), dp(12), dp(20), dp(24));
        page.setFocusableInTouchMode(true);
        scroll.addView(page);
        setContentView(scroll);

        LinearLayout header = row();
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_wussat);
        header.addView(logo, new LinearLayout.LayoutParams(dp(36), dp(36)));
        TextView wordmark = text("Sticker Fiesta", 22, INK, true);
        addWeighted(header, wordmark, 8);
        header.addView(button("Settings", false, () -> settings(null)));
        page.addView(header);

        importFile = button("Import pack file", false, this::openPackFile);
        addFull(page, importFile, 9);

        LinearLayout addCard = card();
        addCard.setBackground(shape(Color.WHITE, 20, BORDER));
        addText(addCard, "Track a Telegram pack", 22, INK, true, 0);
        addText(addCard, "Paste a sticker pack link. Sticker Fiesta keeps a copy ready for WhatsApp.",
                15, MUTED, false, 7);
        link = new EditText(this);
        link.setId(R.id.telegram_link);
        link.setTextSize(16);
        link.setTextColor(INK);
        link.setHintTextColor(MUTED);
        link.setHint("t.me/addstickers/pack_name");
        link.setSingleLine(true);
        link.setSelectAllOnFocus(false);
        link.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        link.setImeOptions(EditorInfo.IME_ACTION_DONE);
        link.setBackground(shape(SURFACE, 11, BORDER));
        link.setPadding(dp(12), dp(12), dp(12), dp(12));
        link.setOnEditorActionListener((view, action, key) -> {
            if (action == EditorInfo.IME_ACTION_DONE) {
                addSource();
                return true;
            }
            return false;
        });
        addFull(addCard, link, 14);
        track = button("Track pack", true, this::addSource);
        addFull(addCard, track, 8);
        connectionStatus = addText(addCard, "", 13, MUTED, false, 8);
        addFull(page, addCard, 7);

        LinearLayout libraryHeader = row();
        addWeighted(libraryHeader, text("Sticker packs", 22, INK, true), 0);
        syncAll = button("Sync all", false, this::syncAll);
        libraryHeader.addView(syncAll);
        addFull(page, libraryHeader, 20);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setIndeterminateTintList(ColorStateList.valueOf(GREEN));
        progress.setVisibility(View.GONE);
        addFull(page, progress, 0);
        operationStatus = addText(page, "", 14, MUTED, false, 3);
        operationStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        operationStatus.setVisibility(View.GONE);
        library = column();
        addFull(page, library, 0);
        page.requestFocus();
    }

    private void renderLibrary() {
        var sources = store.list();
        SyncEngine.Session session = SyncEngine.session(this);
        boolean connected = session != null;
        connectionStatus.setText(connected
                ? "Signed in as " + session.displayName()
                : "Sign in with Telegram in Settings to track packs.");
        connectionStatus.setTextColor(connected ? GREEN : MUTED);
        track.setEnabled(!busy);
        importFile.setEnabled(!busy);
        syncAll.setEnabled(!busy && connected && sources.stream().anyMatch(source -> !source.isFile()));
        library.removeAllViews();
        if (sources.isEmpty()) {
            LinearLayout empty = card();
            addText(empty, "Import a pack file or track a Telegram pack.", 15, MUTED, false, 0);
            addFull(library, empty, 8);
            return;
        }

        for (PackStore.Source source : sources) {
            LinearLayout container = card();
            LinearLayout titleLine = row();
            TextView heading = text(source.title(), 19, INK, true);
            addWeighted(titleLine, heading, 0);
            Button actions = button("⋯", false, () -> sourceActions(source));
            actions.setContentDescription("Options for " + source.title());
            actions.setEnabled(!busy);
            titleLine.addView(actions);
            container.addView(titleLine);
            String description = source.isFile() ? "Imported from file" : "@" + source.name();
            if (source.checkedAt() != 0) {
                description += (source.isFile() ? " · " : " · Checked ") + DateUtils.getRelativeTimeSpanString(
                        source.checkedAt(), System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS);
            }
            addText(container, description, 13, MUTED, false, 0);
            if (!source.error().isEmpty()) {
                addText(container, source.error(), 14, ERROR, false, 8);
            }
            if (source.retiredParts() > 0) {
                addText(container, "Some older parts were replaced. Remove them in WhatsApp if they’re still listed.",
                        14, MUTED, false, 8);
            }
            if (source.packs().isEmpty() && source.error().isEmpty()) {
                addText(container, "Waiting for the first sync.", 14, MUTED, false, 7);
            }
            for (PackStore.Pack pack : source.packs()) {
                renderPack(container, source, pack);
            }
            addFull(library, container, 9);
        }
    }

    private void renderPack(LinearLayout container, PackStore.Source source, PackStore.Pack pack) {
        LinearLayout part = column();
        part.setPadding(dp(12), dp(10), dp(12), dp(8));
        part.setBackground(shape(PALE_GREEN, 13, Color.TRANSPARENT));

        LinearLayout details = row();
        ImageView tray = new ImageView(this);
        tray.setScaleType(ImageView.ScaleType.FIT_CENTER);
        tray.setImageURI(Uri.fromFile(store.asset(source.name(), pack.tray())));
        tray.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        details.addView(tray, new LinearLayout.LayoutParams(dp(42), dp(42)));

        LinearLayout labels = column();
        if (source.packs().size() > 1) {
            addText(labels, pack.title(), 15, INK, true, 0);
        }
        addText(labels, pack.stickers().size() + " stickers · " + (pack.animated() ? "Animated" : "Static"),
                14, MUTED, false, 0);
        addWeighted(details, labels, 10);
        part.addView(details);
        Button add = button("Add to WhatsApp", false, () -> importPack(pack));
        add.setContentDescription("Add " + pack.title() + " to WhatsApp");
        addFull(part, add, 3);
        addFull(container, part, 10);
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
                link.setText(shared);
            }
        }
    }

    private void addSource() {
        if (busy) return;
        String name;
        try {
            name = TelegramClient.packName(link.getText().toString());
        } catch (IllegalArgumentException error) {
            link.setError(error.getMessage());
            return;
        }

        if (SyncEngine.session(this) == null) {
            settings(this::addSource);
            return;
        }
        link.setText("");
        link.clearFocus();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(link.getWindowToken(), 0);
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
        new AlertDialog.Builder(this).setTitle(source.title()).setItems(options, (dialog, which) -> {
            if (which == 0) {
                if (SyncEngine.session(this) == null) {
                    settings(() -> syncOne(source.name()));
                } else {
                    syncOne(source.name());
                }
            } else {
                confirmRemove(source);
            }
        }).show();
    }

    private void confirmRemove(PackStore.Source source) {
        String message = "You can remove any copies separately in WhatsApp.";
        if (!source.isFile()) message = "Sticker Fiesta will stop checking this pack. " + message;
        new AlertDialog.Builder(this).setTitle("Remove this pack?")
                .setMessage(message).setNegativeButton("Cancel", null)
                .setPositiveButton("Remove", (confirm, action) -> startOperation("Removing pack…", () -> {
                    store.remove(source.name());
                    SyncEngine.notifyProvider(getApplicationContext(), Collections.emptyList(), source.packs());
                    SyncJob.schedule(getApplicationContext());
                    return "Pack removed from Sticker Fiesta.";
                })).show();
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
        LinearLayout form = column();
        form.setPadding(dp(24), dp(8), dp(24), 0);

        if (current != null) {
            addText(form, "Connected as " + current.displayName(), 16, GREEN, true, 0);
            if (bundledServer.isEmpty()) {
                addText(form, current.serverUrl(), 13, MUTED, false, 4);
            }
            addText(form, "Background checks run about every 6 hours when Android allows them.",
                    14, MUTED, false, 8);
            new AlertDialog.Builder(this)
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

        addText(form, "Sign in through the Sticker Fiesta Telegram bot to sync sticker sets. Tap Connect with Telegram, then tap Start in Telegram.",
                15, MUTED, false, 0);
        EditText serverField = null;
        if (bundledServer.isEmpty()) {
            serverField = new EditText(this);
            serverField.setSingleLine(true);
            serverField.setHint("https://stickers.example.com");
            serverField.setText(SyncEngine.lastServerUrl(this));
            serverField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            addFull(form, serverField, 10);
        }

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Telegram sign-in")
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Connect with Telegram", null)
                .create();
        dialog.show();

        EditText finalServerField = serverField;
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String rawUrl = bundledServer.isEmpty() && finalServerField != null
                    ? finalServerField.getText().toString().trim()
                    : bundledServer;
            String normalizedUrl;
            try {
                normalizedUrl = ServerClient.normalizeServerUrl(rawUrl);
            } catch (IllegalArgumentException invalid) {
                if (finalServerField != null) {
                    finalServerField.setError(invalid.getMessage());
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
        LinearLayout content = column();
        content.setPadding(dp(24), dp(12), dp(24), 0);
        addText(content, "Waiting for confirmation in @" + challenge.botUsername() + "…", 15, INK, true, 0);
        addText(content, "Tap Start in Telegram, then return to Sticker Fiesta.", 14, MUTED, false, 6);
        authWaitDialog = new AlertDialog.Builder(this)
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
            new AlertDialog.Builder(this).setTitle("WhatsApp is unavailable")
                    .setMessage("Install or update WhatsApp or WhatsApp Business on this phone, then try again.")
                    .setPositiveButton("OK", null).show();
        } else if (supported.size() == 1) {
            launchImport(intent, supported.get(0));
        } else {
            new AlertDialog.Builder(this).setTitle("Add sticker pack to")
                    .setItems(new String[]{"WhatsApp", "WhatsApp Business"},
                            (dialog, which) -> launchImport(intent, supported.get(which))).show();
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
            return "Pack imported. Choose Add to WhatsApp to continue.";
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
            new AlertDialog.Builder(this).setTitle("WhatsApp could not add this pack")
                    .setMessage(message == null ? "Open WhatsApp and check your sticker packs." : message)
                    .setPositiveButton("OK", null).show();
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
        operationStatus.setVisibility(View.VISIBLE);
        operationStatus.setTextColor(error ? ERROR : MUTED);
        operationStatus.setText(label);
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

    private LinearLayout card() {
        LinearLayout layout = column();
        layout.setPadding(dp(15), dp(12), dp(15), dp(12));
        layout.setBackground(shape(Color.WHITE, 17, BORDER));
        return layout;
    }

    private TextView text(String value, int size, int color, boolean emphasized) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (emphasized) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private TextView addText(LinearLayout parent, String value, int size, int color,
                             boolean emphasized, int top) {
        TextView view = text(value, size, color, emphasized);
        addFull(parent, view, top);
        return view;
    }

    private Button button(String label, boolean primary, Runnable action) {
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTextColor(new ColorStateList(new int[][]{
                new int[]{-android.R.attr.state_enabled}, new int[]{}
        }, new int[]{MUTED, primary ? Color.WHITE : GREEN}));
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setMinimumWidth(0);
        button.setMinWidth(0);
        button.setPadding(dp(11), dp(4), dp(11), dp(4));
        GradientDrawable surface = shape(primary ? GREEN : Color.TRANSPARENT, 11, Color.TRANSPARENT);
        GradientDrawable mask = shape(Color.WHITE, 11, Color.TRANSPARENT);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x230C503A), surface, mask));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private GradientDrawable shape(int fill, int radius, int outline) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        if (outline != Color.TRANSPARENT) background.setStroke(dp(1), outline);
        return background;
    }

    private void addWeighted(LinearLayout parent, View view, int start) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1f);
        params.setMarginStart(dp(start));
        parent.addView(view, params);
    }

    private void addFull(LinearLayout parent, View view, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
