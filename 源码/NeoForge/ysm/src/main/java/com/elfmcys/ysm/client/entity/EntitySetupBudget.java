package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.config.ClientConfig;

/**
 * Per demand tick, the time installing other players' models may take (config PlayerSetupBudgetMs): a crowd whose models
 * become ready together (ten players spawning at once) installs a few per tick instead of all in one hitch. The first
 * installation of a tick always runs; a player waiting for a later tick stays hidden rather than showing the default
 * model ({@link EntityModelDemand}), but never longer than {@link EntityModelDemand#SETUP_DEFER_CAP_MILLIS}: after that
 * it installs whatever the budget says. Main thread only.
 */
public final class EntitySetupBudget {
    private static long spentNanos;
    private static int installed;

    private EntitySetupBudget() {
    }

    /** Starts a demand tick's budget (ClientDemandCoordinator, before its entity scopes advance). */
    public static void beginPass() {
        spentNanos = 0;
        installed = 0;
    }

    /** Whether another installation fits this tick. */
    static boolean admits() {
        return installed == 0 || spentNanos < budgetNanos();
    }

    /** Records an installation's time. */
    static void charge(long nanos) {
        spentNanos += nanos;
        installed++;
    }

    private static long budgetNanos() {
        try {
            return (long)(ClientConfig.PLAYER_SETUP_BUDGET_MS.get() * 1_000_000L);
        } catch (IllegalStateException | NullPointerException e) {
            return 2_000_000L; // config not loaded yet: the default
        }
    }
}
