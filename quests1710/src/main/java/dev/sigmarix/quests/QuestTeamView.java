package dev.sigmarix.quests;

import java.util.*;

/** Only shared progression lives here. Visibility, claims, pins and permissions are viewer-specific. */
final class QuestTeamView {
    static final class Row {
        boolean done,unlocked,started,incomplete;
        int percent;
        long[] counters;
        boolean[] tasks,marked;
    }
    final Map<String,Row> rows=new HashMap<>();
    final Map<String,Integer> percentages=new HashMap<>();
    final Map<String,String> states=new HashMap<>();
    private final Set<QuestCore.Quest> running=new LinkedHashSet<>(),automated=new LinkedHashSet<>();
    private QuestCore.Quest[] active,periodic;
    QuestCore.Quest[] running(){
        if(active==null)active=running.toArray(new QuestCore.Quest[running.size()]);
        return active;
    }
    QuestCore.Quest[] periodic(){
        if(periodic==null)periodic=automated.toArray(new QuestCore.Quest[automated.size()]);
        return periodic;
    }
    private final Map<String,Integer> remaining=new HashMap<>();
    boolean complete(String chapter){return remaining.getOrDefault(chapter,0)==0;}
    private long version=-1;
    private final QuestService service;
    private final QuestIndex index;
    private final String group;
    QuestTeamView(QuestService service,QuestIndex index,String group) {
        this.service=service;this.index=index;this.group=group;
    }
    void refresh(UUID id) {
        QuestProgress data=service.progress();
        if(version==data.version())return;
        Set<String> changed=data.changedSince(group,version);
        Set<String> chapters=new LinkedHashSet<>();
        if(changed==null) {
            running.clear();automated.clear();active=null;periodic=null;
            for(QuestCore.Quest q:service.quests.values()) row(id,data,q);
            chapters.addAll(index.chapters.keySet());
        } else if(!changed.isEmpty()) {
            for(String key:index.affected(service,changed)) {
                QuestCore.Quest q=service.quests.get(key);
                if(q!=null) {row(id,data,q);index.ancestors(q.chapter,chapters);}
            }
        }
        for(String chapter:chapters)percentages.remove(chapter);
        for(String chapter:chapters)chapter(index.chapters.get(chapter));
        version=data.version();
    }
    private void row(UUID id,QuestProgress data,QuestCore.Quest q) {
        Row row=rows.computeIfAbsent(q.id,key->new Row());
        row.done=data.isCompleted(id,q.id);
        row.unlocked=row.done || q.dependencies.isEmpty() || service.unlocked(id,q);
        row.started=row.done || data.started(id,q.id);
        int n=q.tasks.size();
        if(row.counters==null || n!=row.counters.length) {row.counters=new long[n];row.tasks=new boolean[n];row.marked=new boolean[n];}
        int sum=0;boolean any=false,poll=false;
        for(int i=0;i<n;i++) {
            QuestCore.Task t=q.tasks.get(i);
            long count=data.value(id,q.id,t.id);
            boolean marked=data.taskDone(id,q.id,t.id);
            boolean done=marked || count>=t.count || !q.anyTask && row.done;
            if(count==0 && "kill".equals(t.type))count=data.kills(id,q.id,i);
            row.counters[i]=count;row.tasks[i]=done;row.marked[i]=marked;
            int percent=done || count>=t.count?100:count<=0?0:Math.max(1,(int)(count*100D/t.count));
            sum+=percent;any|=percent==100;
            poll|=t.sticky && !marked;
        }
        row.percent=row.done?100:!row.unlocked?0:n==0?100:q.anyTask && n>1?(any?100:0):mean(sum,n);
        boolean incomplete=QuestCore.required(q) && !row.done && (n==0 || (q.anyTask?!any:sum!=n*100));
        if(incomplete!=row.incomplete) {
            row.incomplete=incomplete;
            int delta=incomplete?1:-1;
            remaining.merge("",delta,Integer::sum);
            QuestCore.Chapter c=index.chapters.get(q.chapter);
            while(c!=null){remaining.merge(c.id,delta,Integer::sum);c=index.chapters.get(c.parent);}
        }
        if(poll && row.unlocked && !row.done?running.add(q):running.remove(q))active=null;
        boolean automate=row.done?(q.autoRepeat || index.autoRewards.contains(q) && !data.claimed(id,q.id)):row.unlocked && q.autoComplete;
        if(automate?automated.add(q):automated.remove(q))periodic=null;
    }
    private static int mean(long sum,int count){return count==0?100:sum<=0?0:Math.max(1,(int)(sum/count));}
    private void chapter(QuestCore.Chapter c) {
        if(c==null || percentages.containsKey(c.id))return;
        long sum=0; int count=0;boolean started=false,complete=true;
        for(QuestCore.Quest q:index.required.getOrDefault(c.id,Collections.emptyList())) {
            Row row=rows.get(q.id);sum+=row.percent;count++;started|=row.started;complete&=row.done;
        }
        for(QuestCore.Chapter child:index.children.getOrDefault(c.id,Collections.emptyList())) {
            chapter(child);
            String state=states.get(child.id);
            sum+=percentages.get(child.id);count++;started|=!"not_started".equals(state);complete&="complete".equals(state);
        }
        states.put(c.id,c.alwaysInvisible || complete?"complete":started?"started":"not_started");
        percentages.put(c.id,c.alwaysInvisible?100:mean(sum,count));
    }
}
