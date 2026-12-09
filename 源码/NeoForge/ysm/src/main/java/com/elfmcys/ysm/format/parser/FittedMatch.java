package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/**
 * Whether a clip a shipped file carries is the importer's fitted form of it, to rounding. The fitted clips are made
 * again at every import from the finished skeleton and mesh, which pass through the native library (the anti-clip
 * push-out among others): its floating point differs per platform and compiler, so a value can land on the other side
 * of a rounding step (a Windows conversion of the unchanged aglina file found "tac:aim:rifle is not the fitted clip"
 * where Linux matched all 190 clips). Numbers, those inside Molang text too, count as equal within
 * {@value #TOLERANCE}; keys, sizes and every other character must be equal.
 */
final class FittedMatch {
    /** Largest difference of two numbers taken as the same value: one step of the clips' coarsest rounding. */
    static final double TOLERANCE = 0.011;
    private static final Pattern NUMBER = Pattern.compile("-?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?");

    private FittedMatch() {}

    /** Where {@code shipped} first differs from {@code fitted} beyond rounding, both values; null if nowhere. */
    @Nullable
    static String mismatch(@Nullable JsonElement fitted, @Nullable JsonElement shipped) {
        return mismatch(fitted, shipped, "");
    }

    @Nullable
    private static String mismatch(@Nullable JsonElement a, @Nullable JsonElement b, String at) {
        var noA = a == null || a.isJsonNull();
        var noB = b == null || b.isJsonNull();
        if (noA || noB) {
            return noA == noB ? null : at + ": " + a + " vs " + b;
        }
        if (a.isJsonObject() && b.isJsonObject()) {
            var x = a.getAsJsonObject();
            var y = b.getAsJsonObject();
            if (!x.keySet().equals(y.keySet())) {
                return at + ": keys " + x.keySet() + " vs " + y.keySet();
            }
            for (var key : x.keySet()) {
                var found = mismatch(x.get(key), y.get(key), at + "/" + key);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }
        if (a.isJsonArray() && b.isJsonArray()) {
            var x = a.getAsJsonArray();
            var y = b.getAsJsonArray();
            if (x.size() != y.size()) {
                return at + ": " + x.size() + " vs " + y.size() + " values";
            }
            for (var i = 0; i < x.size(); i++) {
                var found = mismatch(x.get(i), y.get(i), at + "[" + i + "]");
                if (found != null) {
                    return found;
                }
            }
            return null;
        }
        if (a.isJsonPrimitive() && b.isJsonPrimitive() && same(a.getAsJsonPrimitive(), b.getAsJsonPrimitive())) {
            return null;
        }
        return at + ": " + a + " vs " + b;
    }

    private static boolean same(JsonPrimitive a, JsonPrimitive b) {
        if (a.equals(b)) {
            return true;
        }
        if (a.isBoolean() || b.isBoolean()) {
            return false;
        }
        // Numbers and Molang text alike: the text between the numbers equal, the numbers within the tolerance.
        var x = a.getAsString();
        var y = b.getAsString();
        var numbersX = new ArrayList<Double>();
        var numbersY = new ArrayList<Double>();
        return NUMBER.matcher(x).replaceAll(m -> record(numbersX, m.group()))
            .equals(NUMBER.matcher(y).replaceAll(m -> record(numbersY, m.group())))
            && close(numbersX, numbersY);
    }

    private static String record(List<Double> numbers, String number) {
        numbers.add(Double.parseDouble(number));
        return "#";
    }

    private static boolean close(List<Double> x, List<Double> y) {
        for (var i = 0; i < x.size(); i++) {
            if (!(Math.abs(x.get(i) - y.get(i)) <= TOLERANCE)) {
                return false;
            }
        }
        return true;
    }
}
