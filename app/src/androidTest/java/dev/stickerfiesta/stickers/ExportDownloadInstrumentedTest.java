package dev.stickerfiesta.stickers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.PatternMatcher;

import androidx.appcompat.app.AlertDialog;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.List;
import java.util.Set;

@RunWith(AndroidJUnit4.class)
public class ExportDownloadInstrumentedTest {
    private static final String BASE = "https://example.test/exports/";
    private static final ServerClient.ExportFile FIRST =
            new ServerClient.ExportFile(BASE + "part-01", "part-01.wastickers", 1, 28,
                    new ServerClient.StickerRange(1, 28));
    private static final ServerClient.ExportFile SECOND =
            new ServerClient.ExportFile(BASE + "part-02", "part-02.wastickers", 2, 3,
                    new ServerClient.StickerRange(29, 31));

    @Test public void opensTheZipDirectlyAndKeepsNumberedPartsInASeparatePicker() throws Exception {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        var zip = blockDownload(instrumentation, "/exports/all.zip");
        var second = blockDownload(instrumentation, "/exports/part-02");
        try (var scenario = ActivityScenario.launch(MainActivity.class)) {
            var complete = new ServerClient.SendResult("", BASE + "all.zip", "Tickets.zip",
                    "Tickets", 31, List.of(FIRST, SECOND), "", "Unzip the download.");
            scenario.onActivity(activity -> {
                var dialog = showResult(activity, complete);
                assertEquals("Download all (ZIP)", buttonText(dialog, AlertDialog.BUTTON_POSITIVE));
                assertEquals("Individual parts", buttonText(dialog, AlertDialog.BUTTON_NEUTRAL));
                assertTrue(dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick());
            });
            assertEquals(1, zip.getHits());
            scenario.onActivity(activity -> {
                var dialog = onlyDialog(activity);
                assertTrue(dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick());
            });
            scenario.onActivity(activity -> {
                var list = onlyDialog(activity).getListView();
                assertEquals(2, list.getCount());
                assertEquals("Part 1 · Stickers 1–28", list.getAdapter().getItem(0));
                assertEquals("Part 2 · Stickers 29–31", list.getAdapter().getItem(1));
                assertTrue(list.performItemClick(null, 1, list.getItemIdAtPosition(1)));
            });
            assertEquals(1, second.getHits());
        } finally {
            instrumentation.removeMonitor(zip);
            instrumentation.removeMonitor(second);
        }
    }

    @Test public void offersTheSurvivingPartDirectly() {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        var second = blockDownload(instrumentation, "/exports/part-02");
        try (var scenario = ActivityScenario.launch(MainActivity.class)) {
            var partial = new ServerClient.SendResult("", SECOND.url(), SECOND.name(),
                    "Tickets", 31, List.of(SECOND), "1 of 2 parts are available.", "");
            scenario.onActivity(activity -> {
                var dialog = showResult(activity, partial);
                assertEquals("Download Part 2", buttonText(dialog, AlertDialog.BUTTON_POSITIVE));
                assertTrue(dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick());
            });
            assertEquals(1, second.getHits());
        } finally {
            instrumentation.removeMonitor(second);
        }
    }

    private static Instrumentation.ActivityMonitor blockDownload(Instrumentation instrumentation, String path) {
        var filter = new IntentFilter(Intent.ACTION_VIEW);
        filter.addDataScheme("https");
        filter.addDataAuthority("example.test", null);
        filter.addDataPath(path, PatternMatcher.PATTERN_LITERAL);
        return instrumentation.addMonitor(filter, null, true);
    }

    private static String buttonText(AlertDialog dialog, int button) {
        return dialog.getButton(button).getText().toString();
    }

    private static AlertDialog showResult(MainActivity activity, ServerClient.SendResult result) {
        try {
            var method = MainActivity.class.getDeclaredMethod("showDownloadReadyDialog", ServerClient.SendResult.class);
            method.setAccessible(true);
            method.invoke(activity, result);
            return onlyDialog(activity);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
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
