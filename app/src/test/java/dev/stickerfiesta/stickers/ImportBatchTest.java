package dev.stickerfiesta.stickers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ImportBatchTest {
    @Test public void keepsAnEarlierFailureAfterLaterFilesComplete() {
        var batch = new ImportBatch(3);
        var unreadable = batch.item(0);
        unreadable.setFilename("First.wastickers");
        unreadable.finish(ImportBatch.Outcome.FAILED, "Choose this file again to grant access.");
        batch.item(1).finish(ImportBatch.Outcome.CANCELED, "Upload canceled.");
        var result = batch.item(2).finish(ImportBatch.Outcome.IMPORTED, "Imported Third.");

        assertTrue(result.error());
        assertEquals("Imported 1 of 3 files. 1 canceled. 1 failed.\n"
                + "First.wastickers: Choose this file again to grant access.", result.text());
    }

    @Test public void repeatedCompletionDoesNotConsumeAnotherFile() {
        var batch = new ImportBatch(2);
        var first = batch.item(0);
        assertEquals("Imported First.", first.finish(ImportBatch.Outcome.IMPORTED, "Imported First.").text());
        assertEquals("Imported First.", first.finish(ImportBatch.Outcome.CANCELED, "Canceled.").text());
        assertEquals("Imported 2 of 2 files.",
                batch.item(1).finish(ImportBatch.Outcome.IMPORTED, "Imported Second.").text());
    }
}
