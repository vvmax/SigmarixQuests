package dev.sigmarix.quests;

import com.google.gson.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;

/** All world data is read on the server thread. No retained player or world objects. */
final class QuestViews {
    private final QuestSnapshotSync.Server sync=new QuestSnapshotSync.Server();
    private final Map<UUID,String> sessions=new HashMap<>();
    private QuestBookView book;
    private long revision=-1,roster,rankVersion=-1;
    private List<QuestNetwork.Rank> leaderboard;
    private QuestProgress source;
    private ExecutorService encoder;
    private Future<Encoded> encoding;
    private UUID sending;
    private QuestSnapshotSync.State detached;
    private String receipt;

    private static final class Encoded {
        final List<QuestNetwork.RequestChunk> chunks;
        final int length;
        final long serialization,compression,diff;
        Encoded(JsonObject json,String book,QuestSnapshotSync.State previous) {
            long start=System.nanoTime();
            QuestSnapshotSync.Frame frame=new QuestSnapshotSync.Frame();
            frame.sequence=previous==null?1:previous.sequence+1;
            if(previous!=null) {
                frame.delta=QuestJsonDelta.diff(previous.json,json);frame.base=previous.sequence;
            }
            diff=System.nanoTime()-start;
            String wire=previous!=null && frame.delta.changes.size()<=262144?QuestJson.WIRE.toJson(frame):null;
            if(wire==null || wire.length()>=previous.characters) {
                frame.full=json;frame.delta=null;frame.base=0;
                wire=QuestSnapshotSync.Server.full(frame,book);
            }
            length=frame.full==null?previous.characters:wire.length();
            long encoded=System.nanoTime();
            chunks=QuestNetwork.responseChunks(wire);
            serialization=encoded-start-diff;compression=System.nanoTime()-encoded;
        }
    }
    void start() {encoder=Executors.newSingleThreadExecutor(r->new Thread(r,"Sigmarix quest encoding"));}
    boolean busy(UUID id){return id.equals(sending);}
    boolean ready(UUID id){
        if(encoding==null)return true;
        QuestSnapshotSync.State state=sync.state(id);
        return !busy(id) && state!=null && state.revision==revision;
    }
    // An in-flight full baseline is read-only. No second update for this UUID is
    // rendered until it has been sent, or discarded if the recipient changed.
    void deliver(QuestService service,Map<UUID,EntityPlayerMP> online,Set<UUID> retry,Map<UUID,String> replies) {
        if(encoding==null || !encoding.isDone())return;
        EntityPlayerMP player=online.get(sending);
        try {
            if(player==null || sync.state(sending)!=detached)return;
            if(detached.editor!=player.canCommandSenderUseCommand(2,"quests.edit") || detached.revision!=service.revision ||
                !detached.group.equals(service.progress().group(sending)) || detached.version<service.progress().topology()) {
                refresh(sending);retry.add(sending);if(receipt!=null)replies.putIfAbsent(sending,receipt);return;
            }
            Encoded result=encoding.get();
            QuestTimings.record("worker.diff",result.diff,0);
            QuestTimings.record("worker.serialize",result.serialization,0);
            QuestTimings.record("worker.compress",result.compression,0);
            sync.size(detached,result.length);
            QuestNetwork.sendChunks(result.chunks,player);
        } catch(Exception failure) {
            refresh(sending);
            cpw.mods.fml.common.FMLLog.warning("Could not encode quest snapshot: %s",failure.toString());
            if(player!=null)QuestService.say(player,"Error: Quest snapshot failed");
        } finally {sending=null;encoding=null;detached=null;receipt=null;}
    }
    void clear(){
        if(encoder!=null)encoder.shutdownNow();
        encoder=null;encoding=null;sending=null;detached=null;receipt=null;
        sync.clear();sessions.clear();roster++;book=null;source=null;leaderboard=null;}
    void forget(UUID id){sync.forget(id);sessions.remove(id);roster++;}
    void refresh(UUID id){sync.forget(id);}
    boolean current(UUID id,long sequence) {
        QuestSnapshotSync.State state=sync.state(id);return state!=null && state.sequence==sequence;
    }
    boolean valid(UUID id,String session){return session!=null && session.equals(sessions.get(id));}
    void prepare(QuestService service) {
        if(book==null || revision!=service.revision) {
            book=service.definitions();
            revision=service.revision;leaderboard=null;
        }
    }
    JsonObject definition(QuestService service){prepare(service);return book.editor;}
    void published(QuestService service,QuestBookView prepared) {
        book=prepared;revision=service.revision;leaderboard=null;
    }
    boolean changed(QuestService service,EntityPlayerMP player) {
        QuestSnapshotSync.State state=sync.state(player.getUniqueID());
        // Eviction alone must not trigger an endless full-resync loop on busy servers.
        if(state==null)return false;
        QuestProgress data=service.progress();
        if(state.revision!=service.revision || state.roster!=roster || state.rankVersion!=data.rankVersion()
            || state.editor!=player.canCommandSenderUseCommand(2,"quests.edit")
            || state.json.get("emergencyWait").getAsLong()!=service.emergencyWait(player))return true;
        if(state.version==data.version())return false;
        if(data.groupChanged(state.group,state.version))return true;
        state.version=data.version();
        return false;
    }
    String render(QuestService service,EntityPlayerMP player,String message) {
        UUID id=player.getUniqueID(); QuestProgress data=service.progress();
        if(source!=null && source!=data)clear();
        source=data;
        boolean editor=player.canCommandSenderUseCommand(2,"quests.edit");
        QuestSnapshotSync.State old=sync.state(id);
        long wait=service.emergencyWait(player);
        if(message==null && old!=null && old.version==data.version() && old.revision==service.revision
            && old.roster==roster && old.editor==editor && wait==old.json.get("emergencyWait").getAsLong())return null;
        long collect=QuestTimings.begin();
        prepare(service);
        String group=data.group(id);
        Set<String> changed=old==null || old.editor!=editor || old.revision!=revision ||
            old.roster!=roster || !group.equals(old.group)?null:data.changedSince(group,old.version);
        QuestTeamView team=service.teamView(id);
        if(changed!=null && !changed.isEmpty()) {
            changed=service.index().affected(service,changed);
            if(!editor)for(String key:changed) {
                QuestCore.Quest q=service.quests.get(key);
                if(q!=null && book.visibilityChanged(old.json.getAsJsonObject("book"),q,team.rows.get(key))) {changed=null;break;}
            }
        }
        String wire;
        if(changed!=null) {
            QuestJsonDelta.Patch patch=new QuestJsonDelta.Patch();
            JsonObject target=old.json;
            JsonObject definition=target.getAsJsonObject("book");
            Set<String> chapters=new LinkedHashSet<>();
            for(String key:changed) {
                QuestCore.Quest q=service.quests.get(key);
                if(q==null) continue;
                service.index().ancestors(q.chapter,chapters);
                if(definition.getAsJsonObject("quests").has(key)) row(service,id,q,team.rows.get(key),target,patch);
            }
            for(String chapter:chapters)if(definition.getAsJsonObject("chapters").has(chapter)) {
                field(target,patch,"chapterStates",chapter,team.states.get(chapter));
                field(target,patch,"chapterPercentages",chapter,team.percentages.get(chapter));
            }
            if(old.rankVersion!=data.rankVersion()) field(target,patch,null,"leaderboard",ranks(service,data));
            field(target,patch,null,"emergencyWait",wait);
            if(message!=null)field(target,patch,null,"message",message);
            QuestTimings.end("collect.delta",collect);
            wire=sync.update(old,patch,message!=null);
        } else {
            QuestNetwork.Snapshot snapshot=new QuestNetwork.Snapshot();
            snapshot.profile=data.profile();snapshot.canEdit=editor;snapshot.revision=revision;
            snapshot.session=sessions.computeIfAbsent(id,k->UUID.randomUUID().toString());
            snapshot.message=message==null?"":message;snapshot.emergencyWait=wait;
            snapshot.team=data.teamName(id);snapshot.teamLeader=data.leader(id);snapshot.teamColor=data.teamColor(id);
            snapshot.autoPin=data.autoPin(id);snapshot.teamId=data.team(id);snapshot.teamModerator=data.moderator(id);
            snapshot.teamSettings=data.teamSettings(id);snapshot.teams=data.publicTeams(id);snapshot.teamPlayers=data.teamPlayers(id);
            Set<String> online=new HashSet<>();
            for(Object raw:MinecraftServer.getServer().getConfigurationManager().playerEntityList)
                online.add(((EntityPlayerMP)raw).getUniqueID().toString());
            for(QuestNetwork.TeamPlayer member:snapshot.teamPlayers)member.online=online.contains(member.id);
            for(UUID member:data.members(id))snapshot.teamMembers.add(playerName(member));
            for(UUID leader:data.invitations(id))snapshot.teamInvites.add(playerName(leader));
            snapshot.leaderboard=ranks(service,data);
            JsonObject definition=book.visible(editor,team);
            for(String pin:data.pins(id)) if(definition.getAsJsonObject("quests").has(pin) && service.visible(id,service.quests.get(pin)))snapshot.pinned.add(pin);
            for(Map.Entry<String,JsonElement> entry:definition.getAsJsonObject("chapters").entrySet()) {
                String key=entry.getKey();
                snapshot.chapterStates.put(key,team.states.get(key));snapshot.chapterPercentages.put(key,team.percentages.get(key));
            }
            JsonObject target=QuestService.JSON.toJsonTree(snapshot).getAsJsonObject();
            target.add("book",definition);
            for(Map.Entry<String,JsonElement> entry:definition.getAsJsonObject("quests").entrySet()) {
                String key=entry.getKey();
                row(service,id,service.quests.get(key),team.rows.get(key),target,null);
            }
            QuestTimings.end("collect.full",collect);
            long start=QuestTimings.begin();
            if((old==null || old.revision!=revision) && encoder!=null && encoding==null) {
                String encoded=book.serialized(definition);
                detached=sync.initial(id,target);if(old!=null)detached.sequence=old.sequence+1; sending=id;receipt=message;
                encoding=encoder.submit(()->new Encoded(target,encoded,old));
                wire=null;
            } else wire=sync.next(id,target,book);
            QuestTimings.end("diff+serialize",start);
        }
        QuestSnapshotSync.State state=sync.state(id);
        state.version=data.version();state.roster=roster;state.revision=revision;
        state.editor=editor;state.group=group;state.rankVersion=data.rankVersion();
        return wire;
    }
    private static void row(QuestService service,UUID id,QuestCore.Quest q,QuestTeamView.Row row,JsonObject target,QuestJsonDelta.Patch patch) {
        QuestProgress data=service.progress();
        boolean claimed=q.rewards.isEmpty()?data.claimed(id,q.id):true;
        for(QuestCore.Reward r:q.rewards) {
            boolean taken=data.rewardClaimed(id,q.id,r.id,service.individual(q,r));
            claimed&=taken;field(target,patch,"rewardStates",q.id+":"+r.id,taken);
        }
        field(target,patch,"percentages",q.id,row.percent);
        field(target,patch,"states",q.id,row.done?(claimed?"claimed":"complete"):row.unlocked?"available":"locked");
        for(int i=0;i<q.tasks.size();i++) {
            String key=q.id+":"+q.tasks.get(i).id;
            field(target,patch,"counters",key,row.counters[i]);field(target,patch,"taskStates",key,row.tasks[i]);
        }
    }
    private static void field(JsonObject target,QuestJsonDelta.Patch patch,String map,String key,Object value) {
        JsonObject parent=map==null?target:target.getAsJsonObject(map);
        JsonElement element=value instanceof Number?new JsonPrimitive((Number)value):value instanceof String?new JsonPrimitive((String)value):
            value instanceof Boolean?new JsonPrimitive((Boolean)value):QuestService.JSON.toJsonTree(value);
        if(patch!=null) {
            if(element.equals(parent.get(key)))return;
            QuestJsonDelta.Change change=new QuestJsonDelta.Change();
            if(map!=null)change.path.add(map);
            change.path.add(key);change.value=element;patch.changes.add(change);
        }
        parent.add(key,element);
    }
    private List<QuestNetwork.Rank> ranks(QuestService service,QuestProgress data) {
        if(leaderboard==null || rankVersion!=data.rankVersion()) {
            leaderboard=data.leaderboard(service.quests.keySet());
            for(QuestNetwork.Rank rank:leaderboard) try { rank.name=playerName(UUID.fromString(rank.name)); } catch(IllegalArgumentException teamName) {}
            rankVersion=data.rankVersion();
        }
        return leaderboard;
    }
    private static String playerName(UUID id) {
        com.mojang.authlib.GameProfile profile=MinecraftServer.getServer().func_152358_ax().func_152652_a(id);
        return profile==null || profile.getName()==null?id.toString():profile.getName();
    }
}
