package com.ysmtest.bots;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.AuthModelsCapabilityProvider;
import com.elfmcys.ysm.capability.ModelInfoCapability;
import com.elfmcys.ysm.capability.ModelInfoCapabilityProvider;
import com.elfmcys.ysm.capability.ModelSelectionService;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.snapshot.ServerCatalog;
import com.elfmcys.ysm.model.catalog.source.ModelSelector.Result;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.elfmcys.ysm.model.session.server.state.Selection;
import com.elfmcys.ysm.model.session.server.state.Selection.IntrinsicDefault;
import com.elfmcys.ysm.model.session.server.state.Selection.Model;
import com.elfmcys.ysm.model.upload.PlayerUploads;
import com.elfmcys.ysm.network.forge.SessionProtocolHandler;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

final class YsmModels {
   static final String RANDOM = "random";
   static final String DEFAULT = "default";

   private YsmModels() {
   }

   static Optional<ServerCatalog> catalog() {
      return YesSteveModel.isAvailable() ? ServerModelService.current().flatMap(ServerModelService::catalog) : Optional.empty();
   }

   static List<String> selectors() {
      return catalog()
         .map(
            var0 -> Stream.concat(Stream.of("default"), var0.catalog().byLocation().keySet().stream().map(CatalogLocation::value).sorted()).distinct().toList()
         )
         .orElse(List.of());
   }

   static String describe(ServerPlayer var0) {
      ModelInfoCapability var1 = capability(var0);
      ServerCatalog var2 = catalog().orElse(null);
      return var1 != null && var2 != null && var1.getModelId() != null ? displayId(var1.getModelId(), var2) : "-";
   }

   /** Gives the bot the model a player joining now gets (YSM's DefaultModelPath and DefaultModelTexture). */
   static boolean applyDefault(ServerPlayer bot) {
      ModelInfoCapability capability = capability(bot);
      ServerCatalog catalog = catalog().orElse(null);
      if (capability == null || catalog == null) {
         return false;
      }
      // YSM's own first-join choice (made on a blank capability: the bot's may already hold one) with the grants YSM
      // gives a player (own uploads and /ysm auth models), then committed through the /ysm model set entry.
      Set<ModelId> grants = PlayerUploads.grants(catalog.catalog(), bot.getUUID());
      AuthModelsCapabilityProvider.find(bot).ifPresent(auth -> grants.addAll(auth.getAuthModels()));
      ModelInfoCapability joining = new ModelInfoCapability();
      ModelSelectionService.initialize(joining, catalog.catalog(), grants);
      return SessionProtocolHandler.applyCommandSelection(bot, capability, joining.selection().selection());
   }

   static Component apply(List<? extends ServerPlayer> var0, String var1) {
      ServerCatalog var2 = catalog().orElse(null);
      if (var2 == null) {
         return Component.translatableWithFallback("ysm_testbots.msg.no_ysm", "YSM has no model catalog on this server").withStyle(ChatFormatting.RED);
      } else {
         boolean var3 = "random".equalsIgnoreCase(var1);
         Selection var4 = null;
         if (!var3) {
            Result var5 = var2.resolvePath(var1);
            PublishedModelId var6 = (PublishedModelId)var5.found().orElse(null);
            var4 = var6 == null ? null : selection(var2, var6);
            if (var4 == null) {
               return Component.translatableWithFallback(
                     "ysm_testbots.msg.model_failed", "Cannot apply %s: %s", new Object[]{var1, var6 == null ? var5.message() : "not in the catalog"}
                  )
                  .withStyle(ChatFormatting.RED);
            }
         }

         List<ModelId> var12 = var3 ? new ArrayList(new LinkedHashSet(var2.catalog().byLocation().values())) : List.of();
         Random var13 = new Random();
         int var7 = 0;

         for (ServerPlayer var9 : var0) {
            ModelInfoCapability var10 = capability(var9);
            Object var11 = !var3
               ? var4
               : (var12.isEmpty() ? new IntrinsicDefault() : selection(var2, PublishedModelId.model((ModelId)var12.get(var13.nextInt(var12.size())))));
            if (var10 != null && var11 != null && SessionProtocolHandler.applyCommandSelection(var9, var10, (Selection)var11)) {
               var7++;
            }
         }

         return var3
            ? Component.translatableWithFallback("ysm_testbots.msg.random_applied", "Random models applied to %s of %s bot(s)", new Object[]{var7, var0.size()})
            : Component.translatableWithFallback("ysm_testbots.msg.model_applied", "%s applied to %s of %s bot(s)", new Object[]{var1, var7, var0.size()});
      }
   }

   @Nullable
   private static Selection selection(ServerCatalog var0, PublishedModelId var1) {
      return (Selection)(var1.isIntrinsicDefault()
         ? new IntrinsicDefault()
         : (Selection)var0.find(var1).map(var0x -> new Model(var0x.representation().modelId(), texture(var0x))).orElse(null));
   }

   /** The model's catalog address ("default" for YSM's intrinsic default), else its id. */
   private static String displayId(PublishedModelId id, ServerCatalog catalog) {
      return id.isIntrinsicDefault() ? DEFAULT : catalog.find(id).map(model -> model.location().value()).orElse(id.toString());
   }

   private static String texture(ManagedContainer var0) {
      Set<String> var1 = var0.view().getPlayer().getTextureNames();
      String var2 = var0.view().getMetadata().getSettings().defaultTexture().orElse("");
      return var1.contains(var2) ? var2 : var1.stream().sorted().findFirst().orElse("");
   }

   @Nullable
   private static ModelInfoCapability capability(ServerPlayer var0) {
      return (ModelInfoCapability)ModelInfoCapabilityProvider.find(var0).orElse(null);
   }
}
