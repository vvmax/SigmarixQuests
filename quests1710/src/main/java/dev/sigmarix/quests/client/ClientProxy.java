package dev.sigmarix.quests.client;
import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.ProgressManager;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.*;
import cpw.mods.fml.client.registry.ClientRegistry;
import cpw.mods.fml.relauncher.*;
import dev.sigmarix.quests.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.command.*;
import net.minecraftforge.client.ClientCommandHandler;
import org.lwjgl.input.Keyboard;

@SideOnly(Side.CLIENT)
public final class ClientProxy extends CommonProxy {
    private final QuestMessageQueue<String> queue=new QuestMessageQueue<String>(16,2L*QuestNetwork.MAX_BYTES,String::length);
    private final QuestSnapshotSync.Client sync=new QuestSnapshotSync.Client();
    private boolean resyncPending;private int resyncTicks,lastSyncBytes;
    private final KeyBinding key=new KeyBinding("key.sigmarixquests.open",Keyboard.KEY_GRAVE,"key.categories.misc");
    private boolean opening;
    private int screenRenderType;
    @Override public int screenRenderType() { return screenRenderType; }
    private int syncTicks,watchTicks;
    private boolean watching;
    private volatile boolean overflow;
    private long nextRequest;
    private long neiRevision=Long.MIN_VALUE;
    public static QuestNetwork.Snapshot snapshot;
    public static boolean remoteOnly;
    private static boolean inactive(){return remoteOnly && Minecraft.getMinecraft().isIntegratedServerRunning();}
    @Override public void init() {
        ProgressManager.ProgressBar progress = ProgressManager.push("Sigmarix Quests", 1);
        try {
            progress.step("Preparing quest data and interface");
            QuestClientFrames.prepare();
            QuestBookScreen.prepareResources(Minecraft.getMinecraft());
        } finally {
            ProgressManager.pop(progress);
        }
        QuestBotaniaGuide.register();net.minecraftforge.common.MinecraftForge.EVENT_BUS.register(new QuestGuiSprites());
        ((net.minecraft.client.resources.IReloadableResourceManager)Minecraft.getMinecraft().getResourceManager()).registerReloadListener(new QuestIconAtlas());
        screenRenderType=cpw.mods.fml.client.registry.RenderingRegistry.getNextAvailableRenderId(); cpw.mods.fml.client.registry.RenderingRegistry.registerBlockHandler(new QuestScreenBlockRenderer(screenRenderType));
        if(cpw.mods.fml.common.Loader.isModLoaded("NotEnoughItems")) try { Class.forName("dev.sigmarix.quests.client.QuestNEI").getMethod("register").invoke(null); }
        catch(ReflectiveOperationException ex) { throw new IllegalStateException("NEI integration registration failed",ex); }
        net.minecraftforge.client.MinecraftForgeClient.registerItemRenderer(cpw.mods.fml.common.registry.GameRegistry.findItem("sigmarixquests","loot_crate"),new QuestModelItemRenderer(-1));
        net.minecraftforge.client.MinecraftForgeClient.registerItemRenderer(QuestBlocks.crateParcel,new QuestModelItemRenderer(-1));
        for(int i=0;i<QuestBlocks.devices.length;i++) net.minecraftforge.client.MinecraftForgeClient.registerItemRenderer(net.minecraft.item.Item.getItemFromBlock(QuestBlocks.devices[i]),new QuestModelItemRenderer(i));
        ClientRegistry.bindTileEntitySpecialRenderer(QuestDevice.class,new QuestScreenRenderer());
        FMLCommonHandler.instance().bus().register(new QuestToasts());
        FMLCommonHandler.instance().bus().register(new QuestPins());
        ClientRegistry.registerKeyBinding(key); FMLCommonHandler.instance().bus().register(this);
        ClientCommandHandler.instance.registerCommand(new CommandBase() {
            @Override public String getCommandName() { return "questbook"; }
            @Override public String getCommandUsage(ICommandSender s) { return "/questbook"; }
            @Override public int getRequiredPermissionLevel() { return 0; }
            @Override public void processCommand(ICommandSender s,String[] args) { open(); }
        });
    }
    @Override public Object deviceScreen(net.minecraft.entity.player.EntityPlayer player,QuestDevice tile) { return tile instanceof QuestStorage?new QuestStorageScreen(player,(QuestStorage)tile):new QuestDeviceScreen(player,tile); }
    public static void send(QuestNetwork.Action action) {
        if(inactive())return;
        ClientProxy self=(ClientProxy)QuestsMod.proxy;
        if(!"save".equals(action.action) && snapshot!=null)action.revision=snapshot.revision;
        if(action.request==0)action.request=++self.nextRequest;
        QuestNetwork.Action wire="save".equals(action.action)?self.sync.save(action):action;
        wire.sequence=self.sync.sequence();
        wire.session=snapshot==null?"":snapshot.session;
        QuestNetwork.sendRequest(QuestJson.WIRE.toJson(wire));
    }
    private void watch(String type,boolean enabled) {
        QuestNetwork.Action action=new QuestNetwork.Action();
        action.action=type;action.watch=enabled;watching=enabled;watchTicks=0;
        send(action);
    }
    @Override public void openIcon() { if(inactive())return; opening=false; Minecraft.getMinecraft().displayGuiScreen(new QuestIconScreen()); }
    @Override public void open() { if(inactive())return; if(Minecraft.getMinecraft().thePlayer==null) return; if(opening)return; opening=true; watch("open",true); }
    @Override public void receive(String json) { if(!queue.offer(json))overflow=true; }
    @Override public void notice(String json) { QuestToasts.enqueue(json); }
    @SubscribeEvent public void key(InputEvent.KeyInputEvent event) { if(key.isPressed()) open(); }
    @SubscribeEvent public void tick(TickEvent.ClientTickEvent event) {
        if(event.phase!=TickEvent.Phase.END) return;
        Minecraft mc=Minecraft.getMinecraft();
        if(mc.theWorld==null || inactive()) { QuestWorldMaps.clear(); QuestImages.clear(); QuestToasts.disconnect(); queue.clear(); sync.clear();resyncPending=false;resyncTicks=0; snapshot=null; QuestLoot.clientBook=null; neiRevision=Long.MIN_VALUE; syncTicks=0; watchTicks=0;watching=false;overflow=false;nextRequest=0; opening=false; return; }
        if(overflow){overflow=false;queue.clear();sync.clear();resyncPending=true;resyncTicks=19;}
        if(snapshot==null && mc.thePlayer!=null && !opening && !resyncPending && ++syncTicks%40==0)send(new QuestNetwork.Action());
        if(resyncPending && ++resyncTicks%20==0) { QuestNetwork.Action refresh=new QuestNetwork.Action();refresh.action="refresh";send(refresh); }
        QuestToasts.pump();
        boolean needed=opening || mc.currentScreen instanceof QuestLibraryScreen || mc.currentScreen instanceof QuestDeviceScreen
                || snapshot!=null && (!snapshot.pinned.isEmpty() || snapshot.autoPin);
        if(needed!=watching)watch(needed?"view":"close",needed);
        else if(needed && ++watchTicks>=(opening?100:240))watch(opening?"open":"view",true);
        String json;
        while((json=queue.poll())!=null) {
            try {
                com.google.gson.JsonObject document=new com.google.gson.JsonParser().parse(json).getAsJsonObject();
                boolean frame=document.has("syncFrame");
                QuestNetwork.Snapshot received=frame
                    ? sync.receive(QuestClientFrames.read(document))
                    : QuestService.JSON.fromJson(document,QuestNetwork.Snapshot.class);
                if(frame) { resyncPending=false;resyncTicks=0;lastSyncBytes=QuestClientFrames.utf8Length(json); }
                if(received==null) throw new IllegalArgumentException("Empty server response");
                if(received.screen!=null) { QuestWorldMaps.receive(received.screen); continue; }
                if(received.book==null) {
                    if(snapshot!=null) snapshot.message=received.message;
                    if(mc.currentScreen instanceof QuestEditorScreen) ((QuestEditorScreen)mc.currentScreen).saved(received);
                    if(mc.currentScreen instanceof QuestObjectScreen) ((QuestObjectScreen)mc.currentScreen).saved(received);
                    continue;
                }
                boolean receipt=snapshot==null || received.revision!=snapshot.revision || received.message.startsWith("Error:");
                snapshot=received; QuestLoot.clientBook=received.book;
                if(neiRevision!=received.revision && cpw.mods.fml.common.Loader.isModLoaded("NotEnoughItems")) {
                    try { Class.forName("dev.sigmarix.quests.client.QuestNEI").getMethod("refresh").invoke(null); neiRevision=received.revision; }
                    catch(ReflectiveOperationException ex) { throw new IllegalStateException("NEI quest variants refresh failed",ex); }
                }
                if(opening) { opening=false; if(received.book.disableGui && !received.canEdit) mc.thePlayer.addChatMessage(dev.sigmarix.quests.QuestMessages.component("Quest GUI is disabled by this book")); else mc.displayGuiScreen(new QuestBookScreen()); }
                else if(mc.currentScreen instanceof QuestBookScreen) ((QuestBookScreen)mc.currentScreen).refresh();
                else if(receipt && mc.currentScreen instanceof QuestEditorScreen) ((QuestEditorScreen)mc.currentScreen).saved(snapshot);
                else if(receipt && mc.currentScreen instanceof QuestObjectScreen) ((QuestObjectScreen)mc.currentScreen).saved(snapshot);
            } catch(RuntimeException ex) {
                if(!resyncPending) {
                    mc.thePlayer.addChatMessage(dev.sigmarix.quests.QuestMessages.component("Quest sync failed: "+ex.getMessage()));
                    sync.clear();resyncPending=true;resyncTicks=0;
                    QuestNetwork.Action refresh=new QuestNetwork.Action();refresh.action="refresh";send(refresh);
                }
            }
        }
    }
}
