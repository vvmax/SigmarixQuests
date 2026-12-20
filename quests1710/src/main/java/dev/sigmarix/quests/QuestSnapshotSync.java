package dev.sigmarix.quests;

import com.google.gson.*;
import java.util.*;

/** Per-viewer baselines contain only that viewer's already redacted snapshot. */
public final class QuestSnapshotSync {
    public static final class Frame {
        public boolean syncFrame=true;
        public long sequence,base;
        public JsonObject full;
        public QuestJsonDelta.Patch delta;
    }
    private static JsonObject normalize(QuestNetwork.Snapshot snapshot) {
        JsonObject result=QuestService.JSON.toJsonTree(snapshot).getAsJsonObject();
        QuestJsonDelta.normalizeBook(result.getAsJsonObject("book"));return result;
    }
    static final class State {
        long sequence,version,roster,rankVersion;
        JsonObject json;
        int characters;
        boolean editor;
        long revision;
        String group;
    }
    public static final class Server {
        private final LinkedHashMap<UUID,State> viewers=new LinkedHashMap<UUID,State>(16,.75F,true);
        public void forget(UUID id) { viewers.remove(id); }
        public void clear() { viewers.clear(); }
        State state(UUID id) {return viewers.get(id);}
        public String next(UUID id,QuestNetwork.Snapshot snapshot) {return next(id,normalize(snapshot));}
        String next(UUID id,JsonObject next) {return next(id,next,null);}
        String next(UUID id,JsonObject next,QuestBookView book) {
            State previous=viewers.get(id);
            Frame frame=new Frame();
            frame.sequence=previous==null?1:previous.sequence+1;
            String wire=null;
            if(previous!=null) {
                long start=QuestTimings.begin();
                frame.base=previous.sequence;frame.delta=QuestJsonDelta.diff(previous.json,next);
                QuestTimings.end("diff",start);
                if(frame.delta.changes.size()<=262144) {
                    String delta=frameJson(frame);
                    if(delta.length()<previous.characters) wire=delta;
                }
            }
            if(wire==null) {
                frame.full=next;frame.base=0;frame.delta=null;
                wire=full(frame,book==null?null:book.serialized(next.getAsJsonObject("book")));
            }
            State state=new State();state.sequence=frame.sequence;state.json=next;
            state.characters=frame.full==null?previous.characters+wire.length():wire.length();
            viewers.put(id,state);trim();return wire;
        }
        // The book is normalized and redacted before caching. The generated envelope
        // has a single full field, whose final member is the already encoded book.
        static String full(Frame frame,String encodedBook) {
            if(encodedBook==null)return QuestJson.WIRE.toJson(frame);
            JsonObject fields=QuestJsonDelta.shallow(frame.full);
            fields.remove("book");
            String dynamic=QuestJson.WIRE.toJson(fields);
            return new StringBuilder(dynamic.length()+encodedBook.length()+72)
                .append("{\"syncFrame\":true,\"sequence\":").append(frame.sequence)
                .append(",\"base\":0,\"full\":").append(dynamic,0,dynamic.length()-1)
                .append(",\"book\":").append(encodedBook).append("}}").toString();
        }
        State initial(UUID id,JsonObject json) {
            State state=new State();state.sequence=1;state.json=json;
            state.characters=QuestNetwork.MAX_BYTES;
            viewers.put(id,state);trim();return state;
        }
        void size(State state,int length){state.characters=length;trim();}
        private void trim() {
            long retained=0;for(State value:viewers.values())retained+=value.characters;
            Iterator<Map.Entry<UUID,State>> it=viewers.entrySet().iterator();
            while((retained>2L*QuestNetwork.MAX_BYTES || viewers.size()>16) && viewers.size()>1) { State old=it.next().getValue();retained-=old.characters;it.remove(); }
        }
        // Only per-viewer dynamic fields are mutable. Book trees are shared and read-only.
        String update(State state,QuestJsonDelta.Patch patch,boolean reply) {
            if(patch.changes.isEmpty() && !reply)return null;
            Frame frame=new Frame();frame.base=state.sequence;frame.sequence=state.sequence+1;frame.delta=patch;
            String wire=patch.changes.size()>262144?null:frameJson(frame);
            if(wire==null || wire.length()>=state.characters) {
                frame.full=state.json;frame.delta=null;frame.base=0;wire=frameJson(frame);
                state.characters=wire.length();
            }
            state.sequence=frame.sequence;
            return wire;
        }
        private String frameJson(Frame frame) {
            long started=QuestTimings.begin();
            try { return QuestJson.WIRE.toJson(frame); }
            finally { QuestTimings.end("serialize",started); }
        }
    }
    public static final class Client {
        private JsonObject baseline;private long sequence;
        private QuestCore.Book book;
        public long sequence(){return sequence;}
        public void clear() { baseline=null;book=null;sequence=0; }
        public QuestNetwork.Snapshot receive(Frame frame) {
            if(frame==null || !frame.syncFrame || frame.sequence<=0)throw new IllegalArgumentException("Invalid quest sync frame");
            JsonObject next;
            if(frame.full!=null && frame.delta==null)next=frame.full;
            else {
                if(frame.full!=null || baseline==null || frame.base!=sequence || frame.sequence!=sequence+1)throw new IllegalArgumentException("Quest sync baseline unavailable");
                next=QuestJsonDelta.apply(baseline,frame.delta);
            }
            JsonObject restored=QuestJsonDelta.shallow(next);
            JsonObject definition=restored.remove("book").getAsJsonObject();
            boolean same=baseline!=null && baseline.get("book")==definition && book!=null;
            if(!same) restored.add("book",QuestJsonDelta.restoreBook(QuestJsonDelta.shallow(definition)));
            QuestNetwork.Snapshot snapshot=QuestService.JSON.fromJson(restored,QuestNetwork.Snapshot.class);
            if(same) snapshot.book=book; else book=snapshot.book;
            if(snapshot.book==null)throw new IllegalArgumentException("Missing quest sync book");
            baseline=next;sequence=frame.sequence;return snapshot;
        }
        public QuestNetwork.Action save(QuestNetwork.Action action) {
            if(action.book==null || baseline==null || action.revision!=baseline.get("revision").getAsLong())return action;
            QuestJsonDelta.Patch patch=QuestJsonDelta.diff(baseline.getAsJsonObject("book"),QuestJsonDelta.book(action.book));
            if(patch.changes.size()>262144 || QuestService.JSON.toJson(patch).length()>=QuestService.JSON.toJson(action.book).length())return action;
            QuestNetwork.Action wire=new QuestNetwork.Action();
            wire.action=action.action;wire.revision=action.revision;wire.request=action.request;
            wire.sequence=action.sequence;wire.session=action.session;
            wire.book=null;wire.bookDelta=patch;return wire;
        }
    }
}
