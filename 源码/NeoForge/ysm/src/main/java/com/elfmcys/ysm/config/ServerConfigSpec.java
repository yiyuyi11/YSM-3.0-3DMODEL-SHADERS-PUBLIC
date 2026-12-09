package com.elfmcys.ysm.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.model.session.server.RestrictedModelPolicy;
import java.util.List;
import net.neoforged.fml.config.IConfigSpec;
import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * Validates raw candidates before Forge correction can erase policy errors.
 *
 * <p>
 * Execution: acceptance and reload callbacks serialize on this instance. Policy reads return an immutable snapshot;
 * null means no valid candidate is available. Rejected candidates leave accepted values and policy unchanged. Values
 * stay readable once loaded, also after the server unloads its config (as on 1.20.1); the client has NeoForge's
 * default server config from startup on. A first file with an invalid policy still serves its other values, so a
 * dedicated server starts with publication sealed instead of failing every value read.
 *
 * <p>
 * Seam: establishes raw candidate acceptance in [configuration
 * publication](docs/architecture/model-management/sessions/overview.md#配置与目录发布).
 */
public final class ServerConfigSpec implements IConfigSpec {
    private final ModConfigSpec values;
    private volatile RestrictedModelPolicy policy;

    ServerConfigSpec(ModConfigSpec values) {
        this.values = values;
    }

    @org.jetbrains.annotations.Nullable
    public RestrictedModelPolicy policy() {
        return policy;
    }

    @Override
    public boolean isEmpty() {
        return values.isEmpty();
    }

    @Override
    public void validateSpec(net.neoforged.fml.config.ModConfig config) {
        values.validateSpec(config);
    }

    @Override
    public synchronized void acceptConfig(@org.jetbrains.annotations.Nullable ILoadedConfig candidate) {
        if (candidate == null) {
            // Unloaded with its server: publication seals, the last accepted values stay readable.
            policy = null;
            return;
        }
        try {
            var next = RestrictedModelPolicy.parse(candidatePolicy(candidate.config()));
            values.acceptConfig(candidate);
            policy = next;
        } catch (IllegalArgumentException invalid) {
            YesSteveModel.LOGGER.error("Rejected server configuration; the previous policy remains active", invalid);
            // 1.21's ILoadedConfig is sealed, so no in-memory defaults can stand in as on 1.20.1. Taken only when the
            // values need no correction: the candidate's invalid policy is never rewritten into the file.
            if (!values.isLoaded() && values.isCorrect(candidate.config())) {
                values.acceptConfig(candidate);
            }
        }
    }

    private static Object candidatePolicy(UnmodifiableConfig candidate) {
        return candidate.contains("RestrictedModelList") ? candidate.getRaw("RestrictedModelList") : List.of();
    }

    // Invalid policy must bypass the watcher correction/save step and reach afterReload unchanged.
    @Override
    public boolean isCorrect(com.electronwill.nightconfig.core.UnmodifiableCommentedConfig candidate) {
        try {
            RestrictedModelPolicy.parse(candidatePolicy(candidate));
            return values.isCorrect(candidate);
        } catch (IllegalArgumentException invalid) {
            return true;
        }
    }

    @Override
    public void correct(CommentedConfig candidate) {
        try {
            RestrictedModelPolicy.parse(candidatePolicy(candidate));
            values.correct(candidate);
        } catch (IllegalArgumentException invalid) {
            return;
        }
    }

}
