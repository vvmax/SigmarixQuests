package dev.sigmarix.quests;

import com.google.gson.*;
import java.util.*;

/** Shared, immutable normalized definitions. Filtering copies only the affected containers. */
final class QuestBookView {
    final JsonObject editor,reader;
    private final String editorWire,readerWire;
    String serialized(JsonObject definition){return definition==editor?editorWire:definition==reader?readerWire:null;}
    private final Map<String,JsonObject> concealed=new HashMap<>();
    private final List<QuestCore.Quest> conditional=new ArrayList<>();

    QuestBookView(QuestCore.Book book) {
        editor=QuestJsonDelta.book(book);
        reader=QuestJsonDelta.shallow(editor);
        JsonObject quests=new JsonObject(),chapters=new JsonObject();
        JsonArray order=new JsonArray(),chapterOrder=new JsonArray();
        reader.add("quests",quests);reader.add("_questsOrder",order);
        reader.add("chapters",chapters);reader.add("_chaptersOrder",chapterOrder);
        JsonObject tables=new JsonObject();
        for(Map.Entry<String,JsonElement> table:editor.getAsJsonObject("lootTables").entrySet())
            tables.add(table.getKey(),redact(table.getValue().getAsJsonArray()));
        reader.add("lootTables",tables);
        reader.add("emergencyItems",redact(editor.getAsJsonArray("emergencyItems")));
        for(QuestCore.Chapter c:book.chapters) if(QuestPresentation.visibleChapter(book,c.id)) {
            JsonObject chapter=QuestJsonDelta.shallow(editor.getAsJsonObject("chapters").getAsJsonObject(c.id));
            JsonArray images=new JsonArray();
            for(JsonElement image:chapter.getAsJsonArray("images"))if(!image.getAsJsonObject().get("dev").getAsBoolean())images.add(image);
            chapter.add("images",images);chapters.add(c.id,chapter);chapterOrder.add(new JsonPrimitive(c.id));
        }
        for(QuestCore.Quest q:book.quests) if(QuestPresentation.visibleChapter(book,q.chapter)) {
            JsonObject quest=QuestJsonDelta.shallow(editor.getAsJsonObject("quests").getAsJsonObject(q.id));
            quest.add("rewards",redact(quest.getAsJsonArray("rewards")));
            quests.add(q.id,quest);order.add(new JsonPrimitive(q.id));
            if(q.hidden || q.hideTextUntilComplete)conditional.add(q);
            if(q.hideTextUntilComplete) {
                JsonObject hidden=QuestJsonDelta.shallow(quest);
                for(String name:new String[]{"description","customClick","guidePage","uri"})hidden.addProperty(name,"");
                hidden.add("pages",new JsonArray());hidden.add("richPages",new JsonArray());concealed.put(q.id,hidden);
            }
        }
        editorWire=QuestJson.WIRE.toJson(editor);
        readerWire=conditional.isEmpty()?QuestJson.WIRE.toJson(reader):null;
    }
    private static JsonArray redact(JsonArray source) {
        JsonArray result=new JsonArray();
        for(JsonElement element:source) {
            JsonObject value=QuestJsonDelta.shallow(element.getAsJsonObject());
            String type=value.get("type").getAsString();
            if("command".equals(type) || "custom".equals(type))value.addProperty("target","Server reward");
            value.add("options",redact(value.getAsJsonArray("options")));result.add(value);
        }
        return result;
    }
    JsonObject visible(boolean canEdit,QuestTeamView progress) {
        if(canEdit)return editor;
        if(conditional.isEmpty())return reader;
        JsonObject result=QuestJsonDelta.shallow(reader);
        JsonObject quests=QuestJsonDelta.shallow(reader.getAsJsonObject("quests"));
        for(QuestCore.Quest q:conditional) {
            QuestTeamView.Row row=progress.rows.get(q.id);
            if(q.hidden && !row.unlocked) quests.remove(q.id);
            else if(q.hideTextUntilComplete && !row.done)quests.add(q.id,concealed.get(q.id));
        }
        JsonArray order=new JsonArray();
        for(JsonElement key:reader.getAsJsonArray("_questsOrder"))if(quests.has(key.getAsString()))order.add(key);
        result.add("quests",quests);result.add("_questsOrder",order);return result;
    }
    boolean visibilityChanged(JsonObject previous,QuestCore.Quest q,QuestTeamView.Row row) {
        if(!q.hidden && !q.hideTextUntilComplete)return false;
        JsonElement expected=reader.getAsJsonObject("quests").get(q.id);
        if(q.hidden && !row.unlocked)expected=null;
        else if(q.hideTextUntilComplete && !row.done)expected=concealed.get(q.id);
        return previous.getAsJsonObject("quests").get(q.id)!=expected;
    }
}
