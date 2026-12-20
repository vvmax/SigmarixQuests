package dev.sigmarix.quests;

import java.util.*;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.oredict.OreDictionary;

/** Private slot copies also detect in-place edits made without InventoryPlayer.markDirty. */
final class QuestInventory {
    private ItemStack[] slots;
    private final Map<Item,List<ItemStack>> byItem=new IdentityHashMap<>();
    private final Map<QuestCore.Task,Boolean> results=new IdentityHashMap<>();
    private final Map<String,List<ItemStack>> ores=new HashMap<>();
    private static volatile long oreRevision;
    private long revision;
    static void oresChanged(){oreRevision++;}
    static boolean same(ItemStack[] a,ItemStack[] b) {
        if(a==null || a.length!=b.length)return false;
        for(int i=0;i<b.length;i++)if(!ItemStack.areItemStacksEqual(a[i],b[i]))return false;
        return true;
    }
    void refresh(ItemStack[] current) {
        if(revision!=oreRevision){revision=oreRevision;ores.clear();results.clear();}
        if(same(slots,current))return;
        slots=new ItemStack[current.length];
        byItem.clear();results.clear();
        for(int i=0;i<current.length;i++)if(current[i]!=null) {
            ItemStack stack=slots[i]=current[i].copy();
            byItem.computeIfAbsent(stack.getItem(),k->new ArrayList<>()).add(stack);
        }
    }
    boolean has(QuestCore.Task task) {
        Boolean known=results.get(task);
        if(known!=null)return known;
        long count=0;
        if(task.targets.isEmpty() && task.target!=null && !task.target.isEmpty() && !task.target.startsWith("ore:")) {
            for(ItemStack stack:byItem.getOrDefault(QuestService.item(task.target),Collections.emptyList()))
                if(QuestService.matches(stack,task))count+=stack.stackSize;
        } else {
            // Different alternatives can match the same physical slot.
            for(ItemStack stack:slots)if(stack!=null && matches(stack,task,ores))count+=stack.stackSize;
        }
        boolean found=count>=task.count;
        if(results.size()<4096 && task.filter==null)results.put(task,found);
        return found;
    }
    static boolean matches(ItemStack stack,QuestCore.Task t,Map<String,List<ItemStack>> cache) {
        if(stack==null)return false;
        boolean primary=t.target!=null && !t.target.isEmpty();
        boolean ok=primary?target(stack,t,t.target,cache):t.targets.isEmpty() && t.filter!=null;
        if(!ok)for(String key:t.targets)if(target(stack,t,key,cache)){ok=true;break;}
        return ok && (t.filter==null || t.filter.matches(stack)) && QuestService.stackNbtMatches(t.nbt,t.nbtMode,stack);
    }
    private static boolean target(ItemStack stack,QuestCore.Task t,String key,Map<String,List<ItemStack>> cache) {
        if(!key.startsWith("ore:"))return stack.getItem()==QuestService.item(key) && (t.ignoreDamage || stack.getItemDamage()==t.meta);
        List<ItemStack> ores=cache==null?null:cache.get(key);
        if(ores==null) {
            ores=OreDictionary.getOres(key.substring(4));
            if(cache!=null && cache.size()<256)cache.put(key,ores);
        }
        for(ItemStack ore:ores)if(stack.getItem()==ore.getItem() && (t.ignoreDamage || ore.getItemDamage()==OreDictionary.WILDCARD_VALUE || stack.getItemDamage()==ore.getItemDamage()))return true;
        return false;
    }
}
