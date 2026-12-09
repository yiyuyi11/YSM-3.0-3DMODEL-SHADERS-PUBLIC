package com.elfmcys.ysm.format.parser;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Clean-up of MMD-family models (PMX, PMD, XPS) before conversion, for the frame rate; VRM models are left alone.
 *
 * <p>
 * Hair highlight shells: a second copy of the hair geometry with a mostly transparent highlight texture
 * ({@code MI_Hair1+} over {@code MI_Hair1} in Wuthering Waves exports), which MMD needs for its highlight streaks and
 * endfield_npr draws itself. Their triangles go: 63k of the 335k of 莉莉护士服. They also sat at the same positions as
 * the hair in another material, and the LOD simplifier never collapses across a material border, so its 0.5% level
 * kept 138k triangles (13k without the shells).
 */
final class MmdCleanup {
    /** A highlight shell's texture has at least this share of transparent texels. */
    private static final float SHELL_TRANSPARENT = 0.85f;
    /** A shell copies its hair: at least this share of its triangles lie at hair triangle positions. */
    private static final float SHELL_MATCH = 0.95f;

    private record Shell(String name, int triangles) {
    }

    private MmdCleanup() {}

    /** Drops the triangles of hair highlight shells; returns how many went. */
    static int apply(HumanoidSource source) throws IOException {
        var shells = dropHighlightShells(source, new IdentityHashMap<>());
        var dropped = shells.stream().mapToInt(Shell::triangles).sum();
        if (dropped > 0) {
            System.out.println("[YSM] MMD cleanup: " + dropped + " triangles of hair highlight shells "
                + shells.stream().map(Shell::name).toList() + " dropped");
        }
        return dropped;
    }

    private static List<Shell> dropHighlightShells(HumanoidSource source, Map<HumanoidTexture, Boolean> transparent)
        throws IOException {
        var materialCount = source.materials.size();
        var counts = new int[materialCount];
        var keys = new LongOpenHashSet[materialCount];
        for (var t = 0; t < source.triangleMaterials.size(); t++) {
            var material = source.triangleMaterials.getInt(t);
            counts[material]++;
            if (keys[material] == null) {
                keys[material] = new LongOpenHashSet();
            }
            keys[material].add(triangleKey(source, t));
        }
        var drop = new boolean[materialCount];
        var shells = new ArrayList<Shell>();
        for (var m = 0; m < materialCount; m++) {
            var shell = source.materials.get(m);
            if (counts[m] == 0 || shell.texture() == null || !mostlyTransparent(shell.texture(), transparent)) {
                continue;
            }
            for (var n = 0; n < materialCount; n++) {
                var base = source.materials.get(n);
                if (n == m || counts[n] == 0 || drop[n]
                    || !HumanoidImport.Layout.HAIR_NAME.matcher(shell.name() + " " + base.name()).find()
                    || base.texture() != null && mostlyTransparent(base.texture(), transparent)) {
                    continue;
                }
                var matched = 0;
                for (var key : keys[m]) {
                    if (keys[n].contains(key)) {
                        matched++;
                    }
                }
                if (matched >= SHELL_MATCH * keys[m].size()) {
                    drop[m] = true;
                    shells.add(new Shell(shell.name(), counts[m]));
                    break;
                }
            }
        }
        if (shells.isEmpty()) {
            return shells;
        }
        var triangles = new IntArrayList(source.triangles.size());
        var materials = new IntArrayList(source.triangleMaterials.size());
        for (var t = 0; t < source.triangleMaterials.size(); t++) {
            var material = source.triangleMaterials.getInt(t);
            if (!drop[material]) {
                materials.add(material);
                triangles.add(source.triangles.getInt(t * 3));
                triangles.add(source.triangles.getInt(t * 3 + 1));
                triangles.add(source.triangles.getInt(t * 3 + 2));
            }
        }
        source.triangles.clear();
        source.triangles.addAll(triangles);
        source.triangleMaterials.clear();
        source.triangleMaterials.addAll(materials);
        return shells;
    }

    /** The triangle's corner positions, sorted and rounded to 0.1 mm, hashed: equal for a copy at the same place. */
    private static long triangleKey(HumanoidSource source, int triangle) {
        var corners = new long[3];
        for (var c = 0; c < 3; c++) {
            var vertex = source.triangles.getInt(triangle * 3 + c);
            var key = 1469598103934665603L;
            for (var axis = 0; axis < 3; axis++) {
                key = (key ^ Math.round(source.positions.getFloat(vertex * 3 + axis) * 10000.0)) * 1099511628211L;
            }
            corners[c] = key;
        }
        java.util.Arrays.sort(corners);
        return (corners[0] * 31 + corners[1]) * 31 + corners[2];
    }

    private static boolean mostlyTransparent(HumanoidTexture texture, Map<HumanoidTexture, Boolean> cache)
        throws IOException {
        var known = cache.get(texture);
        if (known != null) {
            return known;
        }
        var rgba = texture.decode();
        var texels = texture.width() * texture.height();
        var clear = 0;
        for (var i = 0; i < texels; i++) {
            if ((rgba.get(i * 4 + 3) & 0xFF) < 128) {
                clear++;
            }
        }
        var result = texels > 0 && clear >= SHELL_TRANSPARENT * texels;
        cache.put(texture, result);
        return result;
    }
}
