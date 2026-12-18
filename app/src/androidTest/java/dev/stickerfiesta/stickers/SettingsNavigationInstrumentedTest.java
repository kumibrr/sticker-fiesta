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
                assertNotNull(find(settings, "Telegram account"));
                assertNotNull(find(settings, "Privacy policy"));
                assertNotNull(find(settings, "Save server address"));
            });
        }
    }

    @Test public void opensTheBundledPrivacyPolicyFromSettings() {
        try (var scenario = ActivityScenario.launch(MainActivity.class)) {
            scenario.onActivity(activity -> {
                assertTrue(find(openSettings(activity), "Privacy policy").performClick());
            });
            var title = new AtomicReference<String>();
            long deadline = SystemClock.elapsedRealtime() + 20_000;
            do {
                scenario.onActivity(activity -> {
                    var web = findWebView(lastDialog(activity).getWindow().getDecorView());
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
                var delete = (android.widget.TextView) find(openSettings(activity), "Delete account");
                assertEquals("Delete account", delete.getText().toString());
                assertTrue(delete.performClick());
            });
            scenario.onActivity(activity -> {
                var confirmation = lastDialog(activity);
                assertEquals("Delete account", confirmation.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
                assertTrue(confirmation.getButton(AlertDialog.BUTTON_NEGATIVE).performClick());
            });
            assertEquals(fixture, SyncEngine.session(context));
        } finally {
            if (previousSession == null) SyncEngine.saveServerUrl(context, previousServer);
            SyncEngine.saveSession(context, previousSession);
        }
    }

    private static View find(AlertDialog dialog, String label) {
        var views = new ArrayList<View>();
        dialog.getWindow().getDecorView().findViewsWithText(views, label, View.FIND_VIEWS_WITH_TEXT);
        return views.isEmpty() ? null : views.get(0);
    }

    private static AlertDialog openSettings(MainActivity activity) {
        var buttons = new ArrayList<View>();
        activity.findViewById(android.R.id.content)
                .findViewsWithText(buttons, "Settings", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        assertEquals(1, buttons.size());
        assertTrue(buttons.get(0).performClick());
        return lastDialog(activity);
    }

    private static AlertDialog lastDialog(MainActivity activity) {
        try {
            var field = MainActivity.class.getDeclaredField("dialogs");
            field.setAccessible(true);
            var dialogs = (Set<?>) field.get(activity);
            return (AlertDialog) new ArrayList<>(dialogs).get(dialogs.size() - 1);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }
}
