package com.elfmcys.ysm.config;

import com.elfmcys.ysm.natives.NativeRuntime;
import com.elfmcys.ysm.network.session.SessionMode;
import net.minecraftforge.common.ForgeConfigSpec;

public class ClientConfig {
    public static ForgeConfigSpec.BooleanValue DISCLAIMER_SHOW;
    public static ForgeConfigSpec.BooleanValue PRINT_ANIMATION_ROULETTE_MSG;
    public static ForgeConfigSpec.BooleanValue DISABLE_SELF_MODEL;
    public static ForgeConfigSpec.BooleanValue DISABLE_OTHER_MODEL;
    public static ForgeConfigSpec.BooleanValue DISABLE_SELF_HANDS;
    public static ForgeConfigSpec.BooleanValue DISABLE_PROJECTILE_MODEL;
    public static ForgeConfigSpec.BooleanValue DISABLE_VEHICLE_MODEL;
    public static ForgeConfigSpec.BooleanValue DISABLE_EXTERNAL_FIRST_PERSON_ANIM;
    public static ForgeConfigSpec.BooleanValue USE_COMPATIBILITY_RENDERER;
    public static ForgeConfigSpec.BooleanValue GPU_SKINNING;
    public static ForgeConfigSpec.DoubleValue SHADER_PACK_MESH_BRIGHTNESS;
    public static ForgeConfigSpec.BooleanValue TOON_UNDER_SHADER_PACK;
    public static ForgeConfigSpec.BooleanValue MODEL_SCREEN_EAGER_LOADING;
    public static ForgeConfigSpec.IntValue MODEL_RETENTION_COUNT;
    public static ForgeConfigSpec.IntValue MODEL_GPU_BUDGET_MB;
    public static ForgeConfigSpec.IntValue MODEL_CPU_CACHE_MB;
    public static ForgeConfigSpec.BooleanValue MODEL_PRELOAD;
    public static ForgeConfigSpec.IntValue CONVERSION_THREADS;
    public static ForgeConfigSpec.DoubleValue SOUND_VOLUME;
    public static ForgeConfigSpec.BooleanValue SHOW_MODEL_ID_FIRST;
    public static ForgeConfigSpec.BooleanValue ENABLE_SOPHISTICATED_BACKPACK_COMPAT;
    public static ForgeConfigSpec.BooleanValue ENABLE_PARCOOL_COMPAT;
    public static ForgeConfigSpec.BooleanValue ENABLE_CONQUEST_POSES;
    public static ForgeConfigSpec.EnumValue<SessionMode> NETWORK_SESSION_MODE;
    public static ForgeConfigSpec.BooleanValue OWN_CLOTH_ISLAND;
    public static ForgeConfigSpec.IntValue CLOTH_ISLAND_NEAREST;
    public static ForgeConfigSpec.DoubleValue CLOTH_ISLAND_DISTANCE;
    public static ForgeConfigSpec.IntValue CROWD_SPRING_RATE;
    public static ForgeConfigSpec.DoubleValue SPRINGS_OFF_DISTANCE;
    public static ForgeConfigSpec.IntValue SPRINGS_NEAREST;
    public static ForgeConfigSpec.DoubleValue PLAYER_SETUP_BUDGET_MS;
    public static ForgeConfigSpec.IntValue SHADOW_CASTER_NEAREST;
    public static ForgeConfigSpec.DoubleValue SHADOW_CASTER_DISTANCE;

    public static ForgeConfigSpec init() {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();
        init(builder);
        ExtraPlayerScreenConfig.init(builder);
        LoadingStateScreenConfig.init(builder);
        return builder.build();
    }

    public static void init(ForgeConfigSpec.Builder builder) {
        init(builder, NativeRuntime.deviceQuality());
    }

