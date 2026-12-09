package com.ysmfit.fitbox.mixin;

import com.ysmfit.fitbox.PlayerFit;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Player#getDimensions(Pose) (getDimensions) and Player#getStandingEyeHeight (getStandingEyeHeight) answer the fitted box. Every
 * vanilla size decision goes through them: refreshDimensions, and canEnterPose / getBoundingBoxForPose, which
 * Player#updatePlayerPose uses to refuse a pose (standing up, leaving the crawl) when the fitted box for it would not
 * fit. SRG names with remap = false: the jar is built without a refmap.
 *
 * <p>The fitted box keeps the vanilla box's own attachment points ({@link PlayerFit#attached}: the VEHICLE point that
 * seats a rider on every vehicle since 1.20.5).
 */
@Mixin(Player.class)
public abstract class PlayerMixin implements PlayerFit.Holder {
    @Unique
    private PlayerFit ysmFitbox$state;

    @Override
    public PlayerFit ysmFitbox$fit() {
        var s = ysmFitbox$state;
        if (s == null) {
            s = new PlayerFit();
            ysmFitbox$state = s;
        }
        return s;
    }

    @Inject(method = "getDefaultDimensions", at = @At("RETURN"), cancellable = true)
    private void ysmFitbox$dimensions(Pose pose, CallbackInfoReturnable<EntityDimensions> cir) {
        Player player = (Player)(Object)this;
        var fit = PlayerFit.applied(player);
        if (fit == null) return;
        var dimensions = fit.dimensions(player, pose);
        float eye = fit.eye(player, pose);
        if (dimensions == null && Float.isNaN(eye)) return;
        var vanilla = cir.getReturnValue();
        dimensions = dimensions == null ? vanilla : PlayerFit.attached(dimensions, vanilla);
        cir.setReturnValue(Float.isNaN(eye) ? dimensions : dimensions.withEyeHeight(eye));
    }
}
