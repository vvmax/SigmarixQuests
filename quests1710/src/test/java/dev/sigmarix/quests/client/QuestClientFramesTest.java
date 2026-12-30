package dev.sigmarix.quests.client;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.sigmarix.quests.*;
import java.util.Arrays;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import static org.junit.Assert.*;

public class QuestClientFramesTest {
    private static final UUID VIEWER = new UUID(12, 34);

    private static QuestNetwork.Snapshot state(int count, String session) {
        QuestNetwork.Snapshot value = new QuestNetwork.Snapshot();
        value.session = session;
        value.revision = 92L;
        value.autoPin = true;
        value.teamId = "alpha";
        value.teamModerator = true;
        value.teamMembers.add("one");
        value.teamInvites.add("two");
        value.canEdit = true;
        value.book = new QuestCore.Book();
        value.book.title = "Книга " + session;
        for (int i = 0; i < count; i++) {
            QuestCore.Quest quest = new QuestCore.Quest();
            quest.id = "id" + i;
            quest.title = "Задание " + i;
            QuestCore.Task task = new QuestCore.Task();
            task.id = "check";
            task.type = "check";
            quest.tasks.add(task);
            QuestCore.Reward reward = new QuestCore.Reward();
            reward.id = "prize";
            reward.type = "xp";
            quest.rewards.add(reward);
            value.book.quests.add(quest);
            value.counters.put(quest.id + ":check", (long)i);
            value.taskStates.put(quest.id + ":check", false);
            value.rewardStates.put(quest.id + ":prize", false);
            value.states.put(quest.id, "available");
        }
        value.pinned.add("id0");
        return value;
    }

    private static JsonObject document(String text) {
        return new JsonParser().parse(text).getAsJsonObject();
    }

    @Test public void fullDeltasSaveAndFreshConnectionKeepTheOriginalState() {
        QuestClientFrames.prepare();
        QuestNetwork.Snapshot data = state(800, "first");
        QuestSnapshotSync.Server server = new QuestSnapshotSync.Server();
        QuestSnapshotSync.Client reference = new QuestSnapshotSync.Client();
        QuestSnapshotSync.Client client = new QuestSnapshotSync.Client();
        String full = server.next(VIEWER, data);
        data.counters.put("id0:check", Long.MAX_VALUE);
        data.states.put("id0", "complete");
        data.taskStates.put("id0:check", true);
        String progress = server.next(VIEWER, data);
        data.states.put("id0", "claimed");
        data.rewardStates.put("id0:prize", true);
        data.teamModerator = false;
        data.teamMembers.add("two");
        data.teamInvites.clear();
        data.pinned.clear();
        String claimed = server.next(VIEWER, data);
        data.book.quests.get(793).title = "Изменение";
        data.revision++;
        String edit = server.next(VIEWER, data);
        server.forget(VIEWER);
        QuestNetwork.Snapshot next = state(800, "second");
        next.canEdit = false;
        next.book.quests.get(0).title = "Hidden";
        QuestCore.Book previous = null;
        int n = 0;
        for (String wire : Arrays.asList(full, progress, claimed, edit, server.next(VIEWER, next))) {
            if (n == 4) {
                client.clear();
                reference.clear();
            }
            QuestNetwork.Snapshot expected = reference.receive(QuestService.JSON.fromJson(
                document(wire), QuestSnapshotSync.Frame.class));
            JsonObject input = document(wire);
            JsonElement value = input.get("full");
            QuestSnapshotSync.Frame frame = QuestClientFrames.read(input);
            if (value != null && !value.isJsonNull()) assertSame(value, frame.full);
            QuestNetwork.Snapshot received = client.receive(frame);
            assertEquals(reference.sequence(), client.sequence());
            assertEquals(QuestJson.WIRE.toJson(expected), QuestJson.WIRE.toJson(received));
            if (n == 1 || n == 2) assertSame(previous, received.book);
            else assertNotSame(previous, received.book);
            if (n == 2) {
                assertTrue(received.rewardStates.get("id0:prize"));
                assertEquals(Long.MAX_VALUE, (long)received.counters.get("id0:check"));
            }
            if (n == 3) {
                QuestNetwork.Action save = new QuestNetwork.Action();
                save.action = "save";
                save.revision = received.revision;
                save.book = QuestCopies.copy(received.book);
                save.book.quests.get(421).title = "Editor";
                assertEquals(QuestJson.WIRE.toJson(reference.save(save)), QuestJson.WIRE.toJson(client.save(save)));
            }
            if (n == 4) {
                assertFalse(received.canEdit);
                assertEquals("Hidden", received.book.quests.get(0).title);
            }
            previous = received.book;
            n++;
        }
    }

    @Test public void badHeadersWrongBaseAndMissingBooksCannotReplaceTheBaseline() {
        QuestSnapshotSync.Server server = new QuestSnapshotSync.Server();
        QuestNetwork.Snapshot source = state(12, "one");
        String full = server.next(VIEWER, source);
        source.states.put("id0", "complete");
        String valid = server.next(VIEWER, source);
        QuestSnapshotSync.Client client = new QuestSnapshotSync.Client();
        client.receive(QuestClientFrames.read(document(full)));
        String prefix = "{\"syncFrame\":true,\"sequence\":2,";
        for (String bad : Arrays.asList(
                prefix + "\"full\":[]}", prefix + "\"full\":null}", prefix + "\"full\":{}}",
                prefix + "\"base\":12,\"delta\":{}}", prefix + "\"base\":1.1,\"delta\":{}}",
                prefix + "\"base\":9223372036854775808,\"delta\":{}}",
                prefix + "\"full\":{},\"delta\":{}}")) {
            try {
                client.receive(QuestClientFrames.read(document(bad)));
                fail(bad);
            } catch (RuntimeException rejected) {
                assertEquals(1L, client.sequence());
            }
        }
        JsonObject delta = document(valid);
        delta.add("full", com.google.gson.JsonNull.INSTANCE);
        assertEquals("complete", client.receive(QuestClientFrames.read(delta)).states.get("id0"));
        assertEquals(2L, client.sequence());
    }

    @Test public void utf8LengthIsIdenticalForLegacyStringsAndUnicode() {
        for (String value : Arrays.asList("", "plain", "Глава 4", "測試", "🌿", "abc" + (char)0xd801,
                String.valueOf((char)0xdc02), "abc" + (char)0 + "xyz")) {
            assertEquals(value.getBytes(StandardCharsets.UTF_8).length, QuestClientFrames.utf8Length(value));
        }
    }
}
