package dev.stickerfiesta.stickers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.content.Context;
import android.database.MatrixCursor;
import android.net.Uri;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class WhatsAppInstallStatusInstrumentedTest {
    @Test public void queriesTheSelectedWhatsAppAppAndPack() {
        for (String client : new String[]{"com.whatsapp", "com.whatsapp.w4b"}) {
            Uri query = WhatsAppInstallStatus.queryUri(client, "dev.stickerfiesta.stickers.preview.stickers", "file_part_2");
            assertEquals("content", query.getScheme());
            assertEquals(client + ".provider.sticker_whitelist_check", query.getAuthority());
            assertEquals("/is_whitelisted", query.getPath());
            assertEquals("dev.stickerfiesta.stickers.preview.stickers", query.getQueryParameter("authority"));
            assertEquals("file_part_2", query.getQueryParameter("identifier"));
        }
    }

    @Test public void countsOnlyExplicitProviderConfirmation() {
        assertEquals(WhatsAppInstallStatus.UNKNOWN, WhatsAppInstallStatus.fromCursor(null));
        try (MatrixCursor empty = new MatrixCursor(new String[]{"result"});
             MatrixCursor missing = new MatrixCursor(new String[]{"unexpected"})) {
            missing.addRow(new Object[]{1});
            assertEquals(WhatsAppInstallStatus.UNKNOWN, WhatsAppInstallStatus.fromCursor(empty));
            assertEquals(WhatsAppInstallStatus.UNKNOWN, WhatsAppInstallStatus.fromCursor(missing));
        }
        assertResult(1, WhatsAppInstallStatus.ADDED);
        assertResult(0, WhatsAppInstallStatus.NOT_ADDED);
        assertResult(null, WhatsAppInstallStatus.UNKNOWN);
        assertResult(2, WhatsAppInstallStatus.UNKNOWN);
    }

    @Test public void restoresOnlyTheFailedAttemptAndKeepsThePreviousWhatsAppClient() throws Exception {
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var resume = new WhatsAppResumeStore(context);
        String source = "whatsapp_resume_fixture";
        String otherSource = "whatsapp_other_fixture";
        resume.clear(source);
        resume.clear(otherSource);
        try {
            var first = resume.remember(source, "com.whatsapp", "first-revision");
            var reopened = new WhatsAppResumeStore(context);
            assertEquals("com.whatsapp", reopened.clientFor(source));
            assertEquals("first-revision", reopened.revisionFor(source, "com.whatsapp"));
            assertNull(reopened.revisionFor(source, "com.whatsapp.w4b"));
            resume.restore(first);
            assertNull(resume.clientFor(source));

            resume.remember(source, "com.whatsapp", "original-revision");
            resume.remember(otherSource, "com.whatsapp.w4b", "other-revision");
            var failedSwitch = resume.remember(source, "com.whatsapp.w4b", "failed-revision");
            resume.restore(failedSwitch);
            assertEquals("com.whatsapp", resume.clientFor(source));
            assertEquals("original-revision", resume.revisionFor(source, "com.whatsapp"));
            assertEquals("com.whatsapp.w4b", resume.clientFor(otherSource));

            var oldSwitch = resume.remember(source, "com.whatsapp.w4b", "old-switch");
            resume.remember(source, "com.whatsapp", "intermediate-revision");
            resume.remember(source, "com.whatsapp.w4b", "newest-revision");
            resume.restore(oldSwitch);
            assertEquals("com.whatsapp.w4b", resume.clientFor(source));
            assertEquals("newest-revision", resume.revisionFor(source, "com.whatsapp.w4b"));
            resume.clear(source, "com.whatsapp");
            assertEquals("com.whatsapp.w4b", resume.clientFor(source));
            resume.clear(source, "com.whatsapp.w4b");
            assertNull(resume.clientFor(source));

            var preferences = context.getSharedPreferences("whatsapp_resume", Context.MODE_PRIVATE);
            preferences.edit().putString(source, "com.whatsapp:legacy-attempt").apply();
            assertEquals("com.whatsapp", resume.clientFor(source));
            assertNull(resume.revisionFor(source, "com.whatsapp"));
        } finally {
            resume.clear(source);
            resume.clear(otherSource);
        }
    }

    private static void assertResult(Integer value, WhatsAppInstallStatus expected) {
        try (MatrixCursor cursor = new MatrixCursor(new String[]{"result"})) {
            cursor.addRow(new Object[]{value});
            assertEquals(expected, WhatsAppInstallStatus.fromCursor(cursor));
        }
    }
}
