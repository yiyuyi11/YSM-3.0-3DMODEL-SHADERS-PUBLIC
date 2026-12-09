package com.ysmtest.bots.client;

import com.ysmtest.bots.BotNet;
import java.util.ArrayList;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

final class BotScreen extends Screen {
   private static final String ALL = "all";
   private static final String RANDOM = "random";
   private static final int ROW_HEIGHT = 12;
   private BotScreen.BotList botList;
   private BotScreen.ModelList modelList;
   private Button walk;
   private String countText = "10";
   private String target = "all";
   private Component message = Component.empty();

   BotScreen() {
      super(Component.translatable("ysm_testbots.gui.title"));
   }

   protected void init() {
      byte var1 = 32;
      int var2 = this.height - 68;
      int var3 = (this.width - 30) / 2;
      this.botList = (BotScreen.BotList)this.addRenderableWidget(new BotScreen.BotList(this, var3, var1, var2, 10));
      this.modelList = (BotScreen.ModelList)this.addRenderableWidget(new BotScreen.ModelList(this, var3, var1, var2, 20 + var3));
      int var4 = this.height - 52;
      int var5 = (this.width - 252) / 2;
      EditBox var6 = (EditBox)this.addRenderableWidget(new EditBox(this.font, var5 + 1, var4 + 1, 38, 18, Component.translatable("ysm_testbots.gui.count")));
      var6.setFilter(var0 -> var0.matches("\\d{0,3}"));
      var6.setValue(this.countText);
      var6.setResponder(var1x -> this.countText = var1x);
      this.addRenderableWidget(
         Button.builder(Component.translatable("ysm_testbots.gui.spawn"), var1x -> this.send(1, this.parseCount(), "", ""))
            .bounds(var5 + 44, var4, 60, 20)
            .build()
      );
      this.addRenderableWidget(
         Button.builder(Component.translatable("ysm_testbots.gui.clear"), var1x -> this.send(2, 0, "", "")).bounds(var5 + 108, var4, 60, 20).build()
      );
      this.addRenderableWidget(
         Button.builder(Component.translatable("ysm_testbots.gui.all_random"), var1x -> this.send(4, 0, "all", "random"))
            .bounds(var5 + 172, var4, 80, 20)
            .build()
      );
      var4 = this.height - 28;
      var5 = (this.width - 312) / 2;
      this.walk = (Button)this.addRenderableWidget(
         Button.builder(walkLabel(), var1x -> this.send(3, BotsClient.state().walking() ? 0 : 1, "", "")).bounds(var5, var4, 90, 20).build()
      );
      this.addRenderableWidget(Button.builder(overlayLabel(), var0 -> {
         BotsClient.toggleOverlay();
         var0.setMessage(overlayLabel());
      }).bounds(var5 + 94, var4, 90, 20).build());
      this.addRenderableWidget(
         Button.builder(Component.translatable("ysm_testbots.gui.refresh"), var1x -> this.send(0, 0, "", "")).bounds(var5 + 188, var4, 60, 20).build()
      );
      this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, var1x -> this.onClose()).bounds(var5 + 252, var4, 60, 20).build());
      this.accept(BotsClient.state(), false);
      this.send(0, 0, "", "");
   }

   void accept(BotNet.State var1, boolean var2) {
      if (this.botList != null) {
         if (var2 && !var1.message().getString().isEmpty()) {
            this.message = var1.message();
         }

         this.botList.fill(var1);
         this.modelList.fill(var1);
         this.walk.setMessage(walkLabel());
      }
   }

   private void send(int var1, int var2, String var3, String var4) {
      if (!BotsClient.serverHasMod()) {
         this.message = Component.translatable("ysm_testbots.gui.no_server").withStyle(ChatFormatting.RED);
      } else {
         net.neoforged.neoforge.network.PacketDistributor.sendToServer(new BotNet.Action(var1, var2, var3, var4));
      }
   }

   private int parseCount() {
      try {
         return Math.max(1, Integer.parseInt(this.countText));
      } catch (NumberFormatException var2) {
         return 10;
      }
   }

   private void chooseModel(String var1) {
      this.send(4, 0, this.target, var1);
   }

   private static Component walkLabel() {
      return Component.translatable(BotsClient.state().walking() ? "ysm_testbots.gui.walk_on" : "ysm_testbots.gui.walk_off");
   }

   private static Component overlayLabel() {
      return Component.translatable(BotsClient.overlay() ? "ysm_testbots.gui.overlay_on" : "ysm_testbots.gui.overlay_off");
   }

   public void render(GuiGraphics var1, int var2, int var3, float var4) {
      
      super.render(var1, var2, var3, var4);
      BotNet.State var5 = BotsClient.state();
      var1.drawCenteredString(this.font, this.title, this.width / 2, 8, 16777215);
      var1.drawString(this.font, Component.translatable("ysm_testbots.gui.bots", new Object[]{var5.bots().size()}), this.botList.getRowLeft(), 20, 14737632);
      var1.drawString(this.font, Component.translatable("ysm_testbots.gui.models", new Object[]{var5.models().size()}), this.modelList.getRowLeft(), 20, 14737632);
      Object var6 = !this.message.getString().isEmpty()
         ? this.message
         : (
            !var5.control() && BotsClient.serverHasMod()
               ? Component.translatable("ysm_testbots.gui.no_control").withStyle(ChatFormatting.RED)
               : Component.translatable("ysm_testbots.gui.hint")
         );
      var1.drawCenteredString(this.font, (Component)var6, this.width / 2, this.height - 64, 16777088);
   }

   public boolean isPauseScreen() {
      return false;
   }

   private static final class BotList extends ObjectSelectionList<BotScreen.BotList.Entry> {
      private final BotScreen screen;

      BotList(BotScreen var1, int var2, int var3, int var4, int var5) {
         super(var1.minecraft, var2, var4 - var3, var3, 12);
         this.screen = var1;
         this.setX(var5);
         
         
      }

      void fill(BotNet.State var1) {
         ArrayList<BotList.Entry> var2 = new ArrayList<>();
         var2.add(new BotScreen.BotList.Entry("all", Component.translatable("ysm_testbots.gui.all_bots"), ""));

         for (BotNet.Bot var4 : var1.bots()) {
            var2.add(new BotScreen.BotList.Entry(var4.name(), Component.literal(var4.name()), var4.model()));
         }

         this.replaceEntries(var2);
         BotScreen.BotList.Entry var5 = var2.stream()
            .filter(var1x -> var1x.name.equals(this.screen.target))
            .findFirst()
            .orElse((BotScreen.BotList.Entry)var2.get(0));
         this.screen.target = var5.name;
         this.setSelected(var5);
      }

      public int getRowWidth() {
         return this.width - 12;
      }

      protected int getScrollbarPosition() {
         return this.getRight() - 6;
      }

      final class Entry extends net.minecraft.client.gui.components.ObjectSelectionList.Entry<BotScreen.BotList.Entry> {
         private final String name;
         private final Component label;
         private final String model;

         Entry(String var2, Component var3, String var4) {
            this.name = var2;
            this.label = var3;
            this.model = var4;
         }

         public void render(GuiGraphics var1, int var2, int var3, int var4, int var5, int var6, int var7, int var8, boolean var9, float var10) {
            Font var11 = BotList.this.screen.font;
            var1.drawString(var11, this.label, var4 + 2, var3 + 1, 16777215);
            int var12 = var5 - var11.width(this.label) - 12;
            if (!this.model.isEmpty() && var12 > 8) {
               String var13 = var11.plainSubstrByWidth(this.model, var12);
               var1.drawString(var11, var13, var4 + var5 - 4 - var11.width(var13), var3 + 1, 10526880);
            }
         }

         public boolean mouseClicked(double var1, double var3, int var5) {
            BotList.this.setSelected(this);
            BotList.this.screen.target = this.name;
            BotList.this.screen.modelList.show(this.model);
            return true;
         }

         public Component getNarration() {
            return this.label;
         }
      }
   }

   private static final class ModelList extends ObjectSelectionList<BotScreen.ModelList.Entry> {
      private final BotScreen screen;

      ModelList(BotScreen var1, int var2, int var3, int var4, int var5) {
         super(var1.minecraft, var2, var4 - var3, var3, 12);
         this.screen = var1;
         this.setX(var5);
         
         
      }

      void fill(BotNet.State var1) {
         String var2 = this.getSelected() == null ? null : ((BotScreen.ModelList.Entry)this.getSelected()).selector;
         ArrayList var3 = new ArrayList();
         var3.add(new BotScreen.ModelList.Entry("random", Component.translatable("ysm_testbots.gui.random")));

         for (String var5 : var1.models()) {
            var3.add(new BotScreen.ModelList.Entry(var5, Component.literal(var5)));
         }

         this.replaceEntries(var3);
         this.show(var2);
      }

      void show(@Nullable String var1) {
         BotScreen.ModelList.Entry var2 = this.children().stream().filter(var1x -> var1x.selector.equals(var1)).findFirst().orElse(null);
         this.setSelected(var2);
         if (var2 != null) {
            this.ensureVisible(var2);
         }
      }

      public int getRowWidth() {
         return this.width - 12;
      }

      protected int getScrollbarPosition() {
         return this.getRight() - 6;
      }

      final class Entry extends net.minecraft.client.gui.components.ObjectSelectionList.Entry<BotScreen.ModelList.Entry> {
         private final String selector;
         private final Component label;

         Entry(String var2, Component var3) {
            this.selector = var2;
            this.label = var3;
         }

         public void render(GuiGraphics var1, int var2, int var3, int var4, int var5, int var6, int var7, int var8, boolean var9, float var10) {
            Font var11 = ModelList.this.screen.font;
            var1.drawString(var11, var11.plainSubstrByWidth(this.label.getString(), var5 - 4), var4 + 2, var3 + 1, 16777215);
         }

         public boolean mouseClicked(double var1, double var3, int var5) {
            ModelList.this.setSelected(this);
            ModelList.this.screen.chooseModel(this.selector);
            return true;
         }

         public Component getNarration() {
            return this.label;
         }
      }
   }
}
