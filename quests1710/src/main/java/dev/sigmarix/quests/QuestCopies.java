package dev.sigmarix.quests;

import java.util.*;

/** Drafts share immutable scalar values only. Clone first so new scalar fields survive edits. */
public final class QuestCopies {
    private QuestCopies() {}
    public static abstract class Value implements Cloneable {
        private Value duplicate() {
            try {return (Value)super.clone();}
            catch(CloneNotSupportedException impossible){throw new AssertionError(impossible);}
        }
    }
    private static <T extends Value> List<T> list(List<T> values) {
        List<T> result=new ArrayList<>(values.size());
        for(T value:values)result.add(copy(value));
        return result;
    }
    @SuppressWarnings("unchecked")
    public static <T extends Value> T copy(T source) {
        if(source==null)return null;
        Value clone=((Value)source).duplicate();
        if(clone instanceof QuestCore.Book) {
            QuestCore.Book b=(QuestCore.Book)clone;
            b.tags=new ArrayList<>(b.tags);b.noDrop=copy(b.noDrop);b.theme=copy(b.theme);
            b.styles=list(b.styles);b.emergencyItems=list(b.emergencyItems);
            b.quests=list(b.quests);b.chapters=list(b.chapters);
            b.lootSettings=new LinkedHashMap<>(b.lootSettings);
            for(Map.Entry<String,QuestCore.LootSettings> entry:b.lootSettings.entrySet())entry.setValue(copy(entry.getValue()));
            b.lootTables=new LinkedHashMap<>(b.lootTables);
            for(Map.Entry<String,List<QuestCore.Reward>> entry:b.lootTables.entrySet())entry.setValue(list(entry.getValue()));
        } else if(clone instanceof QuestCore.Quest) {
            QuestCore.Quest q=(QuestCore.Quest)clone;
            q.tags=new ArrayList<>(q.tags);q.pages=new ArrayList<>(q.pages);q.dependencies=new ArrayList<>(q.dependencies);
            q.richPages=list(q.richPages);q.tasks=list(q.tasks);q.rewards=list(q.rewards);
        } else if(clone instanceof QuestCore.Task) {
            QuestCore.Task t=(QuestCore.Task)clone;
            t.tags=new ArrayList<>(t.tags);t.targets=new ArrayList<>(t.targets);t.filter=copy(t.filter);
        } else if(clone instanceof QuestItemFilter) {
            QuestItemFilter f=(QuestItemFilter)clone;f.children=list(f.children);
        } else if(clone instanceof QuestCore.Reward) {
            QuestCore.Reward r=(QuestCore.Reward)clone;
            r.tags=new ArrayList<>(r.tags);r.attachments=list(r.attachments);r.options=list(r.options);
        } else if(clone instanceof QuestCore.Chapter) {
            QuestCore.Chapter c=(QuestCore.Chapter)clone;c.tags=new ArrayList<>(c.tags);c.images=list(c.images);
        } else if(clone instanceof QuestPresentation.MapImage) {
            QuestPresentation.MapImage image=(QuestPresentation.MapImage)clone;image.hover=new ArrayList<>(image.hover);
        } else if(clone instanceof QuestPresentation.GuidePage) {
            QuestPresentation.GuidePage page=(QuestPresentation.GuidePage)clone;page.elements=list(page.elements);
        } else if(clone instanceof QuestCore.LootSettings) {
            QuestCore.LootSettings settings=(QuestCore.LootSettings)clone;
            settings.tags=new ArrayList<>(settings.tags);settings.drops=copy(settings.drops);
        }
        return (T)clone;
    }
}
