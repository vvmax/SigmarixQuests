package dev.sigmarix.quests;

import com.google.gson.JsonObject;
import cpw.mods.fml.common.FMLLog;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.entity.player.EntityPlayerMP;

/** One draft at a time. Only the server thread checks registries and publishes a revision. */
final class QuestBookEdits {
    private static final class Draft {
        final QuestCore.Book book;
        final Map<String,QuestCore.Quest> quests;
        final QuestBookView view;
        Draft(QuestNetwork.Action request,JsonObject baseline) {
            book=request.book!=null?request.book:QuestService.JSON.fromJson(
                QuestJsonDelta.restoreBook(QuestJsonDelta.apply(baseline,request.bookDelta)),QuestCore.Book.class);
            quests=book.validate();
            QuestService.validateWire(book);
            view=new QuestBookView(book);
        }
    }
    private ExecutorService worker;
    private Future<Draft> pending;
    private boolean writing;
    private UUID editor;
    private String session;
    private long started;
    void begin(QuestService service,QuestViews views,UUID id,QuestNetwork.Action action) {
        if(pending!=null)throw new IllegalStateException("Quest book save in progress");
        JsonObject baseline=views.definition(service);
        if(worker==null)worker=Executors.newSingleThreadExecutor(r->new Thread(r,"Sigmarix book saves"));
        editor=id;session=action.session;started=QuestTimings.begin();
        pending=worker.submit(()->new Draft(action,baseline));
        service.editing=true;
    }
    void poll(QuestService service,QuestViews views,Map<UUID,EntityPlayerMP> online,Map<UUID,String> replies) {
        if(pending!=null && pending.isDone())advance(service,views,online,replies,false);
    }
    private void advance(QuestService service,QuestViews views,Map<UUID,EntityPlayerMP> online,Map<UUID,String> replies,boolean stopping) {
        long start=QuestTimings.begin();
        String message;
        try {
            Draft draft=pending.get();
            if(!writing) {
                if(!stopping) {
                    EntityPlayerMP player=online.get(editor);
                    if(player==null || !views.valid(editor,session) || !player.canCommandSenderUseCommand(2,"quests.edit"))
                        throw new IllegalStateException("Operator permission required");
                }
                service.validateRegistries(draft.book);
                pending=worker.submit(()->{
                    try {service.writeDraft(draft.book);}
                    catch(IOException retry){service.writeDraft(draft.book);}
                    return draft;
                });
                writing=true;
                return;
            }
            service.publish(draft.book,draft.quests,draft.view);
            views.published(service,draft.view);
            message="Book saved (backup written)";
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();return;
        } catch(Exception failure) {
            Throwable cause=failure instanceof ExecutionException?failure.getCause():failure;
            message="Error: "+cause.getMessage();
            FMLLog.warning("[SigmarixQuests] Book save failed: %s",cause.toString());
        } finally {QuestTimings.end("edit.server",start);}
        QuestTimings.end("edit.total",started);
        if(!stopping && views.valid(editor,session))replies.put(editor,message);
        pending=null;writing=false;service.editing=false;editor=null;session=null;
    }
    void close(QuestService service,QuestViews views) {
        boolean interrupted=Thread.interrupted();
        while(pending!=null) {
            advance(service,views,null,null,true);
            interrupted|=Thread.interrupted();
        }
        if(worker!=null)worker.shutdown();
        worker=null;
        if(interrupted)Thread.currentThread().interrupt();
    }
}
