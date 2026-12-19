package dev.sigmarix.quests;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.util.Vec3;

final class QuestServerRay {
    private QuestServerRay() {}

    static MovingObjectPosition trace(EntityPlayerMP p, double distance, float partialTicks) {
        Vec3 eye = Vec3.createVectorHelper(p.posX, p.posY + p.getEyeHeight(), p.posZ);
        Vec3 look = p.getLook(partialTicks);
        Vec3 end = eye.addVector(look.xCoord * distance, look.yCoord * distance, look.zCoord * distance);
        return p.worldObj.rayTraceBlocks(eye, end);
    }

    // QuestService replaces the entire map on install, reload and profile switch.
    // Cache only book definitions. Eligibility, counters and timers remain per player.
    private static Map<String,QuestCore.Quest> indexed;
    private static Collection<QuestCore.Quest> observations;

    static synchronized Collection<QuestCore.Quest> timed(Map<String,QuestCore.Quest> quests) {
        if (indexed != quests) {
            ArrayList<QuestCore.Quest> selected = new ArrayList<>();
            for (QuestCore.Quest q : quests.values()) {
                for (QuestCore.Task t : q.tasks) {
                    if ("observation".equals(t.type) && t.lookTicks > 0) {
                        selected.add(q);
                        break;
                    }
                }
            }
            observations = Collections.unmodifiableList(selected);
            indexed = quests;
        }
        return observations;
    }
}
