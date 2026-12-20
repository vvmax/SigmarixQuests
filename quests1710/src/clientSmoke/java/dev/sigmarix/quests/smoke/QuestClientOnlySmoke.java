package dev.sigmarix.quests.smoke;
import cpw.mods.fml.common.*;
import cpw.mods.fml.common.event.*;
import cpw.mods.fml.common.eventhandler.*;
import cpw.mods.fml.common.gameevent.TickEvent;
import dev.sigmarix.quests.*;
import dev.sigmarix.quests.client.*;
import java.nio.file.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.multiplayer.GuiConnecting;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
@Mod(modid="sqclientsmokefixture",name="Client-only compatibility test",version="1",acceptableRemoteVersions="*",dependencies="required-after:sigmarixquests")
public final class QuestClientOnlySmoke {
    private int duration,switched;
    private static final boolean longTest=Boolean.getBoolean("sq.longTest");
    private void sample(String name) throws Exception {
        Files.write(dir().resolve("phases.txt"),(name+" "+System.currentTimeMillis()+" "+ticks+"\n").getBytes("UTF-8"),StandardOpenOption.CREATE,StandardOpenOption.APPEND);
    }
    private int ticks,stage,wait;private boolean connected;
    private Path dir(){return Paths.get(System.getProperty("sq.smoke.dir"));}
    @Mod.EventHandler public void init(FMLInitializationEvent e)throws Exception {
        for(String name:new String[]{"QuestProgress","QuestProgressWriter","QuestViews","QuestIndex","QuestScripts","QuestNetwork$RequestHandler","QuestSnapshotSync$Server"})try{Class.forName("dev.sigmarix.quests."+name,false,getClass().getClassLoader());throw new IllegalStateException("Server class leaked: "+name);}catch(ClassNotFoundException expected){}
        for(java.lang.reflect.Method method:QuestService.class.getDeclaredMethods())if(method.getName().equals("save")||method.getName().equals("claimReward"))throw new IllegalStateException("Server service leaked");
        FMLCommonHandler.instance().bus().register(this);
    }
    private void action(String action){QuestNetwork.Action a=new QuestNetwork.Action();a.action=action;a.id="remote";ClientProxy.send(a);}
    @SubscribeEvent public void tick(TickEvent.ClientTickEvent e)throws Exception {
        if(e.phase!=TickEvent.Phase.END)return;Minecraft mc=Minecraft.getMinecraft();mc.gameSettings.renderDistanceChunks=2;mc.gameSettings.limitFramerate=30;ticks++;
        if(ticks>9000)throw new IllegalStateException("Client-only test timed out at stage "+stage);
        if(!connected && ticks>40 && Files.exists(dir().resolve("port.txt"))){int port=Integer.parseInt(new String(Files.readAllBytes(dir().resolve("port.txt")),"UTF-8").trim());cpw.mods.fml.client.FMLClientHandler.instance().setupServerList();cpw.mods.fml.client.FMLClientHandler.instance().connectToServer(new GuiMainMenu(),new net.minecraft.client.multiplayer.ServerData("Thin client host","127.0.0.1:"+port));connected=true;}
        QuestNetwork.Snapshot snapshot=ClientProxy.snapshot;if(mc.thePlayer==null||snapshot==null||!"Remote client-only compatibility".equals(snapshot.book.title))return;
        if(System.getProperty("sq.reopen")!=null) {
            if(++wait<40)return;
            if(!"claimed".equals(snapshot.states.get("remote")) || !"Thin client delta edit".equals(snapshot.book.quests.get(0).title))
                throw new IllegalStateException("Progress or book was lost after restart");
            if(stage==0){action("claim");stage=1;wait=0;return;}
            int bread=0;
            for(ItemStack item:mc.thePlayer.inventory.mainInventory)if(item!=null && item.getItem()==Items.bread)bread+=item.stackSize;
            if(bread!=3 || !snapshot.message.startsWith("Error:"))throw new IllegalStateException("Replay after restart: "+bread+" / "+snapshot.message);
            Files.write(dir().resolve("PASS.txt"),"PASS: restart preserved editor change, quest, claim and exactly 3 bread. Second claim rejected.".getBytes("UTF-8"));
            mc.shutdown();return;
        }
        if(longTest && stage==0) {
            duration++;
            if(duration==100)sample("closed");
            if(duration==1300){sample("open");QuestsMod.proxy.open();}
            if(duration==2500)sample("tabs");
            if(duration>=2500 && duration<3700 && duration%10==0) {
                if(!(mc.currentScreen instanceof QuestBookScreen))throw new IllegalStateException("Book not open");
                java.lang.reflect.Method method=QuestBookScreen.class.getDeclaredMethod("chooseChapter",String.class);
                method.setAccessible(true);method.invoke(mc.currentScreen,"group"+(++switched%16));
            }
            if(duration<3700)return;
            sample("check");action("check");stage=1;duration=0;return;
        }
        if(longTest && stage==6) {
            if(++duration<1200)return;
            sample("end");Files.write(dir().resolve("open-device"),new byte[0]);stage=4;return;
        }
        if(++wait<12)return;wait=0;
        if(stage==0){QuestsMod.proxy.open();action("check");stage=1;}
        else if(stage==1 && "complete".equals(snapshot.states.get("remote"))){if(longTest)sample("claim");action("claim");stage=2;}
        else if(stage==2 && "claimed".equals(snapshot.states.get("remote"))){int bread=0;for(ItemStack stack:mc.thePlayer.inventory.mainInventory)if(stack!=null&&stack.getItem()==Items.bread)bread+=stack.stackSize;if(bread!=3)throw new IllegalStateException("Server reward inventory mismatch: "+bread);if(longTest)sample("edit");QuestNetwork.Action edit=new QuestNetwork.Action();edit.action="save";edit.revision=snapshot.revision;edit.book=QuestCopies.copy(snapshot.book);edit.book.quests.get(0).title="Thin client delta edit";ClientProxy.send(edit);stage=3;}
        else if(stage==3 && "Thin client delta edit".equals(snapshot.book.quests.get(0).title)){mc.displayGuiScreen(null);if(longTest){sample("afterClose");stage=6;}else{Files.write(dir().resolve("open-device"),new byte[0]);stage=4;}}
        else if(stage==4 && mc.currentScreen instanceof QuestDeviceScreen){if(!(mc.thePlayer.openContainer instanceof QuestDeviceContainer))throw new IllegalStateException("Wrong device container");QuestDeviceContainer container=(QuestDeviceContainer)mc.thePlayer.openContainer;if(container.percent!=100)return;mc.thePlayer.closeScreen();Files.write(dir().resolve("open-storage"),new byte[0]);stage=5;}
        else if(stage==5 && mc.currentScreen instanceof QuestStorageScreen){ItemStack stack=mc.thePlayer.openContainer.getSlot(0).getStack();if(stack==null)return;if(stack.getItem()!=Items.stick||stack.stackSize!=23)throw new IllegalStateException("Client inventory mirror mismatch");Files.write(dir().resolve("PASS.txt"),"PASS: isolated client-only production JAR connected over TCP to full 0.28.4 JAR; no server classes; full snapshot; task completion; server reward and inventory sync; editor delta; device NBT/container progress; storage slots".getBytes("UTF-8"));mc.shutdown();}
    }
}
