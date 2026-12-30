package dev.sigmarix.quests.client;

import com.google.common.base.Utf8;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.sigmarix.quests.QuestNetwork;
import dev.sigmarix.quests.QuestService;
import dev.sigmarix.quests.QuestSnapshotSync;
import java.nio.charset.StandardCharsets;

/** Keep the original queued, game-thread-only protocol and exact number checks. */
final class QuestClientFrames {
    private QuestClientFrames() {}

    static void prepare() {
        QuestService.JSON.getAdapter(QuestSnapshotSync.Frame.class);
        QuestService.JSON.getAdapter(QuestNetwork.Snapshot.class);
    }

    /** Consumes the freshly parsed document. Only the header and delta need binding.
     * Gson 2.2.4 would otherwise copy every node in the full normalized book.
     */
    static QuestSnapshotSync.Frame read(JsonObject document) {
        JsonElement full = document.remove("full");
        QuestSnapshotSync.Frame frame = QuestService.JSON.fromJson(document, QuestSnapshotSync.Frame.class);
        if (full != null && !full.isJsonNull()) frame.full = full.getAsJsonObject();
        return frame;
    }

    static int utf8Length(String text) {
        try {
            return Utf8.encodedLength(text);
        } catch (IllegalArgumentException malformed) {
            // The legacy Java entry point accepts strings with unpaired surrogates.
            return text.getBytes(StandardCharsets.UTF_8).length;
        }
    }
}
