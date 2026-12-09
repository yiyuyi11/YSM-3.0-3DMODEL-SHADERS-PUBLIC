package com.ysmtest.bots;

import com.ysmtest.bots.client.BotsClient;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.fml.common.Mod;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.loading.FMLEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Mod("ysm_testbots")
public final class TestBotsMod {
   public static final String MOD_ID = "ysm_testbots";
   public static final Logger LOG = LoggerFactory.getLogger("YSM TestBots");

   public TestBotsMod(IEventBus bus) {
      bus.addListener(BotNet::register);
      NeoForge.EVENT_BUS.register(Bots.class);
      NeoForge.EVENT_BUS.addListener(BotCommands::register);
      if (FMLEnvironment.dist == Dist.CLIENT) {
         BotsClient.init(bus);
      }
   }
}
