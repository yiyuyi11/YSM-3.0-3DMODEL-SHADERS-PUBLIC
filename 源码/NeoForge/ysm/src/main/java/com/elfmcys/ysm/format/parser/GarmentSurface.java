package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.util.ProtoUtil;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * Per-model spring profiles tuned offline against the walk / run replays (v19.62 走跑修正): a model whose imported
 * springs and mesh hash to an entry of {@code /ysm/garment_surface/index.tsv} ("springs key TAB mesh key" per line)
 * gets {@code <springs key>_<mesh key>.pb} as its springs instead. The profiles tune only the render fit (body
 * capsules and the vertex push-out), so the keys leave out what they replace and what cannot change them: the springs
 * key hashes the springs without the body proxy and the push-out (SpringBones fields 4-7 and 12), the mesh key the
 * mesh's positions, joints, weights and triangles (SkinnedMesh fields 1, 4-6; not normals, UVs, morphs or outlines).
 * A profile applies only to the model and importer physics it was tuned on, and keeps applying across changes to the
 * importer's push-out or to texture atlas UVs (CONVERTED_CACHE pelica.m8 moved UVs and had dropped every profile). The
 * importer's skin bands ({@link AntiClip#SKIN_THIGH_BANDS}) on the leg segments a profile fits no capsules of its own
 * to join the profile's ({@link #withSkinBands}): the v19.62 profiles fit the thighs, so the calves keep the skin push.
 * The profiles are resources derived from the models, copied into the jar at build time like
 * endfield_locomotion.json; without them nothing changes.
 */
final class GarmentSurface {
    private static final String ROOT = "/ysm/garment_surface/";
    private static final Map<String, Set<String>> INDEX = loadIndex();
    /** SpringBones fields the springs key leaves out: body (4), push share / allowance / capsules (5-7), margin (12). */
    private static final Set<Integer> RENDER_FIT_FIELDS = Set.of(4, 5, 6, 7, 12);
    /** SkinnedMesh fields the mesh key hashes: positions (1), joints (4), weights (5), triangles (6). */
    private static final Set<Integer> SHAPE_FIELDS = Set.of(1, 4, 5, 6);

    private GarmentSurface() {
    }

