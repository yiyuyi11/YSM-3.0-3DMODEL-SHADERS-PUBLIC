package com.elfmcys.ysm.client.compat.conquest;

import com.elfmcys.ysm.api.annotation.MolangDependency;
import com.elfmcys.ysm.api.molang.MolangContextView;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.expression.annotation.BuiltinComponent;
import com.elfmcys.ysm.expression.annotation.BuiltinFunction;
import com.elfmcys.ysm.expression.host.EntityComponent;
import net.minecraft.world.entity.player.Player;

/**
 * Conquest's pose of the rendered player ({@link ConquestCompat#pose}, as of the last client tick): the flags 0 or 1,
 * the revive's progress and the bleed-out 0 to 1, and while being revived the side its reviver kneels on (-1 its
 * left to 1 its right, the way ysm.head_yaw turns). Published only with gd656conquest's pose API present.
 */
@BuiltinComponent(value = "ysm", dependencies = @MolangDependency(modId = "gd656conquest"))
public final class ConquestBuiltins implements EntityComponent<Player> {
    public ConquestBuiltins(AnimatableEntity<Player> owner) {}

    @BuiltinFunction("conquest_downed")
    public static boolean downed(MolangContextView<Player> context) {
        return has(context, ConquestCompat.DOWNED);
    }

    @BuiltinFunction("conquest_being_revived")
    public static boolean beingRevived(MolangContextView<Player> context) {
        return has(context, ConquestCompat.BEING_REVIVED);
    }

    @BuiltinFunction("conquest_reviving")
    public static boolean reviving(MolangContextView<Player> context) {
        return has(context, ConquestCompat.REVIVING);
    }

    @BuiltinFunction("conquest_calling_help")
    public static boolean callingHelp(MolangContextView<Player> context) {
        return has(context, ConquestCompat.CALLING_HELP);
    }

    @BuiltinFunction("conquest_revive_progress")
    public static float reviveProgress(MolangContextView<Player> context) {
        var pose = ConquestCompat.pose(context.subject().getUUID());
        return pose == null ? 0 : finite(pose.reviveProgress());
    }

    @BuiltinFunction("conquest_bleed_out")
    public static float bleedOut(MolangContextView<Player> context) {
        var pose = ConquestCompat.pose(context.subject().getUUID());
        return pose == null ? 0 : finite(pose.bleedOut());
    }

    @BuiltinFunction("conquest_reviver_side")
    public static float reviverSide(MolangContextView<Player> context) {
        var pose = ConquestCompat.pose(context.subject().getUUID());
        return pose == null ? 0 : pose.reviverSide();
    }

    private static boolean has(MolangContextView<Player> context, int flag) {
        var pose = ConquestCompat.pose(context.subject().getUUID());
        return pose != null && pose.has(flag);
    }

    /** A primitive float result must be finite: the API's 0 to 1, NaN read as 0. */
    private static float finite(float value) {
        return Float.isFinite(value) ? Math.max(0, Math.min(1, value)) : 0;
    }
}
