package com.slowwalk;

import net.minecraftforge.common.ForgeConfigSpec;

/** config/slowwalk-client.toml */
public final class SlowWalkConfig {
    public static final ForgeConfigSpec SPEC;
    public static final ForgeConfigSpec.DoubleValue WALK_SPEED;
    public static final ForgeConfigSpec.BooleanValue HOLD_MODE;
    public static final ForgeConfigSpec.BooleanValue SHOW_HUD;

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();
        WALK_SPEED = builder
            .comment("Ground speed while slow walk is on, blocks per second (vanilla walking: 4.317).",
                "Default 1.22: Arknights: Endfield's walk (1.02 m/s in the game, 1.2 blocks to its metre at the size of"
                    + " YSM's Endfield models).",
                "YSM plays the Endfield walk alone up to the model's own walk speed (Pelica 1.22) at the game's cadence,"
                    + " blends towards the jog up to 4.0; a model's own walk clip steps at speed / 4.317 of its rate.")
            .defineInRange("walkSpeed", SpeedMath.ENDFIELD_WALK_SPEED, 0.86, SpeedMath.WALK_SPEED);
        HOLD_MODE = builder
            .comment("false: the key toggles slow walk. true: slow walk only while the key is held.")
            .define("holdMode", false);
        SHOW_HUD = builder
            .comment("Show a \"Slow walk\" hint next to the hotbar while slow walk is on.")
            .define("showHud", true);
        SPEC = builder.build();
    }

    private SlowWalkConfig() {
    }
}
