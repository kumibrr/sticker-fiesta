package dev.stickerfiesta.stickers;

import android.content.Context;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

import java.io.IOException;

public final class WhatsAppCatalogImport extends ViewModel {
    static final String FETCHING_MESSAGE = "Fetching WhatsApp sticker pack…";

    record Result(String message, boolean error, String retryPackId, String name) {}

    private final MutableLiveData<Result> completion = new MutableLiveData<>();
    private boolean running;

    boolean isRunning() {
        return running;
    }

    LiveData<Result> completion() {
        return completion;
    }

    void start(Context context, String reference) {
        running = true;
        Context appContext = context.getApplicationContext();
        SyncEngine.QUEUE.execute(() -> completion.postValue(download(appContext, reference)));
    }

    void acknowledge() {
        running = false;
        completion.setValue(null);
    }

    private static Result download(Context context, String reference) {
        try {
            PackStore.Source saved = WhatsAppPackClient.importCatalogLink(context, reference);
            return new Result("Imported \"" + saved.title() + "\" from WhatsApp.", false, null, saved.name());
        } catch (WhatsAppPackClient.CatalogConnectionException interrupted) {
            return new Result(interrupted.getMessage(), true, interrupted.packId, null);
        } catch (IOException | IllegalArgumentException failure) {
            String message = failure.getMessage();
            return new Result(message == null ? "Couldn’t load the WhatsApp pack." : message, true, null, null);
        }
    }
}