    private static Map<String, Set<String>> loadIndex() {
        var result = new HashMap<String, Set<String>>();
        try (var stream = GarmentSurface.class.getResourceAsStream(ROOT + "index.tsv")) {
            if (stream == null) {
                return Map.of();
            }
            for (var line : new String(stream.readAllBytes(), StandardCharsets.US_ASCII).lines().toList()) {
                var fields = line.split("\t");
                if (fields.length == 2) {
                    result.computeIfAbsent(fields[0], ignored -> new HashSet<>()).add(fields[1]);
                }
            }
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** SHA-256 of a protobuf message's top-level fields that keep accepts: their encoded bytes, in message order. */
    static String digest(ByteBuffer message, IntPredicate keep) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            var data = message.duplicate();
            var position = data.position();
            var end = data.limit();
            while (position < end) {
                var start = position;
                long key = 0;
                for (var shift = 0; ; shift += 7) {
                    var b = data.get(position++);
                    key |= (long)(b & 0x7F) << shift;
                    if (b >= 0) {
                        break;
                    }
                }
                switch ((int)(key & 7)) {
                    case 0 -> {
                        while (data.get(position++) < 0) {
                            // varint value
                        }
                    }
                    case 1 -> position += 8;
                    case 2 -> {
                        long length = 0;
                        for (var shift = 0; ; shift += 7) {
                            var b = data.get(position++);
                            length |= (long)(b & 0x7F) << shift;
                            if (b >= 0) {
                                break;
                            }
                        }
                        position += (int)length;
                    }
                    case 5 -> position += 4;
                    default -> throw new IllegalArgumentException("wire type " + (key & 7));
                }
                if (keep.test((int)(key >>> 3))) {
                    md.update(data.duplicate().position(start).limit(position));
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The model with its tuned springs when a profile matches its springs and mesh, else the model itself;
     * capsuleNames: the names of the model's body capsules ({@link AntiClip.Report#capsules}).
     */
    static GeoModelProto apply(GeoModelProto model, List<String> capsuleNames) throws IOException {
        var springs = model.springs();
        var mesh = model.mesh();
        if (INDEX.isEmpty() || springs == null || mesh == null) {
            return model;
        }
        var springKey = digest(springs, field -> !RENDER_FIT_FIELDS.contains(field));
        var meshes = INDEX.get(springKey);
        if (meshes == null) {
            return model;
        }
        var meshKey = digest(mesh, SHAPE_FIELDS::contains);
        if (!meshes.contains(meshKey)) {
            return model;
        }
        var key = springKey + "_" + meshKey;
        try (var input = GarmentSurface.class.getResourceAsStream(ROOT + key + ".pb")) {
            if (input == null) {
                throw new IOException("Missing garment surface profile " + key);
            }
            var bytes = input.readAllBytes();
            var profile = SpringBonesProto.parseFrom(bytes);
            var imported = new byte[springs.remaining()];
            springs.duplicate().get(imported);
            var joined = withSkinBands(profile, SpringBonesProto.parseFrom(imported), capsuleNames);
            return model.withSprings(ByteBuffer.wrap(joined == profile ? bytes : ProtoUtil.serializeToArray(joined)));
        }
    }

    /**
     * The profile's springs plus the imported springs' skin bands (names: the imported body capsules' names, the bands'
     * starting with {@link AntiClip#SKIN_BAND}) on the bones the profile fits no capsules of its own to (no more than
     * the imported proxy has there: the profile wins where both fit capsules), up to {@link AntiClip#MAX_BODY_CAPSULES}
     * capsules in all; the profile itself without such bands. A vertex the profile does not push takes the imported
     * push for the bands (share, allowance, margin); one it pushes tests them too, its allowance raised to the imported
     * one (its deepest rest depth over every capsule the importer tested it against) where that is larger, so the rest
     * pose stays as it was. Only joining the vertices within the profile's allowance (1301 of seraph's 12228) left its
     * run at 10.4 cm in the calves; raising them: run 0.3 cm, walk and seated 0 (saved poses).
     */
    static SpringBonesProto withSkinBands(SpringBonesProto profile, SpringBonesProto imported, List<String> names) {
        var body = imported.body();
        var vertices = imported.pushShare().size();
        if (names.size() != body.size() || imported.pushAllowance().size() != vertices
            || imported.pushCapsules().size() != vertices
            || !profile.pushShare().isEmpty() && (profile.pushShare().size() != vertices
                || profile.pushAllowance().size() != vertices || profile.pushCapsules().size() != vertices)) {
            return profile;
        }
        // Capsules per bone: the imported proxy's (all but the skin bands) and the profile's.
        var proxy = new HashMap<Integer, Integer>();
        for (var k = 0; k < body.size(); k++) {
            if (!names.get(k).startsWith(AntiClip.SKIN_BAND)) {
                proxy.merge(body.get(k).bone(), 1, Integer::sum);
            }
        }
        var fitted = new HashMap<Integer, Integer>();
        for (var capsule : profile.body()) {
            fitted.merge(capsule.bone(), 1, Integer::sum);
        }
        // The bands joining, after the profile's capsules: imported bit k becomes bit[k].
        var out = profile.toBuilder();
        var first = profile.body().size();
        var bit = new long[body.size()];
        var bands = 0L;
        var added = new ArrayList<String>();
        for (var k = 0; k < body.size() && first + added.size() < AntiClip.MAX_BODY_CAPSULES; k++) {
            var capsule = body.get(k);
            if (!names.get(k).startsWith(AntiClip.SKIN_BAND)
                || fitted.getOrDefault(capsule.bone(), 0) > proxy.getOrDefault(capsule.bone(), 0)) {
                continue;
            }
            bit[k] = 1L << (first + added.size());
            bands |= 1L << k;
            added.add(names.get(k));
            out.addBody(capsule);
        }
        if (added.isEmpty()) {
            return profile;
        }
        var pushed = !profile.pushShare().isEmpty();
        var margins = profile.pushMargin().size() == vertices;
        var importedMargins = imported.pushMargin().size() == vertices;
        var share = new float[vertices];
        var allowance = new float[vertices];
        var masks = new long[vertices];
        var margin = new float[vertices];
        var joined = 0;
        for (var v = 0; v < vertices; v++) {
            if (pushed) {
                share[v] = profile.pushShare().getFloat(v);
                allowance[v] = profile.pushAllowance().getFloat(v);
                masks[v] = profile.pushCapsules().getLong(v);
            }
            margin[v] = margins ? profile.pushMargin().getFloat(v) : 0f;
            var from = imported.pushCapsules().getLong(v) & bands;
            if (from == 0L || !(imported.pushShare().getFloat(v) > 0f)) {
                continue;
            }
            var to = 0L;
            for (var left = from; left != 0L; left &= left - 1) {
                to |= bit[Long.numberOfTrailingZeros(left)];
            }
            if (masks[v] == 0L || !(share[v] > 0f)) {
                masks[v] = to;
                share[v] = imported.pushShare().getFloat(v);
                allowance[v] = imported.pushAllowance().getFloat(v);
                margin[v] = importedMargins ? imported.pushMargin().getFloat(v) : 0f;
                margins |= margin[v] > 0f;
            } else {
                masks[v] |= to;
                allowance[v] = Math.max(allowance[v], imported.pushAllowance().getFloat(v));
            }
            joined++;
        }
        out.clearPushShare().clearPushAllowance().clearPushCapsules().clearPushMargin().addPushShare(share)
            .addPushAllowance(allowance).addPushCapsules(masks);
        if (margins) {
            out.addPushMargin(margin);
        }
        System.out.println("[YSM] garment surface profile: skin bands " + added + " joined for " + joined
            + " vertices");
        return out.build();
    }
}
