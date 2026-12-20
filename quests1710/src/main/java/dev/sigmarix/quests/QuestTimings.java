package dev.sigmarix.quests;

import java.util.*;
import cpw.mods.fml.common.FMLLog;

/** Optional server-thread timings. Durations are inclusive and must not be added together. */
final class QuestTimings {
    static final boolean trace=Boolean.getBoolean("sigmarixquests.traceTicks");
    static final boolean enabled=Boolean.getBoolean("sigmarixquests.profile");
    private static final Map<String,Samples> samples=new TreeMap<String,Samples>();
    private static final class Samples {
        final long[] times=new long[2048];
        int count;
        long total,maximum,bytes;
        void add(long ns,int size) {
            times[count++%times.length]=ns;maximum=Math.max(maximum,ns);total+=ns;bytes+=size;
        }
    }
    static long begin(){return enabled?System.nanoTime():0;}
    static void end(String name,long start){if(enabled)record(name,System.nanoTime()-start,0);}
    static void record(String name,long ns,int bytes) {
        if(enabled) samples.computeIfAbsent(name,k->new Samples()).add(ns,bytes);
    }
    static void report() {
        for(Map.Entry<String,Samples> entry:samples.entrySet()) {
            Samples s=entry.getValue(); long[] times=Arrays.copyOf(s.times,Math.min(s.count,s.times.length));
            Arrays.sort(times);
            FMLLog.info("[SigmarixQuests] %s calls=%d mean_ms=%.4f median_ms=%.4f p95_ms=%.4f max_ms=%.4f bytes=%d",
                entry.getKey(),s.count,s.total/1e6/s.count,times[times.length/2]/1e6,times[(int)Math.ceil(times.length*.95)-1]/1e6,s.maximum/1e6,s.bytes);
        }
        samples.clear();
    }
    private QuestTimings(){}
}
