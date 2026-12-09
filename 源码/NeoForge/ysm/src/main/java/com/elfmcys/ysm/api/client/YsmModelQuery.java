package com.elfmcys.ysm.api.client;

import com.elfmcys.ysm.client.renderer.BoneRoles;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Where YSM draws an entity's model, for other mods' cameras (render thread only). Answers come from the entity's
 * latest frame drawn in the level (no inventory, shadow pass or first-person mod draw), at most three frames old.
 */
public final class YsmModelQuery {
    private YsmModelQuery() {}

    /** Whether YSM currently draws the entity with a YSM model. */
    public static boolean hasModel(Entity entity) {
        return BoneRoles.drawn(entity);
    }

    /**
     * The world-space pivot of the model's bone with that role, moved with the entity to partialTick: "head" (Head),
     * "chest" (the shoulders' centre) or "pelvis" (AllBody); null when the entity is not drawn with a YSM model, its
     * model has no such bone or the role is unknown.
     */
    @Nullable
    public static Vec3 boneWorldPosition(Entity entity, String role, float partialTick) {
        var index = switch (role) {
            case "head" -> BoneRoles.HEAD;
            case "chest" -> BoneRoles.CHEST;
            case "pelvis" -> BoneRoles.PELVIS;
            default -> -1;
        };
        return index < 0 ? null : BoneRoles.position(entity, index, partialTick);
    }
}
