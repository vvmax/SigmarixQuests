package dev.sigmarix.quests;

import java.util.*;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.oredict.OreDictionary;

/** Definition-only indexes. A book installation replaces this index as one unit. */
final class QuestIndex {
    static final class Entry {
        final QuestCore.Quest q; final QuestCore.Task t;
        Entry(QuestCore.Quest q,QuestCore.Task t){this.q=q;this.t=t;}
    }
    final Map<String,List<Entry>> events=new HashMap<>();
    final Map<Item,List<Entry>> crafts=new IdentityHashMap<>();
    final List<Entry> otherCrafts=new ArrayList<>();
    final Map<String,List<QuestCore.Quest>> dependencies=new HashMap<>(),required=new HashMap<>();
    final Map<String,List<QuestCore.Chapter>> children=new HashMap<>();
    final Map<String,QuestCore.Chapter> chapters=new LinkedHashMap<>();
    final List<QuestCore.Quest> detect=new ArrayList<>(),timed=new ArrayList<>(),periodic=new ArrayList<>();
    final Set<QuestCore.Quest> autoRewards=new HashSet<>();
    final Map<String,List<QuestCore.Quest>> byItem=new HashMap<>();
    private static <K,V> void put(Map<K,List<V>> map,K key,V value) {
        map.computeIfAbsent(key,k->new ArrayList<>()).add(value);
    }
    QuestIndex(QuestService service) {
        for(QuestCore.Chapter c:service.book.chapters){chapters.put(c.id,c);put(children,c.parent,c);}
        for(QuestCore.Quest q:service.quests.values()) {
            if(QuestCore.required(q))put(required,q.chapter,q);
            for(String dependency:q.dependencies) {
                String ref=dependency;
                if(ref.startsWith("task:"))ref=ref.substring(5).split("/",2)[0];
                else if(ref.startsWith("quest:"))ref=ref.substring(6);
                put(dependencies,ref,q);
            }
            boolean poll=false,observe=false,auto=q.autoClaim && q.rewards.isEmpty();
            for(QuestCore.Reward r:q.rewards) {
                String mode=r.auto.equals("inherit")?(q.autoClaim?"enabled":service.book.defaultAutoClaim):r.auto;
                if(!"disabled".equals(mode) && !r.type.equals("choice"))auto=true;
            }
            if(auto)autoRewards.add(q);
            if(q.autoComplete || q.autoRepeat || auto)periodic.add(q);
            for(QuestCore.Task t:q.tasks) {
                Entry e=new Entry(q,t);
                put(events,t.type,e);
                put(events,t.type+":"+t.target,e);
                if(t.type.equals("interaction")) put(events,"interact:"+QuestRayMatcher.type(t)+":"+t.target,e);
                if(t.type.equals("interaction") && QuestRayMatcher.type(t).startsWith("block_entity"))put(events,"tiles",e);
                if(t.type.equals("observation") && t.lookTicks>0)observe=true;
                if(t.sticky)poll=true;
                if(t.type.equals("item")) {
                    Set<String> targets=new LinkedHashSet<>(t.targets);
                    if(t.target!=null && !t.target.isEmpty())targets.add(t.target);
                    boolean fallback=targets.isEmpty();
                    Set<Item> items=Collections.newSetFromMap(new IdentityHashMap<Item,Boolean>());
                    for(String target:targets) {
                        put(byItem,target,q);
                        if(target.startsWith("ore:"))fallback=true;
                        else {Item item=QuestService.item(target);if(item!=null)items.add(item);}
                    }
                    if(t.craftingOnly) {
                        if(fallback)otherCrafts.add(e);
                        else for(Item item:items)put(crafts,item,e);
                    }
                }
            }
            if(observe)timed.add(q);
            if(poll)detect.add(q);
        }
    }
    List<Entry> event(String key){return events.getOrDefault(key,Collections.emptyList());}
    void ancestors(String chapter,Set<String> result) {
        for(int depth=0;depth<64 && !chapter.isEmpty() && result.add(chapter);depth++) {
            QuestCore.Chapter c=chapters.get(chapter);if(c==null)return;chapter=c.parent;
        }
    }
    Set<String> affected(QuestService service,Set<String> changed) {
        Set<String> affected=new LinkedHashSet<>(changed),chapters=new HashSet<>();
        for(String id:changed) {
            QuestCore.Quest quest=service.quests.get(id);
            if(quest==null)continue;
            ancestors(quest.chapter,chapters);
            addDependencies(id,affected);
        }
        for(String chapter:chapters)addDependencies("chapter:"+chapter,affected);
        return affected;
    }
    private void addDependencies(String ref,Set<String> result){
        for(QuestCore.Quest q:dependencies.getOrDefault(ref,Collections.emptyList()))result.add(q.id);
    }
}
