package com.example.examplemod;
import java.nio.file.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderFrameEvent;

@EventBusSubscriber(modid="examplemod",value=Dist.CLIENT)
public final class CrowdProbe {
    private static final Map<UUID, Vec3> first = new HashMap<>();
    private static final Set<UUID> moved = new HashSet<>();
    private static int stage, ticks, stable;
    private static long since, lastFrame;
    private static String phase="";
    private static final ArrayList<String> frames = new ArrayList<>();
    private static final Path dir = Path.of("crowd-results");
    private static void start(String name) {
        phase=name; lastFrame=0; since=System.nanoTime();
    }
    @SubscribeEvent
    public static void frame(RenderFrameEvent.Post event) {
        if (phase.isEmpty()) return;
        long now=System.nanoTime();
        if(lastFrame!=0) frames.add(phase+","+System.currentTimeMillis()+","+(now-lastFrame));
        lastFrame=now;
    }
    private static void save() throws Exception {
        Files.write(dir.resolve("frames.csv"),frames);
        phase="";
    }
    private static void click(Minecraft mc,String key) {
        for(var child:mc.screen.children()) {
            if(child instanceof Button b && b.getMessage().getContents() instanceof TranslatableContents t && t.getKey().equals("ysm_testbots.gui."+key)) {
                if (!mc.screen.mouseClicked(b.getX()+b.getWidth()/2.0,b.getY()+b.getHeight()/2.0,0)) throw new IllegalStateException("Click rejected: "+key);
                mc.screen.mouseReleased(b.getX()+b.getWidth()/2.0,b.getY()+b.getHeight()/2.0,0);
                ExampleMod.LOGGER.info("Crowd GUI clicked {}",key);
                return;
            }
        }
        throw new IllegalStateException("Missing GUI button "+key);
    }
    private static void shot(Minecraft mc,String name) {
        net.minecraft.client.Screenshot.grab(mc.gameDirectory,name+".png",mc.getMainRenderTarget(),msg->ExampleMod.LOGGER.info("Crowd image {}",msg.getString()));
    }
    private static boolean elapsed(int sec) { return System.nanoTime()-since >= sec*1000000000L; }
    static void tick(Minecraft mc) {
        try { update(mc); } catch(Exception ex) { ExampleMod.LOGGER.error("Crowd probe failed",ex); mc.stop(); }
    }
    private static void update(Minecraft mc) throws Exception {
        ticks++;
        if(Boolean.getBoolean("ysm.anchorTest")) { anchorTest(mc); return; }
        if(stage==0 && ticks>140 && mc.player.hasPermissions(2)) {
            Files.createDirectories(dir); Files.writeString(dir.resolve("pid"),Long.toString(ProcessHandle.current().pid()));
            mc.setScreen(null);mc.options.hideGui=true;
            ExampleMod.LOGGER.info("Crowd GPU {}, window {}x{}, cap {}, vsync {}",org.lwjgl.opengl.GL11.glGetString(7937),mc.getWindow().getWidth(),mc.getWindow().getHeight(),mc.options.framerateLimit().get(),mc.options.enableVsync().get());
            start("empty"); stage++;
        } else if(stage==1 && elapsed(30)) {
            save();shot(mc,"crowd-empty");
            mc.getConnection().sendCommand("tp @s 100.5 200 100.5");
            stage++; since=System.nanoTime();
        } else if(stage==2 && elapsed(2)) {
            var ctor=Class.forName("com.ysmtest.bots.client.BotScreen").getDeclaredConstructor();
            ctor.setAccessible(true);mc.setScreen((Screen)ctor.newInstance());stage++;since=System.nanoTime();
        } else if(stage==3 && elapsed(2)) {
            click(mc,"spawn");stage++;since=System.nanoTime();
        } else if(stage==4 && elapsed(2) && bots(mc)==10) {
            click(mc,"all_random");stage++;since=System.nanoTime();
        } else if(stage==5 && elapsed(2)) {
            click(mc,"walk_off");shot(mc,"crowd-gui");stage++;since=System.nanoTime();
        } else if(stage==6 && elapsed(2)) {
            mc.setScreen(null);mc.getConnection().sendCommand("tp @s 100.5 201 116 180 9");
            stage++;since=System.nanoTime();
        } else if(stage==7 && ticks%20==0) {
            int ready=observe(mc);
            stable=(ready==10 && moved.size()==10)?stable+1:0;
            if(stable>=6){start("walking");stage++;}
        } else if(stage==8 && elapsed(30)) {
            save();observe(mc);shot(mc,"crowd-walking");stage++;since=System.nanoTime();
        } else if(stage==9 && elapsed(2)) {
            mc.getConnection().sendCommand("ysm model set ProbeObserver local:pelica -");
            mc.options.setCameraType(net.minecraft.client.CameraType.THIRD_PERSON_BACK);
            stage++;since=System.nanoTime();
        } else if(stage==10 && elapsed(4) && ticks%5==0 && pelicaReady(mc)) {
            mc.options.keyDown.setDown(true); stage++;since=System.nanoTime();
        } else if(stage==11 && elapsed(1)) {
            shot(mc,"player-backward");mc.options.keyDown.setDown(false);stage++;since=System.nanoTime();
        } else if(stage==12 && elapsed(0) && System.nanoTime()-since>100000000L && !releaseShot) {
            shot(mc,"player-reverse-stop");releaseShot=true;
        } else if(stage==12 && elapsed(2)) {
            var ctor=Class.forName("com.elfmcys.ysm.client.gui.PlayerModelScreen").getDeclaredConstructor();
            mc.setScreen((Screen)ctor.newInstance());stage++;since=System.nanoTime();
        } else if(stage==13 && elapsed(4)) {
            shot(mc,"ysm-model-screen");stage++;since=System.nanoTime();
        } else if(stage==14 && elapsed(2)) {
            mc.setScreen(null); mc.options.setCameraType(net.minecraft.client.CameraType.FIRST_PERSON);
            mc.getConnection().sendCommand("ysmbots move off");
            mc.getConnection().sendCommand("tp ysmbot_01 115.5 200 100.5");
            mc.getConnection().sendCommand("tp @s 115.5 200 106.5 180 15");
            stage++;since=System.nanoTime();
        } else if(stage==15 && elapsed(2)) {
            mc.getConnection().sendCommand("kill ysmbot_01");stage++;since=System.nanoTime();
        } else if(stage==16 && elapsed(7)) {
            shot(mc,"corpse-front");mc.getConnection().sendCommand("tp @s 119.5 200 106.5 146 14");
            stage++;since=System.nanoTime();
        } else if(stage==17 && elapsed(3)) {
            shot(mc,"corpse-side");stage++;since=System.nanoTime();
        } else if(stage==18 && elapsed(2)) {
            mc.stop();
        }
        if(ticks>15000) {save();throw new IllegalStateException("Crowd timeout stage="+stage+" moved="+moved.size());}
    }
    private static void anchorTest(Minecraft mc) throws Exception {
        if(ticks>2400) throw new IllegalStateException("Anchor test timeout "+stage);
        if(ticks<100 || !mc.player.hasPermissions(2)) return;
        var connection=mc.getConnection();
        if(stage==0){
            mc.setScreen(null); mc.options.hideGui=true;
            mc.options.setCameraType(net.minecraft.client.CameraType.FIRST_PERSON);
            for(String cmd:List.of("ysmbots clear","fill 112 199 97 118 199 103 smooth_stone","fill 114 199 99 116 199 101 polished_andesite","setblock 115 199 100 gold_block","setblock 113 199 100 diamond_block","setblock 117 199 100 copper_block","tp @s 115.5 200 104.5 180 19","execute positioned 115.5 200 100.5 run ysmbots spawn 1 2")) connection.sendCommand(cmd);
        } else if(stage==1 && elapsed(2)){
            connection.sendCommand("tp ysmbot_01 115.5 200 100.5 0 0");
            connection.sendCommand("ysmbots model ysmbot_01 local:pelica");
        } else if(stage==2 && elapsed(3)){
            var bot=mc.level.players().stream().filter(e->e.getScoreboardName().equals("ysmbot_01")).findFirst().orElse(null);
            if(bot==null || !modelReady(bot))return;
            shot(mc,"anchor-standing");connection.sendCommand("kill ysmbot_01");
        } else if(stage==3 && elapsed(6)){
            shot(mc,"anchor-front");connection.sendCommand("tp @s 116.6 200 104.5 180 19");
        } else if(stage==4 && elapsed(2)){
            shot(mc,"anchor-translation");connection.sendCommand("tp @s 116.6 200 104.5 165 19");
        } else if(stage==5 && elapsed(2)){
            shot(mc,"anchor-rotation");connection.sendCommand("tp @s 119.4 200 102.1 112 19");
        } else if(stage==6 && elapsed(2)){shot(mc,"anchor-side");}
        else if(stage==7 && elapsed(2)){ mc.stop();return; }
        else return;
        stage++;since=System.nanoTime();
    }
    private static boolean releaseShot;
    private static boolean pelicaReady(Minecraft mc) throws Exception {
        return modelReady(mc.player);
    }
    private static boolean modelReady(net.minecraft.world.entity.player.Player player) throws Exception {
        var type=Class.forName("com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider");
        var cap=((Optional<?>)type.getMethod("find",net.minecraft.world.entity.Entity.class).invoke(null,player)).orElse(null);
        if(cap==null)return false;
        var target=cap.getClass().getMethod("getModelRenderTarget").invoke(cap);
        return target!=null && String.valueOf(target.getClass().getMethod("modelHash").invoke(target)).contains("2d1224033cebbfb406b72449374f0cab8506fee1d87837050c1e3b94dd541619");
    }
    private static long bots(Minecraft mc) { return mc.level.players().stream().filter(p->p.getScoreboardName().startsWith("ysmbot_")).count(); }

