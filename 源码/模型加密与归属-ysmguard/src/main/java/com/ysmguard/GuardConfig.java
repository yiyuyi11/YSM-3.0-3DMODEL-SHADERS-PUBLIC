package com.ysmguard;

import net.minecraftforge.common.ForgeConfigSpec;

/** Server config: {@code <world>/serverconfig/ysmguard-server.toml}. */
public final class GuardConfig {
    public enum ContentPolicy { WORN, OPEN }

    public static final ForgeConfigSpec SPEC;
    private static final ForgeConfigSpec.BooleanValue REQUIRE_CLIENT_MOD;
    private static final ForgeConfigSpec.BooleanValue ADMINS_USE_ALL_MODELS;
    private static final ForgeConfigSpec.BooleanValue PROTECT_BUILTIN_MODELS;
    private static final ForgeConfigSpec.EnumValue<ContentPolicy> CONTENT_POLICY;

    static {
        var builder = new ForgeConfigSpec.Builder();
        builder.comment("Refuse clients without ysmguard. With false such clients may join, but YSM data (models)",
            "travels to them unencrypted.");
        REQUIRE_CLIENT_MOD = builder.define("RequireClientMod", true);
        builder.comment("Operators (permission level >= 2, YSM's admin level) may select every model, also with",
            "/ysm model set on themselves, without /ysm auth grants.");
        ADMINS_USE_ALL_MODELS = builder.define("AdminsUseAllModels", true);
        builder.comment("false (default): YSM's built-in models stay public, as upstream YSM designs them.",
            "true: treat them (except the built-in 'default') like models matched by YSM's RestrictedModelList:",
            "only admins and players granted with /ysm auth may use them (the ysmguard 1.0.0 behaviour).",
            "Models in ysm/model are restricted through RestrictedModelList in ysm-server.toml.",
            "Restart the server after changing this.");
        PROTECT_BUILTIN_MODELS = builder.define("ProtectBuiltinModels", false);
        builder.comment("Who may download a restricted model's runtime content (mesh, textures, animations):",
            "WORN = admins, the owner/granted players, and anyone while some online player is wearing the model",
            "       (so everyone still sees everyone's model);",
            "OPEN = YSM's own rule (any player may download any model unless YSM's RestrictedAuth is true).");
        CONTENT_POLICY = builder.defineEnum("ContentPolicy", ContentPolicy.WORN);
        SPEC = builder.build();
    }

    private GuardConfig() {}

    public static boolean requireClientMod() {
        return get(REQUIRE_CLIENT_MOD, true);
    }

    public static boolean adminsUseAllModels() {
        return get(ADMINS_USE_ALL_MODELS, true);
    }

    public static boolean protectBuiltinModels() {
        return get(PROTECT_BUILTIN_MODELS, false);
    }

    public static ContentPolicy contentPolicy() {
        try {
            return CONTENT_POLICY.get();
        } catch (IllegalStateException notLoaded) {
            return ContentPolicy.WORN;
        }
    }

    private static boolean get(ForgeConfigSpec.BooleanValue value, boolean fallback) {
        try {
            return value.get();
        } catch (IllegalStateException notLoaded) {
            return fallback;
        }
    }
}
