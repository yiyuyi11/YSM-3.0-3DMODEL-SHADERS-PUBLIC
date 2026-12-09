package com.ysmnpr.endfield;

import java.util.ArrayList;
import java.util.List;

/**
 * Offline test of {@link PackageBudget} (no Minecraft, no test framework): tools/budget-check.sh compiles and runs it.
 * LRU order under the budget, the 2 s grace, idle expiry, and never a package drawn this frame or the generic one.
 */
public final class PackageBudgetTest {
    private static final long S = 1_000_000_000L;
    private static final long MB = 1L << 20;
    private static final long IDLE = 180 * S;
    private static final long RECENT = 2 * S;
    /** An arbitrary clock: System.nanoTime() may start anywhere, negative included. */
    private static final long NOW = -7_000 * S;
    private static final long FRAME = 90_000L;
    private static int failures;

    private PackageBudgetTest() {}

    public static void main(String[] args) {
        // five 100 MB packages: drawn 50, 20, 10 and 1 s ago, and in this frame
        var five = List.of(r("a", 100, 50, 3000), r("b", 100, 20, 1200), r("c", 100, 10, 600), r("d", 100, 1, 60),
            r("e", 100, 0, 0));
        var out = run("five x 100 MB, budget 300 MB", five, 300, IDLE);
        check("over budget: the two least recently drawn go, oldest first", keys(out).equals(List.of("a", "b")));
        check("budget evictions say BUDGET", out.stream().allMatch(e -> e.reason() == PackageBudget.Reason.BUDGET));
        check("an eviction reports how long the package was not drawn", out.get(0).idleNanos() == 50 * S);
        out = run("five x 100 MB, budget 50 MB", five, 50, IDLE);
        check("far over budget: a, b, c go; d (drawn 1 s ago) and e (this frame) stay over it",
            keys(out).equals(List.of("a", "b", "c")));
        out = run("five x 100 MB, budget 0 MB", five, 0, IDLE);
        check("budget 0: only the packages drawn in the last 2 s stay", keys(out).equals(List.of("a", "b", "c")));
        out = run("five x 100 MB, budget 500 MB", five, 500, IDLE);
        check("within the budget: nothing goes", out.isEmpty());
        var shuffled = List.of(r("c", 100, 10, 600), r("e", 100, 0, 0), r("a", 100, 50, 3000), r("d", 100, 1, 60),
            r("b", 100, 20, 1200));
        out = run("the same five in another order, budget 150 MB", shuffled, 150, IDLE);
        check("the order of the table does not matter: least recently drawn first",
            keys(out).equals(List.of("a", "b", "c")));

        // idle expiry
        var idle = List.of(r("old", 10, 181, 10_000), r("fresh", 10, 179, 9_000));
        out = run("idle 180 s, budget 1024 MB", idle, 1024, IDLE);
        check("not drawn for 181 s: goes though under the budget; 179 s: stays", keys(out).equals(List.of("old")));
        check("idle evictions say IDLE", out.get(0).reason() == PackageBudget.Reason.IDLE);
        out = run("idle 0 (off), budget 1024 MB", idle, 1024, 0L);
        check("packageIdleSeconds 0: nothing goes by time", out.isEmpty());
        var mixed = List.of(r("stale", 200, 200, 12_000), r("lru", 100, 30, 1_800), r("new", 100, 3, 180));
        out = run("an idle 200 MB package and two others, budget 220 MB", mixed, 220, IDLE);
        check("the idle eviction counts toward the budget: nothing else goes", keys(out).equals(List.of("stale")));
        out = run("the same, budget 150 MB", mixed, 150, IDLE);
        check("then the least recently drawn of the rest", keys(out).equals(List.of("stale", "lru")));

        // never a package drawn in this frame, never the generic one
        var current = List.of(new PackageBudget.Resident<>("now", 300 * MB, NOW - 400 * S, FRAME, false));
        out = run("drawn in this frame, clock says 400 s ago, budget 0 MB", current, 0, IDLE);
        check("a package drawn in this frame stays (idle and over budget)", out.isEmpty());
        var generic = new PackageBudget.Resident<>("generic", 50 * MB, NOW - 1_000 * S, 0L, true);
        out = run("generic alone, not drawn for 1000 s, budget 0 MB", List.of(generic), 0, IDLE);
        check("the generic package never goes", out.isEmpty());
        out = run("generic (50 MB) and one 100 MB package, budget 120 MB", List.of(generic, r("x", 100, 30, 1_800)),
            120, IDLE);
        check("the generic package's bytes do not count", out.isEmpty());
        out = run("the same, budget 60 MB", List.of(generic, r("x", 100, 30, 1_800)), 60, IDLE);
        check("over budget the package goes, the generic one stays", keys(out).equals(List.of("x")));

        System.out.println(failures == 0 ? "PackageBudget: all checks passed" : "PackageBudget: " + failures
            + " check(s) FAILED");
        if (failures != 0) {
            System.exit(1);
        }
    }

    /** A package of {@code mb} MB last drawn {@code secondsAgo} s and {@code framesAgo} frames ago. */
    private static PackageBudget.Resident<String> r(String key, long mb, long secondsAgo, long framesAgo) {
        return new PackageBudget.Resident<>(key, mb * MB, NOW - secondsAgo * S, FRAME - framesAgo, false);
    }

    private static List<PackageBudget.Eviction<String>> run(String title,
        List<PackageBudget.Resident<String>> residents, long budgetMB, long idleNanos) {
        var out = PackageBudget.select(residents, NOW, FRAME, budgetMB * MB, idleNanos, RECENT);
        var shown = new ArrayList<String>();
        for (var e : out) {
            shown.add(e.key() + " (" + e.reason() + ", " + e.bytes() / MB + " MB, " + e.idleNanos() / S + " s)");
        }
        System.out.println(title + " -> " + (shown.isEmpty() ? "nothing" : String.join(", ", shown)));
        return out;
    }

    private static List<String> keys(List<PackageBudget.Eviction<String>> evictions) {
        return evictions.stream().map(PackageBudget.Eviction::key).toList();
    }

    private static void check(String name, boolean ok) {
        System.out.println("  " + (ok ? "ok   " : "FAIL ") + name);
        if (!ok) {
            failures++;
        }
    }
}
