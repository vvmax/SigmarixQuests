package dev.sigmarix.quests;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import net.minecraft.block.Block;
import net.minecraft.command.*;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.*;
import net.minecraft.nbt.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.stats.*;
import net.minecraft.util.*;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fluids.*;

/** All mutations, inventory checks and rewards run on the server thread. */
public class QuestService {
    public static final Gson JSON = QuestJson.create();
    public QuestCore.Book book = new QuestCore.Book();
    public Map<String, QuestCore.Quest> quests = Collections.emptyMap();
    public long revision;
    private final Map<UUID,Map<String,Integer>> lookTimers=new HashMap<UUID,Map<String,Integer>>();
    private final Map<UUID,Observation> observations=new HashMap<>();
    private static final class Observation {
        final Map<Double,QuestServerRay> traces=new HashMap<>();
        final Map<Double,MovingObjectPosition> hits=new HashMap<>();
        final Map<Double,net.minecraft.entity.Entity> targets=new HashMap<>();
        final Set<String> active=new HashSet<>();
        void clear(){hits.clear();targets.clear();active.clear();}
    }
    private Map<String,QuestCore.Quest> indexedQuests;
    private long indexedRevision=Long.MIN_VALUE;
    private QuestIndex index;
    private final Map<String,QuestTeamView> teams=new LinkedHashMap<String,QuestTeamView>(16,.75F,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,QuestTeamView> entry){return size()>32;}
    };
    QuestIndex index() {
        if(indexedQuests!=quests || indexedRevision!=revision) {
            index=new QuestIndex(this); teams.clear();inventory.clear(); lookTimers.clear();observations.clear();
            indexedQuests=quests;indexedRevision=revision;
        }
        return index;
    }
    QuestTeamView teamView(UUID id) {
        QuestIndex current=index();
        String key=progress().group(id);
        QuestTeamView view=teams.computeIfAbsent(key,k->new QuestTeamView(this,current,k));
        view.refresh(id);return view;
    }
    public List<QuestCore.Quest> periodicQuests() {return Collections.unmodifiableList(index().periodic);}
    private final Map<UUID,QuestInventory> inventory=new LinkedHashMap<UUID,QuestInventory>(16,.75F,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<UUID,QuestInventory> entry){return size()>128;}
    };
    private File config;
    private QuestBookFiles.Loaded fileLayout;
    private QuestBookView preparedView;
    private long preparedRevision=-1;
    QuestBookView definitions() {
        if(preparedView==null || preparedRevision!=revision) {
            preparedView=new QuestBookView(book);preparedRevision=revision;
        }
        return preparedView;
    }
    boolean editing;
    private void requireIdle(){if(editing)throw new IllegalStateException("Quest book save in progress");}
    void writeDraft(QuestCore.Book draft) throws IOException {
        QuestBookFiles.write(config,draft,fileLayout);
    }
    void publish(QuestCore.Book draft,Map<String,QuestCore.Quest> validated,QuestBookView prepared) {
        book=draft;quests=validated;lookTimers.clear();revision++;preparedView=prepared;preparedRevision=revision;index();
    }
    private final File defaultConfig;
    public QuestService(File config) { this.config = this.defaultConfig = config; }
    private File profileFile(String key) {
        if(!QuestCore.validId(key)) throw new IllegalArgumentException("Invalid quest profile");
        return key.equals("default")?defaultConfig:new File(new File(defaultConfig.getParentFile(),"profiles"),key+".json");
    }
    public void reload() throws IOException { requireIdle();QuestScripts.reload(new File(defaultConfig.getParentFile(),"scripts"),this::load); }
    public void loadActiveProfile() throws IOException { requireIdle();config=profileFile(progress().profile()); load(); }
    public void switchProfile(String key) throws IOException {
        requireIdle();
        File source=profileFile(key); QuestService candidate=new QuestService(source); candidate.load();
        progress().profile(key); config=source; fileLayout=candidate.fileLayout; book=candidate.book; quests=candidate.quests; lookTimers.clear(); revision++;preparedView=candidate.preparedView;preparedRevision=revision;index();
    }
    public void createProfile(String key) throws IOException {
        File target=profileFile(key); Files.createDirectories(target.getParentFile().toPath());
        com.google.gson.JsonObject copy=JSON.toJsonTree(book).getAsJsonObject();copy.addProperty("chapterDirectory","");
        Files.write(target.toPath(),JSON.toJson(copy).getBytes(StandardCharsets.UTF_8),StandardOpenOption.CREATE_NEW);
    }
    public List<String> profiles() {
        List<String> result=new ArrayList<String>(); result.add("default");
        File[] files=new File(defaultConfig.getParentFile(),"profiles").listFiles((dir,name)->name.endsWith(".json"));
        if(files!=null) for(File file:files) { String name=file.getName().substring(0,file.getName().length()-5); if(QuestCore.validId(name) && !name.equals("default")) result.add(name); }
        Collections.sort(result); return result;
    }
    public void load() throws IOException {
        requireIdle();
        QuestBookFiles.Loaded loaded=QuestBookFiles.read(config);
        install(loaded.book);fileLayout=loaded;
    }
    private void install(QuestCore.Book next) {
        Map<String, QuestCore.Quest> validated = validate(next);
        publish(next,validated,new QuestBookView(next));
    }
    public void save(QuestCore.Book next, long expectedRevision) throws IOException {
        requireIdle();
        if (expectedRevision != revision) throw new IllegalArgumentException("Book changed; refresh before editing");
        Map<String,QuestCore.Quest> validated=validate(next);
        QuestBookFiles.write(config,next,fileLayout);
        publish(next,validated,new QuestBookView(next));
    }
    private Map<String, QuestCore.Quest> validate(QuestCore.Book next) {
        if (next == null) throw new IllegalArgumentException("Empty book");
        Map<String, QuestCore.Quest> result = next.validate();
        validateRegistries(next);
        validateWire(next);
        return result;
    }
    void validateRegistries(QuestCore.Book next) {
        for (QuestCore.Quest q : next.quests) {
            if(!q.icon.isEmpty()) item(q.icon); tag(q.iconNbt);
            for(QuestPresentation.GuidePage page:q.richPages) for(QuestPresentation.GuideElement element:page.elements) if(element.type.equals("item")) { item(element.item); tag(element.nbt); }
            for (QuestCore.Task t : q.tasks) {
                if(!t.icon.isEmpty()) item(t.icon); tag(t.iconNbt);
                switch (t.type) {
                    case "item":
                        if(t.target!=null && !t.target.isEmpty()) validateItemTarget(t.target);
                        for(String target:t.targets) validateItemTarget(target);
                        tag(t.nbt); if(t.filter!=null) t.filter.validate(true); break;
                    case "npc_quest": case "npc_dialog": case "npc_faction": QuestNPCs.require(); break;
                    case "buildcraft_mj": if(!cpw.mods.fml.common.Loader.isModLoaded("BuildCraft|Core")) throw new IllegalArgumentException("MJ tasks require BuildCraft 7.1.23 (1.7.10 RF bridge)"); break;
                    case "emc": QuestProjectE.validateAPI(); break;
                    case "botania_mana": if(!cpw.mods.fml.common.Loader.isModLoaded("Botania")) throw new IllegalArgumentException("Mana tasks require Botania"); break;
                    case "ic2_energy": if(!cpw.mods.fml.common.Loader.isModLoaded("IC2")) throw new IllegalArgumentException("IC2 EU tasks require IndustrialCraft 2"); break;
                    case "kill": if (!EntityList.stringToClassMapping.containsKey(t.target)) throw new IllegalArgumentException("Unknown entity: " + t.target); break;
                    case "fluid": tag(t.nbt); if (!FluidRegistry.isFluidRegistered(t.target)) throw new IllegalArgumentException("Unknown fluid: " + t.target); break;
                    case "observation": case "interaction":
                        if(QuestRayMatcher.type(t).equals("entity_id")) { if(!EntityList.stringToClassMapping.containsKey(t.target)) throw new IllegalArgumentException("Unknown entity: "+t.target); }
                        else if(QuestRayMatcher.type(t).equals("block_id")) block(t.target); tag(t.nbt); break;
                    case "stat": case "achievement": stat(t.target, t.type.equals("achievement")); break;
                    case "custom": if (t.target!=null && !t.target.isEmpty() && !QuestHooks.TASKS.containsKey(t.target)) throw new IllegalArgumentException("Unregistered task hook: " + t.target); break;
                    default: break;
                }
            }
            for (QuestCore.Reward r : q.rewards) validateReward(r);
        }
        for(QuestCore.Reward reward:next.emergencyItems) validateReward(reward);
        for (List<QuestCore.Reward> table : next.lootTables.values()) for (QuestCore.Reward r : table) validateReward(r);
    }
    static void validateWire(QuestCore.Book next) {
        QuestNetwork.Snapshot wire=new QuestNetwork.Snapshot(); wire.book=next;
        for(QuestCore.Chapter c:next.chapters){wire.chapterStates.put(c.id,"not_started");wire.chapterPercentages.put(c.id,100);}
        for(QuestCore.Quest q:next.quests) { wire.states.put(q.id,"available");wire.percentages.put(q.id,100); for(QuestCore.Reward r:q.rewards) wire.rewardStates.put(q.id+":"+r.id,false); for(QuestCore.Task t:q.tasks) { wire.counters.put(q.id+":"+t.id,Long.MAX_VALUE); wire.taskStates.put(q.id+":"+t.id,false); } }
        for(QuestCore.Quest q:next.quests) if(wire.pinned.size()<16) { wire.pinned.add(q.id); wire.percentages.put(q.id,100); }
        try { String payload=QuestJson.WIRE.toJson(wire); if(payload.getBytes(StandardCharsets.UTF_8).length>QuestNetwork.MAX_BYTES-32768 || QuestNetwork.encode(payload).length>QuestNetwork.MAX_COMPRESSED-16384) throw new IOException("Book needs room for live snapshot metadata"); } catch(IOException e) { throw new IllegalArgumentException("Book cannot fit a safe network snapshot",e); }
    }
    private void validateReward(QuestCore.Reward r) {
        if(!r.icon.isEmpty()) item(r.icon); tag(r.iconNbt);
        if (r.type.startsWith("npc_")) QuestNPCs.validate(r);
        if (r.type.equals("item") && item(r.item)!=null) { ItemStack prototype=new ItemStack(item(r.item),1,r.meta); prototype.setTagCompound(tag(r.nbt)); if(prototype.getMaxStackSize()<1) throw new IllegalArgumentException("Invalid reward stack limit"); }
        if (r.type.equals("achievement")) stat(r.target, true);
        if (r.type.equals("custom") && r.target!=null && !r.target.isEmpty() && !QuestHooks.REWARDS.containsKey(r.target)) throw new IllegalArgumentException("Unregistered reward hook: " + r.target);
        for (QuestCore.Reward child : r.options) validateReward(child);
    }
    private static void validateItemTarget(String id) {
        if(id==null || id.isEmpty()) throw new IllegalArgumentException("Empty item target");
        // Registry references may be temporarily absent after a modpack change.
    }
    public static Item item(String id) {
        if (id == null || !Item.itemRegistry.containsKey(id)) return null;
        return (Item) Item.itemRegistry.getObject(id);
    }
    private static Item requiredItem(String id) {
        Item result=item(id);
        if(result==null) throw new IllegalArgumentException("Reward item is unavailable: " + id);
        return result;
    }
    public static Block block(String id) {
        if (id == null || !Block.blockRegistry.containsKey(id)) throw new IllegalArgumentException("Unknown block: " + id);
        return (Block) Block.blockRegistry.getObject(id);
    }
    public static StatBase stat(String id, boolean achievement) {
        StatBase s = StatList.func_151177_a(id);
        if (s == null || achievement && !(s instanceof Achievement)) throw new IllegalArgumentException("Unknown statistic/achievement: " + id);
        return s;
    }
    public static NBTTagCompound tag(String value) {
        if (value.isEmpty()) return null;
        return QuestSnbt.parse(value);
    }

    public double emcBalance(EntityPlayerMP player) { return QuestProjectE.balance(player); }
    public void setEmc(EntityPlayerMP player,double value) { QuestProjectE.set(player,value); }
    private QuestProgress loadedProgress;
    public QuestProgress progress() {
        if(loadedProgress!=null)return loadedProgress;
        WorldServer world = MinecraftServer.getServer().worldServerForDimension(0);
        QuestProgress data = (QuestProgress) world.mapStorage.loadData(QuestProgress.class, "sigmarixquests");
        if (data == null) { data = new QuestProgress(); world.mapStorage.setData("sigmarixquests", data); }
        return loadedProgress=data;
    }
    public static void say(ICommandSender sender, String message) { sender.addChatMessage(QuestMessages.component(message)); }
    public boolean active(EntityPlayerMP p, QuestCore.Quest q) {
        return p!=null && active(p.getUniqueID(),q);
    }
    public boolean active(UUID player,QuestCore.Quest quest) { return player!=null && quest!=null && !progress().isCompleted(player,quest.id) && unlocked(player,quest); }
    public QuestDependencies dependencies(final UUID id) {
        final QuestProgress data=progress();
        return new QuestDependencies(book,quests,new QuestDependencies.Progress() {
            public boolean completed(String quest) { return data.isCompleted(id,quest); }
            public boolean started(String quest) { return data.started(id,quest); }
            public boolean task(String quest,String task,boolean started) {
                QuestCore.Quest q=quests.get(quest); if(q==null) return false;
                for(QuestCore.Task t:q.tasks) if(t.id.equals(task)) {
                    boolean complete=data.taskDone(id,quest,task) || data.value(id,quest,task)>=t.count || !q.anyTask && data.isCompleted(id,quest);
                    return started ? complete || data.value(id,quest,task)>0 : complete;
                }
                return false;
            }
        });
    }
    public boolean unlocked(UUID id,QuestCore.Quest q) { return q.dependencies.isEmpty() || dependencies(id).unlocked(q); }
    public String chapterState(UUID id,String chapter) {
        QuestDependencies graph=dependencies(id);
        return graph.chapter(chapter,false)?"complete":graph.chapter(chapter,true)?"started":"not_started";
    }
    public boolean visible(UUID viewer,QuestCore.Quest quest) { return QuestPresentation.visibleChapter(book,quest.chapter) && (!quest.hidden || progress().isCompleted(viewer,quest.id) || unlocked(viewer,quest)); }
    public boolean bindable(UUID viewer,String reference) {
        validateProgressReference(reference);
        if(reference.equals("book:")) return true;
        if(reference.startsWith("chapter:")) return QuestPresentation.visibleChapter(book,reference.substring(8));
        for(String owner:QuestDependencies.owners(book,quests,reference)) if(!visible(viewer,quests.get(owner))) return false;
        return true;
    }
    public void validateProgressReference(String reference) {
        if(reference==null || reference.length()>160) throw new IllegalArgumentException("Invalid progress reference");
        if(!reference.equals("book:")) QuestDependencies.owners(book,quests,reference);
    }
    /** Native display percentages floor each task before averaging and keep any positive progress at 1%. */
    public int objectPercent(UUID owner,String reference){try{validateProgressReference(reference);}catch(IllegalArgumentException missing){return 0;}if(reference.equals("book:")){long sum=0;for(QuestCore.Chapter chapter:book.chapters)sum+=chapterPercent(owner,chapter);return meanPercent(sum,book.chapters.size(),0);}if(reference.startsWith("chapter:")){QuestCore.Chapter chapter=QuestPresentation.chapter(book,reference.substring(8));return chapter==null?0:chapterPercent(owner,chapter);}if(reference.startsWith("task:")){String[] parts=reference.substring(5).split("/",-1);QuestCore.Quest quest=quests.get(parts[0]);for(QuestCore.Task task:quest.tasks)if(task.id.equals(parts[1]))return taskPercent(owner,quest,task);return 0;}QuestCore.Quest quest=quests.get(reference.startsWith("quest:")?reference.substring(6):reference);return quest==null?0:questPercent(owner,quest);}
    private static int meanPercent(long sum,int count,int empty){return count<=0?empty:sum<=0?0:sum>=count*100L?100:Math.max(1,(int)(sum/count));}
    private int chapterPercent(UUID owner,QuestCore.Chapter chapter){if(chapter.alwaysInvisible)return 100;long sum=0;int count=0;for(QuestCore.Quest quest:quests.values())if(quest.chapter.equals(chapter.id) && QuestCore.required(quest)){sum+=questPercent(owner,quest);count++;}for(QuestCore.Chapter child:book.chapters)if(child.parent.equals(chapter.id)){sum+=chapterPercent(owner,child);count++;}return meanPercent(sum,count,100);}
    private int questPercent(UUID owner,QuestCore.Quest quest){if(progress().isCompleted(owner,quest.id))return 100;if(!unlocked(owner,quest))return 0;if(quest.tasks.isEmpty())return 100;long sum=0;for(QuestCore.Task task:quest.tasks){int percent=taskPercent(owner,quest,task);if(quest.anyTask && quest.tasks.size()>1){if(percent==100)return 100;}else sum+=percent;}return quest.anyTask && quest.tasks.size()>1?0:meanPercent(sum,quest.tasks.size(),0);}
    private int taskPercent(UUID owner,QuestCore.Quest quest,QuestCore.Task task){if(dependencies(owner).satisfied("task:"+quest.id+"/"+task.id,false))return 100;long value=progress().value(owner,quest.id,task.id);if(value==0 && task.type.equals("kill"))value=progress().kills(owner,quest.id,quest.tasks.indexOf(task));return value<=0?0:value>=task.count?100:Math.max(1,(int)(value*100D/task.count));}
    public double objectProgress(UUID owner,String reference) {
        try { validateProgressReference(reference); } catch(IllegalArgumentException missing) { return 0; }
        if(reference.equals("book:") || reference.startsWith("chapter:")) {
            String chapter=reference.startsWith("chapter:")?reference.substring(8):""; double sum=0; int count=0;
            for(QuestCore.Quest quest:quests.values()) if(QuestCore.required(quest) && (chapter.isEmpty() || QuestPresentation.within(book,quest.chapter,chapter))) { sum+=questProgress(owner,quest); count++; }
            return count==0?1:sum/count;
        }
        if(reference.startsWith("task:")) {
            String[] parts=reference.substring(5).split("/",-1); QuestCore.Quest quest=quests.get(parts[0]);
            for(QuestCore.Task task:quest.tasks) if(task.id.equals(parts[1])) return taskProgress(owner,quest,task);
            return 0;
        }
        return questProgress(owner,quests.get(reference.startsWith("quest:")?reference.substring(6):reference));
    }
    private double questProgress(UUID owner,QuestCore.Quest quest) {
        if(progress().isCompleted(owner,quest.id)) return 1;
        double result=0;
        for(QuestCore.Task task:quest.tasks) { double value=taskProgress(owner,quest,task); result=quest.anyTask?Math.max(result,value):result+value; }
        return quest.anyTask?result:result/Math.max(1,quest.tasks.size());
    }
    private double taskProgress(UUID owner,QuestCore.Quest quest,QuestCore.Task task) {
        if(dependencies(owner).satisfied("task:"+quest.id+"/"+task.id,false)) return 1;
        long count=progress().value(owner,quest.id,task.id); if(count==0 && task.type.equals("kill")) count=progress().kills(owner,quest.id,quest.tasks.indexOf(task));
        return Math.min(1,Math.max(0,count/(double)task.count));
    }
    public boolean objectComplete(UUID owner,String reference) {
        try { validateProgressReference(reference); } catch(IllegalArgumentException missing) { return false; }
        if(!reference.equals("book:")) return dependencies(owner).satisfied(reference,false);
        for(QuestCore.Quest quest:quests.values()) if(QuestCore.required(quest) && !progress().isCompleted(owner,quest.id)) return false;
        return true;
    }
    public String objectTitle(String reference) {
        if(reference.equals("book:")) return book.title;
        if(reference.startsWith("chapter:")) { QuestCore.Chapter chapter=QuestPresentation.chapter(book,reference.substring(8)); return chapter==null?"Quest screen":chapter.title; }
        if(reference.startsWith("task:")) { String[] parts=reference.substring(5).split("/",-1); QuestCore.Quest quest=parts.length==2?quests.get(parts[0]):null; return quest==null?"Quest screen":quest.title+" / "+parts[1]; }
        QuestCore.Quest quest=quests.get(reference.startsWith("quest:")?reference.substring(6):reference); return quest==null?"Quest screen":quest.title;
    }
    public void start(EntityPlayerMP p,QuestCore.Quest q) {
        if(!active(p,q)) throw new IllegalArgumentException("Quest is locked or complete"); progress().start(p.getUniqueID(),q.id);
    }
    public void confirm(EntityPlayerMP p,QuestCore.Quest q,String task) {
        if(!active(p,q)) throw new IllegalArgumentException("Quest is locked or complete");
        for(QuestCore.Task t:q.tasks) if(t.id.equals(task) && t.type.equals("check")) { progress().add(p.getUniqueID(),q.id,t.id,t.count,t.count); progress().markTask(p.getUniqueID(),q.id,t.id); return; }
        for(QuestCore.Task t:q.tasks) if(t.id.equals(task) && t.type.equals("custom") && t.manual) {
            if(progress().taskDone(p.getUniqueID(),q.id,t.id)) throw new IllegalArgumentException("Task already complete");
            QuestEvents.fire("task_clicked",p.getUniqueID(),q.id,t.id);
            if(ordinary(p,q,t)) progress().markTask(p.getUniqueID(),q.id,t.id);
            return;
        }
        throw new IllegalArgumentException("Not a confirmation task");
    }
    public boolean individual(QuestCore.Quest q,QuestCore.Reward r) { String mode=r.mode.equals("inherit")?q.rewardMode:r.mode;return mode.equals("inherit")?!book.defaultRewardTeam:mode.equals("individual"); }
    private String rewardId(QuestCore.Reward r,int index) { return r.id==null?"r"+index:r.id; }
    public boolean claimed(UUID id,QuestCore.Quest q) {
        QuestProgress data=progress();
        if(q.rewards.isEmpty()) return data.claimed(id,q.id);
        for(int i=0;i<q.rewards.size();i++) if(!data.rewardClaimed(id,q.id,rewardId(q.rewards.get(i),i),individual(q,q.rewards.get(i)))) return false;
        return true;
    }
    public void credit(EntityPlayerMP p, String type, String target, long amount) {
        QuestProgress data = progress();
        for(QuestIndex.Entry e:index().event(target==null?type:type+":"+target)) if(active(p,e.q)) {
                QuestCore.Quest q=e.q; QuestCore.Task t=e.t;
                if(type.equals("kill") && data.value(p.getUniqueID(),q.id,t.id)==0) data.add(p.getUniqueID(),q.id,t.id,data.kills(p.getUniqueID(),q.id,q.tasks.indexOf(t)),t.count);
                data.add(p.getUniqueID(), q.id, t.id, amount, t.count);
            }
    }
    public void creditTask(EntityPlayerMP p, String quest, String task, long amount) {
        if(p!=null) creditTask(p.getUniqueID(),quest,task,amount);
    }
    public void creditTask(UUID player,String quest,String task,long amount) {
        QuestCore.Quest definition=quests.get(quest); if(!active(player,definition)) return;
        for(QuestCore.Task t:definition.tasks) if(t.id.equals(task) && java.util.Arrays.asList("energy","ic2_energy","botania_mana","buildcraft_mj","fluid","custom").contains(t.type)) progress().add(player,quest,task,amount,t.count);
    }
    public long counter(EntityPlayerMP p, QuestCore.Quest q, QuestCore.Task t) {
        long value = progress().value(p.getUniqueID(), q.id, t.id);
        // Preserve the first prototype's indexed kill progress when migrating definitions.
        if (t.type.equals("kill") && value == 0) {
            QuestCore.Quest canonical=quests.get(q.id); int index=0;
            if(canonical!=null) for(int i=0;i<canonical.tasks.size();i++) if(t.id.equals(canonical.tasks.get(i).id)) index=i;
            value=progress().kills(p.getUniqueID(),q.id,index);
        }
        return value;
    }
    private static ItemStack[] copy(ItemStack[] input) {
        ItemStack[] out = new ItemStack[input.length];
        for (int i=0; i<input.length; i++) out[i] = input[i] == null ? null : input[i].copy();
        return out;
    }
    public static boolean matches(ItemStack stack, QuestCore.Task t) {
        return QuestInventory.matches(stack,t,null);
    }
    private static final Map<String,NBTTagCompound> parsedTags=new LinkedHashMap<>();
    private static synchronized NBTTagCompound comparisonTag(String nbt) {
        NBTTagCompound parsed=parsedTags.get(nbt);
        if(parsed==null) {
            parsed=tag(nbt);
            if(nbt.length()<8192) {
                if(parsedTags.size()>=256)parsedTags.remove(parsedTags.keySet().iterator().next());
                parsedTags.put(nbt,parsed);
            }
        }
        return parsed;
    }
    public static boolean stackNbtMatches(String nbt,String mode,ItemStack stack) {
        if(!(stack.getItem() instanceof QuestBlocks.LootCrateItem) || nbt.isEmpty() || mode.equals("ignore")) return nbtMatches(nbt,mode,stack.getTagCompound());
        QuestCore.Book book=QuestsMod.service==null?QuestLoot.clientBook:QuestsMod.service.book;
        NBTTagCompound expected=QuestLoot.canonical(tag(nbt),book),actual=QuestLoot.canonical(stack.getTagCompound(),book);
        if(actual!=null) for(String key:Arrays.asList("name","color","glow")) if(!expected.hasKey(key)) actual.removeTag(key);
        return mode.equals("subset")?subset(expected,actual):expected.equals(actual);
    }
    public static boolean nbtMatches(String nbt,String mode,NBTTagCompound actual) {
        if(nbt.isEmpty() || mode.equals("ignore")) return true;
        NBTTagCompound expected=comparisonTag(nbt);
        return mode.equals("subset")?subset(expected,actual):expected.equals(actual);
    }
    private static boolean subset(NBTBase expected,NBTBase actual) {
        if(expected instanceof NBTTagCompound && actual instanceof NBTTagCompound) {
            NBTTagCompound e=(NBTTagCompound)expected,a=(NBTTagCompound)actual;
            for(Object key:e.func_150296_c()) if(!a.hasKey(key.toString()) || !subset(e.getTag(key.toString()),a.getTag(key.toString()))) return false;
            return true;
        }
        return expected.equals(actual);
    }
    private static void reduce(ItemStack[] inventory, int slot, int count) {
        inventory[slot].stackSize -= count;
        if (inventory[slot].stackSize <= 0) inventory[slot] = null;
    }
    private boolean ordinary(EntityPlayerMP p, QuestCore.Quest q, QuestCore.Task t) {
        if(t.sticky && counter(p,q,t)>=t.count) return true;
        switch (t.type) {
            case "check": return !t.manual || counter(p,q,t)>=t.count;
            case "kill": case "interaction": case "energy": case "ic2_energy": case "botania_mana": case "buildcraft_mj": return counter(p,q,t) >= t.count;
            case "custom": return counter(p,q,t) >= t.count || QuestHooks.TASKS.containsKey(t.target) && QuestHooks.TASKS.get(t.target).complete(p,t);
            case "gamestage": return progress().stage(p.getUniqueID(),t.target);
            case "skill": return progress().skill(p.getUniqueID(),t.target)>=t.count;
            case "npc_quest": case "npc_dialog": case "npc_faction": return QuestNPCs.task(p,t);
            case "dimension": return p.dimension == t.dimension;
            case "biome": return t.target.equalsIgnoreCase(p.worldObj.getBiomeGenForCoords(MathHelper.floor_double(p.posX), MathHelper.floor_double(p.posZ)).biomeName) ||
                t.target.equals(Integer.toString(p.worldObj.getBiomeGenForCoords(MathHelper.floor_double(p.posX), MathHelper.floor_double(p.posZ)).biomeID));
            case "location": return (t.ignoreDimension || p.dimension==t.dimension) && (t.box ? p.posX>=t.x && p.posX<t.x+t.width && p.posY>=t.y && p.posY<t.y+t.height && p.posZ>=t.z && p.posZ<t.z+t.depth : p.getDistanceSq(t.x,t.y,t.z)<=t.radius*t.radius);
            case "stat": return p.func_147099_x().writeStat(stat(t.target,false)) >= t.count;
            case "achievement": return (t.criterion.isEmpty() || t.criterion.equals("done")) && p.func_147099_x().hasAchievementUnlocked((Achievement)stat(t.target,true));
            case "observation": return (t.lookTicks==0 || lookTimers.getOrDefault(p.getUniqueID(),Collections.<String,Integer>emptyMap()).getOrDefault(q.id+":"+t.id,0)>=t.lookTicks) && looking(p,t);
            default: return false;
        }
    }
    private boolean looking(EntityPlayerMP p,QuestCore.Task t) { return looking(p,t,null); }
    private boolean looking(EntityPlayerMP p,QuestCore.Task t,Observation rays) {
        double distance=Math.min(t.radius,64); MovingObjectPosition blockHit;
        if(rays!=null && rays.hits.containsKey(distance)) blockHit=rays.hits.get(distance);
        else if(rays==null)blockHit=QuestServerRay.trace(p,distance,1);
        else {
            QuestServerRay ray=rays.traces.size()<64?rays.traces.computeIfAbsent(distance,k->new QuestServerRay()):new QuestServerRay();
            blockHit=ray.cast(p,distance,1);rays.hits.put(distance,blockHit);
        }
        if(!QuestRayMatcher.entity(t)) return blockHit!=null && blockHit.typeOfHit==MovingObjectPosition.MovingObjectType.BLOCK && QuestRayMatcher.block(t,p.worldObj,blockHit.blockX,blockHit.blockY,blockHit.blockZ);
        if(rays!=null && rays.targets.containsKey(distance)) {
            net.minecraft.entity.Entity cached=rays.targets.get(distance);
            return cached!=null && QuestRayMatcher.entity(t,cached);
        }
        Vec3 eye=Vec3.createVectorHelper(p.posX,p.posY+p.getEyeHeight(),p.posZ),look=p.getLook(1),end=eye.addVector(look.xCoord*distance,look.yCoord*distance,look.zCoord*distance);
        double closest=blockHit==null?distance:eye.distanceTo(blockHit.hitVec); net.minecraft.entity.Entity target=null;
        for(Object raw:p.worldObj.getEntitiesWithinAABBExcludingEntity(p,p.boundingBox.addCoord(look.xCoord*distance,look.yCoord*distance,look.zCoord*distance).expand(1,1,1))) {
            net.minecraft.entity.Entity e=(net.minecraft.entity.Entity)raw; if(!e.canBeCollidedWith()) continue;
            double border=e.getCollisionBorderSize(); net.minecraft.util.AxisAlignedBB bounds=e.boundingBox.expand(border,border,border);
            MovingObjectPosition hit=bounds.calculateIntercept(eye,end); double d=bounds.isVecInside(eye)?0:hit==null?Double.MAX_VALUE:eye.distanceTo(hit.hitVec);
            if(d<closest) { closest=d; target=e; }
        }
        if(rays!=null)rays.targets.put(distance,target);
        return target!=null && QuestRayMatcher.entity(t,target);
    }
    public void interact(EntityPlayerMP player,net.minecraft.entity.Entity target) {
        if(index().event("interaction").isEmpty())return;
        interactEntity(player,target,"entity_id",net.minecraft.entity.EntityList.getEntityString(target));
        interactEntity(player,target,"entity_class",target.getClass().getName());
    }
    private void interactEntity(EntityPlayerMP p,net.minecraft.entity.Entity target,String type,String key) {
        for(QuestIndex.Entry e:index().event("interact:"+type+":"+key))
            if(active(p,e.q) && QuestRayMatcher.entity(e.t,target))progress().add(p.getUniqueID(),e.q.id,e.t.id,1,e.t.count);
    }
    public void interact(EntityPlayerMP player,net.minecraft.world.World world,int x,int y,int z) {
        if(index().event("interaction").isEmpty())return;
        String key=Block.blockRegistry.getNameForObject(world.getBlock(x,y,z));
        for(QuestIndex.Entry e:index().event("interact:block_id:"+key))
            if(active(player,e.q) && QuestRayMatcher.block(e.t,world,x,y,z))progress().add(player.getUniqueID(),e.q.id,e.t.id,1,e.t.count);
        for(QuestIndex.Entry e:index().event("tiles"))
            if(active(player,e.q) && QuestRayMatcher.block(e.t,world,x,y,z))progress().add(player.getUniqueID(),e.q.id,e.t.id,1,e.t.count);
    }
    public void clearObservations(UUID id) { lookTimers.remove(id);observations.remove(id); inventory.remove(id); teams.remove(id.toString()); }
    public void observe(EntityPlayerMP player) {
        List<QuestCore.Quest> observationQuests=index().timed; if(observationQuests.isEmpty())return;
        Observation rays=observations.computeIfAbsent(player.getUniqueID(),id->new Observation());rays.clear();
        Map<String,Integer> timers=lookTimers.computeIfAbsent(player.getUniqueID(),id->new HashMap<String,Integer>()); Set<String> active=rays.active;
        for(QuestCore.Quest quest:observationQuests) if(active(player,quest)) for(QuestCore.Task task:quest.tasks) if(task.type.equals("observation") && task.lookTicks>0 && (!task.sticky || counter(player,quest,task)<task.count)) {
            String key=quest.id+":"+task.id; active.add(key); boolean looking=looking(player,task,rays);
            int ticks=looking?Math.min(task.lookTicks,timers.getOrDefault(key,0)+1):0; timers.put(key,ticks);
            if(looking) { progress().start(player.getUniqueID(),quest.id); progress().startTask(player.getUniqueID(),quest.id,task.id); }
            if(ticks>=task.lookTicks && task.sticky) progress().add(player.getUniqueID(),quest.id,task.id,task.count,task.count);
        }
        timers.keySet().retainAll(active);rays.targets.clear();
    }
    public void crafted(EntityPlayerMP p,ItemStack output) {
        if(output==null)return;
        QuestIndex index=index();
        crafted(p,output,index.crafts.getOrDefault(output.getItem(),Collections.emptyList()));
        crafted(p,output,index.otherCrafts);
    }
    private void crafted(EntityPlayerMP p,ItemStack output,List<QuestIndex.Entry> entries) {
        for(QuestIndex.Entry e:entries)if(active(p,e.q) && matches(output,e.t))
            progress().add(p.getUniqueID(),e.q.id,e.t.id,output.stackSize,e.t.count);
    }
    public void detect(EntityPlayerMP p) {
        if(index().detect.isEmpty())return;
        UUID id=p.getUniqueID();
        QuestTeamView team=teamView(id);
        QuestInventory items=null;
        for(QuestCore.Quest q:team.running())items=detect(p,id,q,items,team.rows.get(q.id));
    }
    private QuestInventory detect(EntityPlayerMP p,UUID id,QuestCore.Quest q,QuestInventory items,QuestTeamView.Row row) {
        for(int i=0;i<q.tasks.size();i++) {
            QuestCore.Task t=q.tasks.get(i);
            if(!t.sticky || (row==null?progress().taskDone(id,q.id,t.id):row.marked[i]))continue;
            boolean persistent=(row==null?counter(p,q,t):row.counters[i])>=t.count;
            if(!persistent)switch(t.type) {
                case "item":
                    if(!t.consume && !t.craftingOnly) {
                        if(items==null) {
                            items=inventory.computeIfAbsent(p.getUniqueID(),k->new QuestInventory());
                            items.refresh(p.inventory.mainInventory);
                        }
                        persistent=items.has(t);
                    }
                    break;
                case "check":break;
                case "xp":case "fluid":case "emc":
                    if(!t.consume)persistent=checkTasks(p,q,Collections.singletonList(t),false);
                    break;
                case "kill":case "interaction":case "energy":case "ic2_energy":case "botania_mana":case "buildcraft_mj":break;
                case "dimension":persistent=p.dimension==t.dimension;break;
                default:persistent=ordinary(p,q,t);
            }
            if(persistent)progress().markTask(p.getUniqueID(),q.id,t.id);
        }
        return items;
    }
    /** Preflight on copies; no consumption if any requirement is incomplete. */
    public boolean check(EntityPlayerMP p, QuestCore.Quest q, boolean commit) {
        if (!active(p,q)) return false;
        if(q.anyTask && !q.tasks.isEmpty()) {
            for(QuestCore.Task t:q.tasks) {
                if(checkTasks(p,q,Collections.singletonList(t),commit)) return true;
            }
            return false;
        }
        return checkTasks(p,q,q.tasks,commit);
    }
    private boolean checkTasks(EntityPlayerMP p,QuestCore.Quest q,List<QuestCore.Task> tasks,boolean commit) {
        ItemStack[] reserved=null,result=null,original=null;
        List<ItemStack> containers = new ArrayList<ItemStack>();
        int xp=0,xpResult=0,xpOriginal=0; boolean xpLoaded=false;
        boolean emcLoaded=false; double emcOriginal=0,emcReserved=0,emcResult=0;
        for (QuestCore.Task t : tasks) {
            if(t.sticky && progress().taskDone(p.getUniqueID(),q.id,t.id)) continue;
            if (t.type.equals("item")) {
                if(t.craftingOnly) { if(counter(p,q,t)<t.count) return false; else continue; }
                if(reserved==null) { original=copy(p.inventory.mainInventory); reserved=copy(original); result=copy(original); }
                long remaining = Math.max(0,t.count-(t.consume||t.craftingOnly?counter(p,q,t):0));
                for (int i=0; i<reserved.length && remaining>0; i++) if (matches(reserved[i],t)) {
                    int take = (int)Math.min(remaining,reserved[i].stackSize); remaining -= take; reduce(reserved,i,take);
                    if (t.consume) reduce(result,i,take);
                }
                if (remaining != 0) return false;
            } else if (t.type.equals("fluid")) {
                if(reserved==null) { original=copy(p.inventory.mainInventory); reserved=copy(original); result=copy(original); }
                if(!QuestFluids.reserve(t,Math.max(0,t.count-counter(p,q,t)),reserved,result,containers)) return false;
            } else if(t.type.equals("emc")) {
                long needed=Math.max(0,t.count-(t.consume?counter(p,q,t):0)); if(needed==0) continue;
                if(!emcLoaded) { emcOriginal=emcReserved=emcResult=emcBalance(p); QuestProjectE.checkBalance(emcOriginal); emcLoaded=true; }
                if(emcReserved<needed) return false;
                emcReserved=QuestProjectE.subtract(emcReserved,needed);
                if(t.consume) emcResult=QuestProjectE.subtract(emcResult,needed);
            } else if (t.type.equals("xp")) {
                if(!xpLoaded) { xpOriginal=xpResult=xp=XP.total(p.experienceLevel,p.experience); xpLoaded=true; }
                long needed=Math.max(0,t.count-counter(p,q,t));
                int cost;
                if (t.levels) { int level = XP.level(xp); if (level<needed) return false; cost=XP.base(level)-XP.base(level-(int)needed); }
                else cost = (int)needed;
                if (xp<cost) return false; xp-=cost; if (t.consume) xpResult-=cost;
            } else if (!ordinary(p,q,t)) return false;
        }
        if (commit) {
            if(original!=null && !QuestInventory.same(original,p.inventory.mainInventory)
                || xpLoaded && xpOriginal!=XP.total(p.experienceLevel,p.experience)
                || emcLoaded && emcBalance(p)!=emcOriginal)return false;
            if(emcLoaded && emcResult!=emcOriginal) setEmc(p,emcResult);
            if(result!=null)for(int slot=0;slot<result.length;slot++)
                if(!ItemStack.areItemStacksEqual(original[slot],result[slot]))p.inventory.mainInventory[slot]=result[slot];
            if(xpResult != xpOriginal) XP.set(p,xpResult);
            for (ItemStack empty : containers) give(p,empty);
            p.inventory.markDirty(); p.inventoryContainer.detectAndSendChanges();
            for(QuestCore.Task t:tasks) progress().markTask(p.getUniqueID(),q.id,t.id);
            progress().timestamp(p.getUniqueID(),q.id,p.worldObj.getTotalWorldTime()); progress().complete(p.getUniqueID(),q.id); completionNotifications(p,q);
        }
        return true;
    }
    public int acceptItems(EntityPlayerMP p,String quest,String task,ItemStack stack,boolean simulate) {
        return p==null?0:acceptItems(p.getUniqueID(),quest,task,stack,simulate);
    }
    public int acceptItems(UUID player,String quest,String task,ItemStack stack,boolean simulate) {
        QuestCore.Quest q=quests.get(quest); if(!active(player,q) || stack==null || stack.stackSize<=0) return 0;
        for(QuestCore.Task t:q.tasks) if(t.id.equals(task) && t.type.equals("item") && t.consume && !t.craftingOnly && matches(stack,t)) {
            int take=(int)Math.min(stack.stackSize,Math.max(0,t.count-progress().value(player,q.id,t.id)));
            if(!simulate && take>0) { stack.stackSize-=take; progress().add(player,q.id,t.id,take,t.count); } return take;
        }
        return 0;
    }
    public long submit(EntityPlayerMP p,QuestCore.Quest q,String task) {
        if(!active(p,q)) throw new IllegalArgumentException("Quest is not active");
        for(QuestCore.Task t:q.tasks) if(t.id.equals(task)) {
            if(t.type.equals("emc") && t.consume) {
                long remaining=Math.max(0,t.count-counter(p,q,t)); if(remaining==0) return 0;
                double balance=emcBalance(p); QuestProjectE.checkBalance(balance);
                long take=(long)Math.min(remaining,Math.floor(balance));
                if(take>0) { double result=QuestProjectE.subtract(balance,take); setEmc(p,result); progress().add(p.getUniqueID(),q.id,t.id,take,t.count); }
                return take;
            }
            if(!t.type.equals("item") || !t.consume) throw new IllegalArgumentException("Use submit for consuming item/EMC tasks; fluids and energy use a terminal");
            if(t.craftingOnly)return 0;
            long total=0,needed=Math.max(0,t.count-counter(p,q,t));
            for(int i=0;i<p.inventory.mainInventory.length && total<needed;i++) {
                ItemStack stack=p.inventory.mainInventory[i];
                if(stack==null || stack.stackSize<=0 || !matches(stack,t) || stack!=p.inventory.mainInventory[i])continue;
                int take=(int)Math.min(stack.stackSize,needed-total);
                reduce(p.inventory.mainInventory,i,take);total+=take;
            }
            if(total>0) {
                progress().add(p.getUniqueID(),q.id,t.id,total,t.count);
                p.inventory.markDirty();p.inventoryContainer.detectAndSendChanges();
            }
            return total;
        }
        throw new IllegalArgumentException("Unknown task");
    }
    public boolean finish(EntityPlayerMP p,QuestCore.Quest q) {
        long start=QuestTimings.begin();
        try {
            if(!check(p,q,true))return false;
            autoClaim(p,q);
            return true;
        } finally {QuestTimings.end("finish",start);}
    }
    /** Completes only persisted/latched requirements; never invents an offline inventory or XP balance. */
    public boolean finishStored(UUID player,QuestCore.Quest quest,long worldTime) {
        if(!active(player,quest)) return false; List<QuestCore.Task> ready=new ArrayList<QuestCore.Task>();
        for(QuestCore.Task task:quest.tasks) {
            boolean complete=storedTask(player,quest,task);
            if(quest.anyTask) { if(complete) { ready.add(task); break; } }
            else { if(!complete) return false; ready.add(task); }
        }
        if(quest.anyTask && !quest.tasks.isEmpty() && ready.isEmpty()) return false;
        for(QuestCore.Task task:ready) progress().markTask(player,quest.id,task.id);
        progress().timestamp(player,quest.id,worldTime); progress().complete(player,quest.id);MinecraftServer server=MinecraftServer.getServer();if(server!=null)for(Object raw:server.getConfigurationManager().playerEntityList){EntityPlayerMP recipient=(EntityPlayerMP)raw;if(progress().group(recipient.getUniqueID()).equals(progress().group(player))){completionNotifications(recipient,quest);break;}}return true;
    }
    public void completionNotifications(EntityPlayerMP actor,QuestCore.Quest quest){
        List<EntityPlayerMP> recipients=new ArrayList<EntityPlayerMP>();MinecraftServer server=MinecraftServer.getServer();if(server==null)recipients.add(actor);else for(Object raw:server.getConfigurationManager().playerEntityList){EntityPlayerMP player=(EntityPlayerMP)raw;if(progress().group(actor.getUniqueID()).equals(progress().group(player.getUniqueID())))recipients.add(player);}
        QuestCore.Chapter chapter=index().chapters.get(quest.chapter);
        QuestTeamView team=teamView(actor.getUniqueID());
        boolean chapterDone=chapter!=null && team.complete(chapter.id),fileDone=team.complete("");
        for(EntityPlayerMP recipient:recipients){if(!quest.disableToast)QuestNetwork.completion(recipient,"quest",quest.title,quest.icon,quest.iconMeta,quest.iconNbt,quest);if(chapterDone && !chapter.disableToast)QuestNetwork.completion(recipient,"chapter",chapter.title,chapter.icon.isEmpty()?"minecraft:book":chapter.icon,chapter.iconMeta,chapter.iconNbt,null);if((chapter==null || chapterDone) && fileDone && !book.disableToast)QuestNetwork.completion(recipient,"file",book.title,book.icon.isEmpty()?"minecraft:book":book.icon,book.iconMeta,book.iconNbt,null);}
    }
    private boolean storedTask(UUID player,QuestCore.Quest quest,QuestCore.Task task) {
        if(task.sticky && progress().taskDone(player,quest.id,task.id)) return true;
        long count=progress().value(player,quest.id,task.id);
        switch(task.type) {
            case "check": return !task.manual || count>=task.count;
            case "item": return (task.consume || task.craftingOnly) && count>=task.count;
            case "kill": if(count==0) count=progress().kills(player,quest.id,quest.tasks.indexOf(task)); return count>=task.count;
            case "interaction": case "energy": case "ic2_energy": case "botania_mana": case "buildcraft_mj": case "fluid": case "custom": return count>=task.count;
            case "gamestage": return progress().stage(player,task.target);
            case "skill": return progress().skill(player,task.target)>=task.count;
            default: return false;
        }
    }
    public static void give(EntityPlayerMP player, ItemStack stack) {
        if (!player.inventory.addItemStackToInventory(stack)) player.dropPlayerItemWithRandomChoice(stack,false);
    }
    private void flatten(QuestCore.Reward r,Iterator<Integer> choices,Random random,List<QuestCore.Reward> out,int[] budget,int depth) {
        if(depth>32 || ++budget[0]>4096) throw new IllegalArgumentException("Reward expansion exceeds safe limit");
        if(r.type.equals("choice")) {
            if(!choices.hasNext()) throw new IllegalArgumentException("Choose a reward option (zero-based index)");
            int index=choices.next(); if(index<0 || index>=QuestCore.rewardOptions(book,r).size()) throw new IllegalArgumentException("Invalid reward choice");
            flatten(QuestCore.rewardOptions(book,r).get(index),choices,random,out,budget,depth+1); return;
        }
        if(!r.type.equals("loot") && !r.type.equals("random")) { out.add(r); return; }
        QuestCore.LootSettings settings=r.type.equals("loot")?book.lootSettings.get(r.target):null;
        List<QuestCore.Reward> options=r.type.equals("loot")?book.lootTables.get(r.target):QuestCore.rewardOptions(book,r);
        int empty=settings==null?0:settings.emptyWeight,rolls=settings==null?1:settings.rolls,total=empty;
        for(QuestCore.Reward o:options) total=Math.addExact(total,o.weight);
        if(total<=0)return;
        for(int roll=0;roll<rolls;roll++) {
            int pick=random.nextInt(total); if(pick<empty) continue; pick-=empty;
            for(QuestCore.Reward o:options) { pick-=o.weight; if(pick<0) { flatten(o,choices,random,out,budget,depth+1); break; } }
        }
    }
    public void claim(EntityPlayerMP p, QuestCore.Quest q, List<Integer> choices) { claim(p,q,choices,null); }
    public void claim(EntityPlayerMP p, QuestCore.Quest q, List<Integer> choices,java.util.function.Consumer<ItemStack> itemSink) { claim(p,q,choices,itemSink,false); }
    private boolean hasChoice(QuestCore.Reward reward) { return hasChoice(reward,new HashSet<String>()); }
    private boolean hasChoice(QuestCore.Reward reward,Set<String> tables) {
        if(reward.type.equals("choice")) return true;
        for(QuestCore.Reward option:QuestCore.rewardOptions(book,reward)) if(hasChoice(option,tables)) return true;
        if(reward.type.equals("loot") && tables.add(reward.target)) {
            List<QuestCore.Reward> entries=book.lootTables.get(reward.target);
            if(entries!=null) for(QuestCore.Reward entry:entries) if(hasChoice(entry,tables)) return true;
        }
        return false;
    }
    public int claimAll(EntityPlayerMP player){
        int claimed=0;UUID id=player.getUniqueID();for(QuestCore.Quest q:book.quests){if(!progress().isCompleted(id,q.id))continue;
            for(int i=0;i<q.rewards.size();i++){QuestCore.Reward root=q.rewards.get(i);if(hasChoice(root) || progress().rewardClaimed(id,q.id,rewardId(root,i),individual(q,root)))continue;
                claimReward(player,q,rewardId(root,i),Collections.<Integer>emptyList());claimed++;
            }
        }return claimed;
    }
    public void autoClaim(EntityPlayerMP p,QuestCore.Quest q) {
        long start=QuestTimings.begin();
        try {
            if(!progress().isCompleted(p.getUniqueID(),q.id) || claimed(p.getUniqueID(),q)) return;
            claim(p,q,Collections.<Integer>emptyList(),null,true);
        } finally {QuestTimings.end("autoClaim",start);}
    }
    public void validateCollectorReward(QuestCore.Quest quest,String reward) {
        if(reward==null) throw new IllegalArgumentException("Invalid collector reward");
        if(reward.isEmpty()) return;
        for(int i=0;i<quest.rewards.size();i++) if(rewardId(quest.rewards.get(i),i).equals(reward) && quest.rewards.get(i).type.equals("item")) return;
        throw new IllegalArgumentException("Select an item reward ID");
    }
    public boolean collect(EntityPlayerMP player,QuestCore.Quest quest,String reward,java.util.function.Predicate<List<ItemStack>> capacity,java.util.function.Consumer<ItemStack> sink) {
        validateCollectorReward(quest,reward);
        for(int i=0;i<quest.rewards.size();i++) {
            QuestCore.Reward root=quest.rewards.get(i); String id=rewardId(root,i);
            if(!root.type.equals("item") || !reward.isEmpty() && !id.equals(reward) || progress().rewardClaimed(player.getUniqueID(),quest.id,id,individual(quest,root))) continue;
            claim(player,quest,Collections.<Integer>emptyList(),sink,false,id,capacity); return true;
        }
        return false;
    }
    public boolean collectStored(UUID owner,QuestCore.Quest quest,String reward,Random random,java.util.function.Predicate<List<ItemStack>> capacity,java.util.function.Consumer<ItemStack> sink) {
        validateCollectorReward(quest,reward);
        if(!progress().isCompleted(owner,quest.id)) return false;
        for(int i=0;i<quest.rewards.size();i++) {
            QuestCore.Reward root=quest.rewards.get(i); String id=rewardId(root,i);
            if(!root.type.equals("item") || root.onlyOne || !reward.isEmpty() && !id.equals(reward) || progress().rewardClaimed(owner,quest.id,id,individual(quest,root))) continue;
            if(item(root.item)==null) continue;
            validateReward(root); ItemStack maximum=new ItemStack(requiredItem(root.item),root.count+root.randomBonus,root.meta); maximum.setTagCompound(tag(root.nbt));
            if(maximum.getMaxStackSize()<1 || !capacity.test(Collections.singletonList(maximum))) return false;
            progress().claimReward(owner,quest.id,id,individual(quest,root));
            boolean shared=true; for(QuestCore.Reward other:quest.rewards) shared&=!individual(quest,other);
            if(shared && claimed(owner,quest)) progress().claim(owner,quest.id);
            emitStoredItem(root,random,sink); QuestEvents.fire("reward_claimed",owner,quest.id,id); return true;
        }
        return false;
    }
    public static final int MAX_AUTOMATED_STACKS=512;
    private void emitStoredItem(QuestCore.Reward reward,Random random,java.util.function.Consumer<ItemStack> sink) {
        ItemStack prototype=new ItemStack(requiredItem(reward.item),1,reward.meta); prototype.setTagCompound(tag(reward.nbt));
        int remaining=reward.count+(reward.randomBonus>0?random.nextInt(reward.randomBonus+1):0),limit=Math.min(64,prototype.getMaxStackSize());
        if(limit<1) throw new IllegalArgumentException("Invalid reward stack limit");
        while(remaining>0) { ItemStack stack=prototype.copy(); stack.stackSize=Math.min(limit,remaining); sink.accept(stack); remaining-=stack.stackSize; }
    }
    private boolean lootNeedsPlayer(QuestCore.Reward reward,int depth,int[] budget) {
        if(depth>32 || ++budget[0]>4096) throw new IllegalArgumentException("Automated loot expansion exceeds limit");
        if(reward.type.equals("item")) return reward.onlyOne;
        if(!reward.type.equals("random") && !reward.type.equals("loot")) return true;
        List<QuestCore.Reward> options=reward.type.equals("loot")?book.lootTables.get(reward.target):QuestCore.rewardOptions(book,reward);
        if(options==null) throw new IllegalArgumentException("Unknown loot table");
        for(QuestCore.Reward option:options) if(lootNeedsPlayer(option,depth+1,budget)) return true;
        return false;
    }
    /** Rolls once into the block's persistent queue; live effects wait for an actual player. */
    public boolean openLootAutomated(UUID owner,EntityPlayerMP player,String table,ItemStack crate,Random random,java.util.function.Consumer<ItemStack> sink) {
        if(owner==null || crate==null || crate.stackSize<=0) return false;
        if(player!=null && !owner.equals(player.getUniqueID())) throw new IllegalArgumentException("Loot owner mismatch");
        table=QuestLoot.resolve(book,table); if(!book.lootTables.containsKey(table)) throw new IllegalArgumentException("Unknown loot table");
        QuestCore.Reward roll=new QuestCore.Reward(); roll.type="loot"; roll.target=table;
        if(player==null && lootNeedsPlayer(roll,0,new int[]{0})) return false;
        List<QuestCore.Reward> leaves=new ArrayList<QuestCore.Reward>(); flatten(roll,Collections.<Integer>emptyList().iterator(),random,leaves,new int[]{0},0);
        long stacks=0;
        for(QuestCore.Reward reward:leaves) {
            validateReward(reward);
            if(reward.type.equals("item") && item(reward.item)==null) return false;
            if(reward.type.equals("item")) {
                ItemStack prototype=new ItemStack(requiredItem(reward.item),1,reward.meta); prototype.setTagCompound(tag(reward.nbt)); int limit=Math.min(64,prototype.getMaxStackSize());
                if(limit<1) throw new IllegalArgumentException("Invalid reward stack limit");
                stacks+=(reward.count+reward.randomBonus+limit-1)/limit;
                if(stacks>MAX_AUTOMATED_STACKS) throw new IllegalArgumentException("Automated loot exceeds 512 pending stacks");
            }
        }
        if(player!=null) preflightRewardEffects(player,leaves);
        crate.stackSize--;
        if(player!=null) applyRewards(player,leaves,sink); else for(QuestCore.Reward reward:leaves) emitStoredItem(reward,random,sink);
        return true;
    }
    public void clickTask(EntityPlayerMP player,QuestCore.Quest quest,String id) {
        if(quest==null || !active(player,quest)) throw new IllegalArgumentException("Quest is locked or complete");
        for(QuestCore.Task task:quest.tasks) if(task.id.equals(id)) {
            if(task.type.equals("check") || task.type.equals("custom") && task.manual) confirm(player,quest,id);
            else if(task.consume && (task.type.equals("emc") || task.type.equals("item") && !task.craftingOnly)) submit(player,quest,id);
            detect(player,player.getUniqueID(),quest,null,null);
            if(finishStored(player.getUniqueID(),quest,player.worldObj.getTotalWorldTime())) { autoClaim(player,quest); return; }
            for(QuestCore.Task other:quest.tasks) if(other.consume) {
                if((other.type.equals("item") || other.type.equals("emc")) && counter(player,quest,other)<other.count) return;
                if(other.type.equals("xp") && !other.id.equals(id) && !progress().taskDone(player.getUniqueID(),quest.id,other.id)) return;
            }
            finish(player,quest);
            return;
        }
        throw new IllegalArgumentException("Unknown task");
    }
    public void claimReward(EntityPlayerMP player,QuestCore.Quest quest,String root,List<Integer> choices) {
        if(quest==null || root==null || root.isEmpty()) throw new IllegalArgumentException("Unknown reward");
        boolean found=false;
        for(int i=0;i<quest.rewards.size();i++) { QuestCore.Reward reward=quest.rewards.get(i); if(rewardId(reward,i).equals(root)) {
            if(progress().rewardClaimed(player.getUniqueID(),quest.id,root,individual(quest,reward))) throw new IllegalArgumentException("Reward unavailable");
            found=true; break;
        } }
        if(!found) throw new IllegalArgumentException("Unknown reward");
        claim(player,quest,choices,null,false,root,null);
    }
    private void claim(EntityPlayerMP p,QuestCore.Quest q,List<Integer> choices,java.util.function.Consumer<ItemStack> itemSink,boolean automatic) {
        claim(p,q,choices,itemSink,automatic,null,null);
    }
    private void claim(EntityPlayerMP p,QuestCore.Quest q,List<Integer> choices,java.util.function.Consumer<ItemStack> itemSink,boolean automatic,String rootId,java.util.function.Predicate<List<ItemStack>> capacity) {
        QuestProgress data=progress(); UUID id=p.getUniqueID();
        if (!data.isCompleted(id,q.id) || claimed(id,q)) throw new IllegalArgumentException("Reward unavailable");
        List<QuestCore.Reward> leaves=new ArrayList<QuestCore.Reward>(); Iterator<Integer> selected=choices.iterator();
        List<Integer> pending=new ArrayList<Integer>();Set<Integer> silentRewards=new HashSet<Integer>(); boolean allShared=true; int[] budget={0};
        for(int i=0;i<q.rewards.size();i++) {
            QuestCore.Reward r=q.rewards.get(i); boolean personal=individual(q,r); allShared&=!personal;
            if(rootId!=null && !rootId.equals(rewardId(r,i))) continue;
            if(data.rewardClaimed(id,q.id,rewardId(r,i),personal)) continue;
            if(automatic && (!(r.auto.equals("enabled") || r.auto.equals("no_toast") || r.auto.equals("invisible") || r.auto.equals("inherit") && (q.autoClaim || !book.defaultAutoClaim.equals("disabled"))) || hasChoice(r))) continue;
            List<QuestCore.Reward> expanded=new ArrayList<QuestCore.Reward>(); flatten(r,selected,p.getRNG(),expanded,budget,0);
            if(automatic && expanded.stream().anyMatch(leaf->leaf.type.equals("item") && item(leaf.item)==null)) continue;
            String auto=r.auto.equals("inherit")?(q.autoClaim?"enabled":book.defaultAutoClaim):r.auto;if(automatic && (auto.equals("no_toast") || auto.equals("invisible")))for(int n=leaves.size();n<leaves.size()+expanded.size();n++)silentRewards.add(n);
            pending.add(i); leaves.addAll(expanded);
        }
        if(automatic && pending.isEmpty() && !(q.rewards.isEmpty() && q.autoClaim)) return;
        if(selected.hasNext()) throw new IllegalArgumentException("Too many reward choices");
        for(QuestCore.Reward r:leaves) validateReward(r);
        if(capacity!=null) {
            List<ItemStack> maximum=new ArrayList<ItemStack>();
            for(QuestCore.Reward reward:leaves) {
                if(!reward.type.equals("item")) throw new IllegalArgumentException("Collector accepts item rewards only");
                ItemStack stack=new ItemStack(requiredItem(reward.item),Math.addExact(reward.count,reward.randomBonus),reward.meta); stack.setTagCompound(tag(reward.nbt));
                boolean exists=false; if(reward.onlyOne) for(ItemStack owned:p.inventory.mainInventory) if(owned!=null && owned.isItemEqual(stack) && ItemStack.areItemStackTagsEqual(owned,stack)) exists=true;
                if(!exists) maximum.add(stack);
            }
            if(!capacity.test(maximum)) throw new IllegalArgumentException("Reward collector is full");
        }
        preflightRewardEffects(p,leaves);
        for(int index:pending) { QuestCore.Reward r=q.rewards.get(index); data.claimReward(id,q.id,rewardId(r,index),individual(q,r)); }
        if(allShared && (rootId==null || claimed(id,q)) && (!automatic || pending.size()>0 && claimed(id,q) || q.rewards.isEmpty() && q.autoClaim)) data.claim(id,q.id);
        applyRewards(p,leaves,itemSink,silentRewards,q);
        for(int index:pending) QuestEvents.fire("reward_claimed",id,q.id,rewardId(q.rewards.get(index),index));
        if(q.autoRepeat) repeatAutomated(id,q,p.worldObj.getTotalWorldTime());
    }
    public long emergencyWait(EntityPlayerMP player) { return (progress().emergencyWait(player.getUniqueID(),player.worldObj.getTotalWorldTime(),QuestTimer.emergency(book))+19)/20; }
    public void emergency(EntityPlayerMP player) {
        if(book.emergencyItems.isEmpty()) throw new IllegalArgumentException("Emergency items are not configured");
        long wait=emergencyWait(player); if(wait>0) throw new IllegalArgumentException("Emergency items available in "+wait+" seconds");
        for(QuestCore.Reward reward:book.emergencyItems) validateReward(reward);
        preflightRewardEffects(player,book.emergencyItems);
        progress().emergency(player.getUniqueID(),player.worldObj.getTotalWorldTime()); applyRewards(player,book.emergencyItems,null);
    }
    public void pin(UUID player,String questId) {
        QuestCore.Quest quest=quests.get(questId); if(quest==null || !visible(player,quest)) throw new IllegalArgumentException("Quest is not visible");
        List<String> pinned=new ArrayList<String>(); for(String old:progress().pins(player)) if(quests.containsKey(old) && visible(player,quests.get(old))) pinned.add(old);
        if(!pinned.remove(questId)) pinned.add(questId); progress().pins(player,pinned);
    }
    public String clickCommand(UUID player,String questId) {return clickCommand(player,questId,false);}
    public String clickCommand(UUID player,String questId,boolean editor) {
        String action;
        if(questId.startsWith("image:")){String[] parts=questId.substring(6).split(":",2);QuestCore.Chapter chapter=parts.length==2?QuestPresentation.chapter(book,parts[0]):null;if(chapter==null || !editor && !QuestPresentation.visibleChapter(book,chapter.id))throw new IllegalArgumentException("Image action is not visible");int index;try{index=Integer.parseInt(parts[1]);}catch(NumberFormatException invalid){throw new IllegalArgumentException("Unknown image");}if(index<0 || index>=chapter.images.size() || chapter.images.get(index).dev && !editor)throw new IllegalArgumentException("Image action is not visible");action=chapter.images.get(index).click;}
        else{QuestCore.Quest quest=quests.get(questId);if(quest==null || !visible(player,quest))throw new IllegalArgumentException("Quest action is not visible");action=quest.customClick;}
        QuestClick click=new QuestClick(action); if(!click.type.equals("command")) throw new IllegalArgumentException("Quest has no command action");
        return click.value.startsWith("/")?click.value:"/"+click.value;
    }
    public void openLoot(EntityPlayerMP p,String table,ItemStack crate) {
        table=QuestLoot.resolve(book,table);
        if(!book.lootTables.containsKey(table)) throw new IllegalArgumentException("Unknown loot table");
        QuestCore.Reward roll=new QuestCore.Reward(); roll.type="loot"; roll.target=table;
        List<QuestCore.Reward> leaves=new ArrayList<QuestCore.Reward>();
        flatten(roll,Collections.<Integer>emptyList().iterator(),p.getRNG(),leaves,new int[]{0},0);
        for(QuestCore.Reward r:leaves) validateReward(r);
        preflightRewardEffects(p,leaves);
        if(crate.stackSize<=0) throw new IllegalArgumentException("Empty crate stack");
        crate.stackSize--; applyRewards(p,leaves,null);
    }
    private void preflightRewardEffects(EntityPlayerMP player,List<QuestCore.Reward> leaves) {
        Map<String,Integer> levels=new HashMap<String,Integer>(),factions=new HashMap<String,Integer>();
        for(QuestCore.Reward reward:leaves) {
            if(reward.type.equals("item")) requiredItem(reward.item);
            if(reward.type.startsWith("npc_")) QuestNPCs.preflight(reward);
            if(reward.type.equals("skill")) {
                int old=levels.containsKey(reward.target)?levels.get(reward.target):progress().skill(player.getUniqueID(),reward.target);
                levels.put(reward.target,reward.add?Math.addExact(old,reward.points):reward.points);
            } else if(reward.type.equals("npc_faction")) {
                int old=factions.containsKey(reward.target)?factions.get(reward.target):QuestNPCs.points(player,reward.target);
                factions.put(reward.target,Math.addExact(old,reward.add?reward.points:-reward.points));
            }
        }
    }
    private void applyRewards(EntityPlayerMP p,List<QuestCore.Reward> leaves,java.util.function.Consumer<ItemStack> itemSink){applyRewards(p,leaves,itemSink,Collections.<Integer>emptySet());}
    private void applyRewards(EntityPlayerMP p,List<QuestCore.Reward> leaves,java.util.function.Consumer<ItemStack> itemSink,Set<Integer> silentRewards){applyRewards(p,leaves,itemSink,silentRewards,null);}
    private void applyRewards(EntityPlayerMP p,List<QuestCore.Reward> leaves,java.util.function.Consumer<ItemStack> itemSink,Set<Integer> silentRewards,QuestCore.Quest questContext) {
        UUID id=p.getUniqueID();
        for(int index=0;index<leaves.size();index++) {QuestCore.Reward r=leaves.get(index);boolean notify=!silentRewards.contains(index); boolean delivered=true;int deliveredCount=r.count;switch(r.type) {
            case "item":
                Item reward=requiredItem(r.item); ItemStack prototype=new ItemStack(reward,1,r.meta); prototype.setTagCompound(tag(r.nbt));
                boolean exists=false; for(ItemStack stack:p.inventory.mainInventory) if(stack!=null && stack.isItemEqual(prototype) && ItemStack.areItemStackTagsEqual(stack,prototype)) exists=true;
                if(r.onlyOne && exists){delivered=false;break;}
                int remaining=r.count+(r.randomBonus>0?p.getRNG().nextInt(r.randomBonus+1):0);deliveredCount=remaining;
                while(remaining>0) { int count=Math.min(remaining,Math.min(64,prototype.getMaxStackSize())); ItemStack stack=new ItemStack(reward,count,r.meta); stack.setTagCompound(tag(r.nbt)); if(itemSink==null) give(p,stack); else itemSink.accept(stack); remaining-=count; } break;
            case "gamestage": progress().stage(id,r.target,!r.remove); break;
            case "skill": progress().skill(id,r.target,r.add?Math.addExact(progress().skill(id,r.target),r.points):r.points); break;
            case "npc_quest": case "npc_faction": case "npc_mail": QuestNPCs.grant(p,r); break;
            case "xp": p.addExperience(r.count); break;
            case "xp_levels": p.addExperienceLevel(r.count); break;
            case "command":
                String command=rewardCommand(p,r,questContext);
                MinecraftServer.getServer().getCommandManager().executeCommand(r.asPlayer?p:MinecraftServer.getServer(),command); break;
            case "achievement": if(r.criterion.isEmpty() || r.criterion.equals("done"))grantAchievement(p,(Achievement)stat(r.target,true),new HashSet<Achievement>());else delivered=false;break;
            case "toast": if(notify)QuestNetwork.toast(p,r.title.isEmpty()?(r.target==null?"":r.target):r.title,r.description.isEmpty()?r.text:r.description,r.icon.isEmpty()?(r.item==null?"minecraft:book":r.item):r.icon,r.icon.isEmpty()?r.meta:r.iconMeta,r.icon.isEmpty()?r.nbt:r.iconNbt);break;
            case "custom": if(r.target!=null && !r.target.isEmpty())QuestHooks.REWARDS.get(r.target).grant(p,r);net.minecraftforge.common.MinecraftForge.EVENT_BUS.post(new QuestCustomRewardEvent(r,p,notify));QuestEvents.fire("custom_reward",p.getUniqueID(),"",r.id==null?"":r.id);break;
            default: throw new IllegalStateException("Unexpected flattened reward");
        }
        if(delivered && itemSink==null && notify)QuestNetwork.rewardToast(p,r,deliveredCount);
        }
        p.inventoryContainer.detectAndSendChanges();
    }
    public String rewardCommand(EntityPlayerMP player,QuestCore.Reward reward,QuestCore.Quest quest){
        String name=player.getCommandSenderName(),team=progress().team(player.getUniqueID());if(team.isEmpty())team=name;
        String x=Integer.toString(MathHelper.floor_double(player.posX)),y=Integer.toString(MathHelper.floor_double(player.posY)),z=Integer.toString(MathHelper.floor_double(player.posZ));
        String command=reward.target.replace("{player}",name).replace("{uuid}",player.getUniqueID().toString()).replace("{x}",x).replace("{y}",y).replace("{z}",z);
        command=command.replace("@team",team).replace("@p",name).replace("@x",x).replace("@y",y).replace("@z",z);if(quest!=null)command=command.replace("@quest",quest.id).replace("@chapter",quest.chapter);
        return command.startsWith("/")?command.substring(1):command;
    }
    private void grantAchievement(EntityPlayerMP p, Achievement a, Set<Achievement> visited) {
        if(!visited.add(a)) return;
        if(a.parentAchievement!=null) grantAchievement(p,a.parentAchievement,visited);
        p.triggerAchievement(a);
    }
    public void repeat(EntityPlayerMP p,QuestCore.Quest q) {
        QuestProgress data=progress(); UUID id=p.getUniqueID();
        if(!q.repeatable || !claimed(id,q) || p.worldObj.getTotalWorldTime()-data.completedAt(id,q.id)<(long)q.cooldownSeconds*20)
            throw new IllegalArgumentException("Quest cannot be repeated yet");
        if(!data.team(id).isEmpty() && !data.leader(id)) throw new IllegalArgumentException("Only the team leader can repeat a quest");
        for(UUID member:data.members(id)) if(!claimed(member,q)) throw new IllegalArgumentException("Team members still have unclaimed rewards");
        resetRepeat(id,q);
    }
    public boolean repeatAutomated(UUID owner,QuestCore.Quest quest,long worldTime) {
        long start=QuestTimings.begin();
        try {return repeatIfReady(owner,quest,worldTime);}
        finally {QuestTimings.end("repeatAutomated",start);}
    }
    private boolean repeatIfReady(UUID owner,QuestCore.Quest quest,long worldTime) {
        QuestProgress data=progress();
        if(!quest.repeatable || !data.isCompleted(owner,quest.id) || !claimed(owner,quest) || worldTime-data.completedAt(owner,quest.id)<(long)quest.cooldownSeconds*20) return false;
        for(UUID member:data.members(owner)) if(!claimed(member,quest)) return false;
        resetRepeat(owner,quest); return true;
    }
    private void resetRepeat(UUID owner,QuestCore.Quest quest) {
        for(UUID member:progress().members(owner)) { Map<String,Integer> timers=lookTimers.get(member); if(timers!=null) timers.keySet().removeIf(key->key.startsWith(quest.id+":")); }
        progress().reset(owner,quest.id);
    }
    public static final class XP {
        public static int cap(int level) { return level>=30 ? 62+(level-30)*7 : level>=15 ? 17+(level-15)*3 : 17; }
        public static int base(int level) {
            if(level<0 || level>20000) throw new IllegalArgumentException("XP level outside supported range");
            long result=0; for(int i=0;i<level;i++) result+=cap(i);
            if(result>Integer.MAX_VALUE) throw new IllegalArgumentException("XP overflow"); return (int)result;
        }
        public static int total(int level,float fraction) { return Math.addExact(base(level),Math.min(cap(level)-1,Math.round(Math.max(0,Math.min(fraction,0.999999f))*cap(level)))); }
        public static int level(int points) { int level=0; while(points>=cap(level) && level<20000) { points-=cap(level); level++; } return level; }
        public static void set(EntityPlayerMP player,int points) {
            int level=level(points); player.experienceLevel=level; player.experienceTotal=points; player.experience=(float)(points-base(level))/cap(level);
        }
    }
}