    private static int observe(Minecraft mc) throws Exception {
        var path=Path.of(Boolean.getBoolean("ysm.bench2") ? "../runBenchServer/crowd-models.tsv" : "../runBotPortServer/crowd-models.tsv");
        Map<String,String[]> server=new HashMap<>();
        if(Files.exists(path)) for(String line:Files.readAllLines(path)) {
            var v=line.split("\t"); if(v.length==4) server.put(v[0],v);
        }
        var rows=new ArrayList<String>();
        int ready=0;
        for(var bot:mc.level.players()) {
            if(!bot.getScoreboardName().startsWith("ysmbot_"))continue;
            var uuid=bot.getUUID();var pos=bot.position();var origin=first.computeIfAbsent(uuid,k->pos);
            if(Math.hypot(pos.x-origin.x,pos.z-origin.z)>0.20)moved.add(uuid);
            var provider=Class.forName("com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider");
            var cap=((Optional<?>)provider.getMethod("find",net.minecraft.world.entity.Entity.class).invoke(null,bot)).orElse(null);
            var row=server.get(uuid.toString()); if(cap==null || row==null)continue;
            var target=cap.getClass().getMethod("getModelRenderTarget").invoke(cap);
            var hash=target==null?"":String.valueOf(target.getClass().getMethod("modelHash").invoke(target));
            boolean ok=hash.equals(row[2]) && (Boolean)cap.getClass().getMethod("isPresentationAllowed").invoke(cap)
                && cap.getClass().getMethod("getTextureLocation").invoke(cap)!=null && cap.getClass().getMethod("getModelState").invoke(cap)!=null;
            if(ok)ready++;
            rows.add(String.join("\t",row[1],row[3],row[2],hash,String.valueOf(ok),String.valueOf(moved.contains(uuid)),pos.toString()));
        }
        Files.write(dir.resolve("models.tsv"),rows);ExampleMod.LOGGER.info("Crowd observer matched {}/10, moved {}/10",ready,moved.size());
        return ready;
    }
}
