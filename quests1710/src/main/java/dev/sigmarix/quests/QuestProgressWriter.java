package dev.sigmarix.quests;

import cpw.mods.fml.common.FMLLog;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.nbt.*;

/**
 * A single writer owns a detached checkpoint and its cumulative overlay. Each overlay
 * names the checkpoint it belongs to, so a crash between replace and unlink is safe.
 * Only the game thread accesses live progress. At most one save can be in flight.
 */
final class QuestProgressWriter implements AutoCloseable {
    private static final String GENERATION="sigmarixCheckpoint";
    private final QuestProgress data;
    private final Path file,delta;
    private final ExecutorService worker=Executors.newSingleThreadExecutor(r->new Thread(r,"Sigmarix quest saves"));
    private Future<?> pending;
    private boolean checkpoint,dirtyOverlay,force;
    private int backoff;
    // Accessed only by the writer after construction.
    private NBTTagCompound base,overlay=new NBTTagCompound();

    QuestProgressWriter(QuestProgress data,Path file) throws IOException {
        this.data=data;this.file=file;delta=sibling(file,".delta");
        base=read(file);
        if(base!=null) {
            NBTTagCompound saved=read(delta);
            if(saved!=null && saved.hasKey(GENERATION) && saved.getString(GENERATION).equals(base.getString(GENERATION))) {
                overlay=saved;dirtyOverlay=true;
            }
            NBTTagCompound restored=(NBTTagCompound)base.copy();
            merge(restored,(NBTTagCompound)overlay.copy());
            data.readFromNBT(restored);
        }
        force=base==null || !base.hasKey(GENERATION);
        data.managed=true;
        data.saved();
    }
    private static Path sibling(Path path,String suffix){return path.resolveSibling(path.getFileName()+suffix);}
    private static NBTTagCompound decode(Path path)throws IOException {
        try(InputStream input=Files.newInputStream(path)) {
            NBTTagCompound root=CompressedStreamTools.readCompressed(input);
            if(!root.hasKey("data",10))throw new IOException("Missing quest data in "+path);
            return root.getCompoundTag("data");
        } catch(RuntimeException e){throw new IOException("Unreadable quest data in "+path,e);}
    }
    private static NBTTagCompound read(Path path)throws IOException {
        Path backup=sibling(path,".bak");
        if(Files.notExists(path) && Files.notExists(backup))return null;
        try {return decode(path);}
        catch(IOException e) {
            if(!Files.isRegularFile(backup))throw e;
            NBTTagCompound restored=decode(backup);
            replace(path,Files.readAllBytes(backup));
            FMLLog.warning("[SigmarixQuests] Restored %s from backup after %s",path,e.toString());
            return restored;
        }
    }
    private static void replace(Path path,byte[] bytes)throws IOException {
        Path temp=Files.createTempFile(path.toAbsolutePath().getParent(),"sq-save-",".tmp");
        try {
            try(FileOutputStream output=new FileOutputStream(temp.toFile())) {
                output.write(bytes);output.getFD().sync();
            }
            Files.move(temp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally {Files.deleteIfExists(temp);}
    }
    private static byte[] encode(NBTTagCompound tag)throws IOException {
        NBTTagCompound root=new NBTTagCompound();root.setTag("data",tag);
        return CompressedStreamTools.compress(root);
    }
    private static void save(Path path,NBTTagCompound tag)throws IOException {
        byte[] bytes=encode(tag);
        if(Files.exists(path)) {
            byte[] previous=Files.readAllBytes(path);
            if(Arrays.equals(previous,bytes))return;
            replace(sibling(path,".bak"),previous);
        }
        replace(path,bytes);
    }
    private static void apply(NBTTagCompound target,NBTTagCompound patch) {
        for(String section:new String[]{"players","personalRewards"}) {
            NBTTagCompound incoming=patch.getCompoundTag(section);
            NBTTagCompound dest=target.getCompoundTag(section);
            for(Object raw:incoming.func_150296_c()) {
                String key=raw.toString();
                dest.setTag(key,incoming.getTag(key));
            }
            target.setTag(section,dest);
        }
    }
    private static void merge(NBTTagCompound full,NBTTagCompound patch) {
        if(!patch.hasKey("profile"))return;
        String profile=patch.getString("profile");
        NBTTagCompound current=full.getCompoundTag("profiles").getCompoundTag(profile);
        apply(current,patch);
        if(profile.equals("default"))apply(full,patch);
    }
    private void write(NBTTagCompound update,boolean compact,boolean force)throws IOException {
        if(update.hasKey("profiles")) {
            if(!force && base!=null && !overlay.hasKey("profile")) {
                update.setString(GENERATION,base.getString(GENERATION));
                if(update.equals(base))return;
            }
            base=update;compact=true;
        } else if(update.hasKey("profile")) {
            apply(overlay,update);
            overlay.setString("profile",update.getString("profile"));
            overlay.setString(GENERATION,base.getString(GENERATION));
        }
        if(compact) {
            if(!update.hasKey("profiles"))merge(base,overlay);
            base.setString(GENERATION,UUID.randomUUID().toString());
            save(file,base);
            overlay=new NBTTagCompound();
            Files.deleteIfExists(delta);
            Files.deleteIfExists(sibling(delta,".bak"));
        } else save(delta,overlay);
    }
    void requestCheckpoint(){checkpoint=true;}
    void tick() {
        if(pending!=null && !pending.isDone())return;
        if(!finish()){backoff=20;return;}
        if(backoff>0){backoff--;return;}
        submit();
    }
    private void submit() {
        if(!force && !data.unsaved() && !(checkpoint && dirtyOverlay)){checkpoint=false;return;}
        long start=QuestTimings.begin();
        NBTTagCompound update=data.detach(force);
        boolean compact=checkpoint || force || update.hasKey("profiles");
        boolean retry=force;
        pending=worker.submit(()->{write(update,compact,retry);return null;});
        data.saved();dirtyOverlay=!compact;force=false;checkpoint=false;
        QuestTimings.end("save.capture",start);
    }
    private boolean finish() {
        if(pending==null)return true;
        boolean interrupted=false;
        try {
            for(;;)try {pending.get();return true;}
            catch(InterruptedException e){interrupted=true;}
            catch(ExecutionException e) {
                FMLLog.severe("[SigmarixQuests] Progress save failed, retrying from live state: %s",e.getCause());
                force=true;return false;
            }
        } finally {pending=null;if(interrupted)Thread.currentThread().interrupt();}
    }
    @Override public void close() {
        try {
            finish();
            for(int i=0;i<3;i++) {
                checkpoint=true;submit();
                if(finish())return;
            }
            data.markDirty();
            throw new IllegalStateException("Could not save quest progress to "+file);
        } finally {worker.shutdown();data.managed=false;}
    }
}
