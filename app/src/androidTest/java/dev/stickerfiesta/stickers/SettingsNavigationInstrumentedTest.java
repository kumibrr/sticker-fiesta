package dev.stickerfiesta.stickers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;

import androidx.appcompat.app.AlertDialog;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(AndroidJUnit4.class)
public class SettingsNavigationInstrumentedTest {
    @Test public void opensServerSettingsFromTheLibrary() {
        boolean usesCustomServer = SyncEngine.bundledServerUrl().isEmpty();
        try (var scenario = ActivityScenario.launch(MainActivity.class)) {
            scenario.onActivity(activity -> {
                var settings = openSettings(activity);
                var options = settings.getListView();
                assertEquals("Telegram account", options.getAdapter().getItem(0));
                if (usesCustomServer) {
                    assertEquals("Sticker Fiesta server", options.getAdapter().getItem(1));
                    assertTrue(options.performItemClick(null, 1, options.getItemIdAtPosition(1)));
                } else {
                    assertEquals(2, options.getCount());
                }
            });
            if (usesCustomServer) {
                scenario.onActivity(activity -> assertEquals("Save",
                        onlyDialog(activity).getButton(AlertDialog.BUTTON_POSITIVE).getText().toString()));
            }
        }
    }

    @Test public void opensTheBundledPrivacyPolicyFromSettings() {
        try (var scenario = ActivityScenario.launch(MainActivity.class)) {
            scenario.onActivity(activity -> {
                var options = openSettings(activity).getListView();
                int last = options.getCount() - 1;
                assertEquals("Privacy policy", options.getAdapter().getItem(last));
                assertTrue(options.performItemClick(null, last, options.getItemIdAtPosition(last)));
            });
            var title = new AtomicReference<String>();
            long deadline = SystemClock.elapsedRealtime() + 20_000;
            do {
                scenario.onActivity(activity -> {
                    var web = findWebView(onlyDialog(activity).getWindow().getDecorView());
                    assertNotNull(web);
                    assertFalse(web.getSettings().getJavaScriptEnabled());
                    assertTrue(web.getSettings().getBlockNetworkLoads());
                    title.set(web.getTitle());
                });
                if ("Sticker Fiesta Privacy Policy".equals(title.get())) break;
                SystemClock.sleep(100);
            } while (SystemClock.elapsedRealtime() < deadline);
            assertEquals("Sticker Fiesta Privacy Policy", title.get());
        }
    }

    private static WebView findWebView(View root) {
        if (root instanceof WebView web) return web;
        if (root instanceof ViewGroup parent) {
            for (int index = 0; index < parent.getChildCount(); index++) {
                WebView web = findWebView(parent.getChildAt(index));
                if (web != null) return web;
            }
        }
        return null;
    }

    @Test public void reachesAccountDeletionConfirmationThroughSettings() throws Exception {
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var previousSession = SyncEngine.session(context);
        var previousServer = SyncEngine.lastServerUrl(context);
        var fixture = new SyncEngine.Session("https://example.test", "device-test-session", "Test User");
        SyncEngine.saveSession(context, fixture);
        try (var scenario = ActivityScenario.launch(MainActivity.class)) {
            scenario.onActivity(activity -> {
                var options = openSettings(activity).getListView();
                assertTrue(options.performItemClick(null, 0, options.getItemIdAtPosition(0)));
            });
            scenario.onActivity(activity -> {
                var account = onlyDialog(activity);
                var delete = account.getButton(AlertDialog.BUTTON_NEUTRAL);
                assertEquals("Delete account", delete.getText().toString());
                assertTrue(delete.performClick());
            });
            scenario.onActivity(activity -> {
                var confirmation = onlyDialog(activity);
                assertEquals("Delete account", confirmation.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
                assertTrue(confirmation.getButton(AlertDialog.BUTTON_NEGATIVE).performClick());
            });
            assertEquals(fixture, SyncEngine.session(context));
        } finally {
            if (previousSession == null) SyncEngine.saveServerUrl(context, previousServer);
            SyncEngine.saveSession(context, previousSession);
        }
    }

    private static AlertDialog openSettings(MainActivity activity) {
        var buttons = new ArrayList<View>();
        activity.findViewById(android.R.id.content)
                .findViewsWithText(buttons, "Settings", View.FIND_VIEWS_WITH_TEXT);
        assertEquals(1, buttons.size());
        assertTrue(buttons.get(0).performClick());
        return onlyDialog(activity);
    }

    private static AlertDialog onlyDialog(MainActivity activity) {
        try {
            var field = MainActivity.class.getDeclaredField("dialogs");
            field.setAccessible(true);
            var dialogs = (Set<?>) field.get(activity);
            assertEquals(1, dialogs.size());
            return (AlertDialog) dialogs.iterator().next();
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }
}