    static void init(ForgeConfigSpec.Builder builder, NativeRuntime.DeviceQuality deviceQuality) {
        var highEndDevice = deviceQuality == NativeRuntime.DeviceQuality.HIGH;
        builder.push("general");

        builder.comment("Whether to display disclaimer GUI");
        DISCLAIMER_SHOW = builder.define("DisclaimerShow", true);

        builder.comment("Whether to print animation roulette play message");
        PRINT_ANIMATION_ROULETTE_MSG = builder.define("PrintAnimationRouletteMsg", false);

        builder.comment("Prevents rendering of self player's model");
        DISABLE_SELF_MODEL = builder.define("DisableSelfModel", false);

        builder.comment("Prevents rendering of other player's model");
        DISABLE_OTHER_MODEL = builder.define("DisableOtherModel", false);

        builder.comment("Prevents rendering of self player's hand");
        DISABLE_SELF_HANDS = builder.define("DisableSelfHands", false);

        builder.comment("Prevents rendering of projectile model");
        DISABLE_PROJECTILE_MODEL = builder.define("DisableProjectileModel", false);

        builder.comment("Prevents rendering of vehicle model");
        DISABLE_VEHICLE_MODEL = builder.define("DisableVehicleModel", false);

        builder.comment("Disable first person animation from other mods.");
        DISABLE_EXTERNAL_FIRST_PERSON_ANIM = builder.define("DisableExternalFirstPersonAnim", false);

        builder.comment("If rendering errors occur, try turning on this.");
        USE_COMPATIBILITY_RENDERER = builder.define("UseCompatibilityRenderer", false);

        builder.comment("Skin and draw models in the world (and in shader pack shadows) on the graphics card with "
            + "compute shaders, instead of transforming every vertex on the CPU each frame. Needs OpenGL 4.3; without "
            + "it, or turned off, models are skinned on the CPU. Inventory and first-person models always are.");
        GPU_SKINNING = builder.define("GpuSkinning", true);

        builder.comment("Brightness of imported humanoid models (VRM, PMX, PMD, XPS) while a shader pack is in use. "
            + "Their textures are painted near white for cel shading, and a shader pack's sunlight on top washes "
            + "skin and cloth out to white. 1.0 leaves the textures as they are.");
        SHADER_PACK_MESH_BRIGHTNESS = builder.defineInRange("ShaderPackMeshBrightness", 0.85, 0.5, 1.0);

        builder.comment("Draw imported humanoids with the mod's own cel shader even while a shader pack is in use, "
            + "instead of handing them to the pack. The cel shading then keeps the model's Endfield-style ramps, rim "
            + "and specular exactly, at the cost of the pack's own sun and shadows on the model.");
        TOON_UNDER_SHADER_PACK = builder.define("ToonUnderShaderPack", false);

        builder.comment("Automatically prepare locally available models for the model selection screen.");
        MODEL_SCREEN_EAGER_LOADING = builder.define("ModelScreenEagerLoading", highEndDevice);

        builder.comment("Maximum number of unused model render targets retained in memory. Zero disables retention.");
        MODEL_RETENTION_COUNT =
            builder.defineInRange("ModelRetentionCount", highEndDevice ? 30 : 10, 0, Integer.MAX_VALUE);

        builder.comment("Video memory, in MB, that the textures of resident model render targets may take; unused "
            + "targets beyond it are released, least recently used first, even below ModelRetentionCount. A texture "
            + "shared by several targets counts once. Targets in use are never released. Zero disables the budget.");
        MODEL_GPU_BUDGET_MB = builder.defineInRange("ModelGpuBudgetMB", 768, 0, Integer.MAX_VALUE);

        builder.comment("Memory, in MB, for decoded model textures kept compressed so that loading a model again skips "
            + "decoding its images; the least recently used are dropped beyond it. Zero disables this cache.");
        MODEL_CPU_CACHE_MB = builder.defineInRange("ModelCpuCacheMB", 768, 0, Integer.MAX_VALUE);

        builder.comment("After joining a server, once its model list is ready, show the blocking \"model preload\" "
            + "screen: every server model not prepared in this game session gets its geometry baked (kept on disk), its "
            + "textures readied (BC7 copy fetched, otherwise decoded into ModelCpuCacheMB) and its expressions "
            + "prepared, the models worn nearby first, on every core but one. It can be skipped; a model that fails or "
            + "takes over 20 s is skipped. Nothing preloads once in the world. The JVM option -Dysm.preload=false "
            + "turns it off regardless.");
        MODEL_PRELOAD = builder.define("ModelPreload", true);

        builder.comment("Model conversions (imports of PMX, VRM and other raw models) that run at once. Each one also "
            + "reserves an estimate of its memory, all together at most 40% of the maximum heap and no more than the "
            + "memory the system has available; the next one waits until memory is released, and one always runs. "
            + "New conversions wait while a world loads and for a few seconds after joining.");
        CONVERSION_THREADS = builder.defineInRange("ConversionThreads", 2, 1, 8);

        builder.comment("The amount of volume when the animation is played.");
        SOUND_VOLUME = builder.defineInRange("SoundVolume", 100.0, 0.0, 100.0);

        builder.comment(
            "Whether to display model ID first in the model selection screen, instead of the model name filled in by the model author.");
        SHOW_MODEL_ID_FIRST = builder.define("ShowModelIdFirst", false);

        builder.pop();

        builder.push("network");
        builder.comment("AUTO uses the game-server YSM session when its channel is present.");
        builder.comment("LOCAL declines the server session and keeps the local catalog.");
        NETWORK_SESSION_MODE = builder.defineEnum("SessionMode", SessionMode.AUTO);
        builder.pop();

        builder.push("physics");
        builder.comment("Whether your own model runs its XPBD cloth island (models with \"cloth_solver\": \"xpbd\"); "
            + "off, it runs the default springs, as the model would without that key.");
        OWN_CLOTH_ISLAND = builder.define("OwnClothIsland", true);
        builder.comment("How many other players, nearest first, run their XPBD cloth island; the others run the "
            + "default springs (switching blends over 0.2 s).");
        CLOTH_ISLAND_NEAREST = builder.defineInRange("ClothIslandNearest", 2, 0, 64);
        builder.comment("Other players farther than this many blocks never run the cloth island.");
        CLOTH_ISLAND_DISTANCE = builder.defineInRange("ClothIslandDistance", 16.0, 0.0, 256.0);
        builder.comment("Steps per second of the springs of other players without the cloth island, drawn smoothly "
            + "between steps (120 is the full rate; 30 takes about a quarter of the time).");
        CROWD_SPRING_RATE = builder.defineInRange("CrowdSpringRate", 30, 10, 120);
        builder.comment("Other players farther than this many blocks have no springs at all: hair and clothes follow "
            + "the animation, and their springs restart from it when they come nearer. 0 never turns them off.");
        SPRINGS_OFF_DISTANCE = builder.defineInRange("SpringsOffDistance", 24.0, 0.0, 1024.0);
        builder.comment("Only this many other players, nearest first, have springs; 0 means no limit.");
        SPRINGS_NEAREST = builder.defineInRange("SpringsNearest", 0, 0, 1024);
        builder.comment("Milliseconds per client tick for setting up players whose models just became ready; the "
            + "others stay hidden until a later tick sets them up, instead of all at once in one hitch.");
        PLAYER_SETUP_BUDGET_MS = builder.defineInRange("PlayerSetupBudgetMs", 2.0, 0.0, 50.0);
        builder.comment("Under a shader pack, how many other players, nearest first, cast shadows; your own model "
            + "always does. Shadows reuse the frame's pose (never posed twice).");
        SHADOW_CASTER_NEAREST = builder.defineInRange("ShadowCasterNearest", 4, 0, 1024);
        builder.comment("Under a shader pack, other players farther than this many blocks cast no shadow.");
        SHADOW_CASTER_DISTANCE = builder.defineInRange("ShadowCasterDistance", 16.0, 0.0, 1024.0);
        builder.pop();

        builder.push("Integration");
        ENABLE_SOPHISTICATED_BACKPACK_COMPAT = builder.define("SophisticatedBackpack", true);
        ENABLE_PARCOOL_COMPAT = builder.define("Parcool", true);
        builder.comment("With gd656conquest: YSM models show its downed, being revived and reviving poses themselves "
            + "(the imported humanoids' rule clips) instead of conquest's PlayerAnimator poses.");
        ENABLE_CONQUEST_POSES = builder.define("ConquestPoses", true);
        builder.pop();
    }
}
