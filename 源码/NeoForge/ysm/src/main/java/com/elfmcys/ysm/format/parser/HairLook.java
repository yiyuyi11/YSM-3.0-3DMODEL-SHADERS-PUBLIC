package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.util.ProtoUtil;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashMap;

/**
 * Head look for the strands that hang from the head (on by default; humanoid.json "hair_look": false turns it off).
 * Looking up turns the Head about its pivot, and a strand that hangs below the pivot (back hair down the neck and the
 * back) turns with it as animated: its lower end swings forward through the neck and the chest (pelica's back hair 14
 * cm in front of the torso's frontal plane at 60 degrees, 菲欧妮's 80 cm), and the springs, which pull each bone
 * toward its animated direction, take the hair through the body to the front of the chest. Real hair below the neck
 * hangs from the neck and the back rather than from the head.
 * <p>
 * Every spring joint below the Head gets a look share (SpringJoint look_share): smoothstep of how far its rest tail
 * hangs below the Head's pivot over {@link #REACH} of the drop from the Head's pivot to the shoulders (LeftArm). The
 * native solver keeps that share of the Head's look up (its pitch against the neck, AllHead; SpringBones look_bone /
 * look_neck) out of the joint's animated pose, the bones below a joint taking its share until their own: a bone lying
 * on the skull follows the head, one hanging below it the neck, so the target stays behind the body (spring_physics.cc
 * CompensateLook; looking down, aside or tilting stays as animated). The joints below the Head also keep their side of
 * colliders and backstops (kFixKeepSide). The rest pose and every pose without a look up are unchanged. Measured
 * (look-up replays, back hair tails in front of the torso's frontal plane, % frames / deepest, 60 degrees standing):
 * pelica 91 % 16 cm -> 0, laevat 72 % 30 cm -> 0, 3.1蕾米埃尔-白 99 % 10 cm -> 6 % 3.8 cm (a front lock as at rest);
 * by the pivot instead of the tail only halved the depth, a whole drop's ramp left laevat at 67 % 17 cm looking up 90
 * degrees.
 * <p>
 * Runs on the finished model, after the garment surface profiles ({@link GarmentSurface}): their keys hash the springs
 * without the look shares.
 */
final class HairLook {
    /** The share ramps from the Head's pivot down to this share of the drop from there to the shoulders. */
    static final float REACH = 0.5f;

    private HairLook() {
    }

    /** The model with look shares on the joints below its Head; the model itself without a Head, neck or springs. */
    static GeoModelProto apply(GeoModelProto model) throws IOException {
        var data = model.springs();
        if (data == null || !data.hasRemaining()) {
            return model;
        }
        var bones = model.bones();
        var index = new HashMap<String, Integer>();
        for (var b = 0; b < bones.size(); b++) {
            index.put(bones.get(b).name(), b);
        }
        var head = index.get("Head");
        var neck = index.get("AllHead");
        var shoulder = index.get("LeftArm");
        if (head == null || neck == null || shoulder == null) {
            return model;
        }
        var parents = new int[bones.size()];
        for (var b = 0; b < bones.size(); b++) {
            var parent = bones.get(b).parent();
            parents[b] = parent.isPresent() ? index.getOrDefault(parent.get(), -1) : -1;
        }
        // The turn is measured against the neck's frame as posed: the bones from the neck to the Head must not be
        // turned at rest (YSM rest space), else a rest pose would count as a turn.
        for (var b = head; b != neck; b = parents[b]) {
            if (b < 0 || turned(bones.get(b))) {
                return model;
            }
        }
        if (turned(bones.get(neck))) {
            return model;
        }
        var top = pivotY(bones.get(head));
        var drop = REACH * (top - pivotY(bones.get(shoulder)));
        if (!(drop > 0f)) {
            return model;
        }
        var bytes = new byte[data.remaining()];
        data.duplicate().get(bytes);
        var springs = SpringBonesProto.parseFrom(bytes);
        var out = springs.toBuilder().clearJoints();
        var shared = 0;
        for (var joint : springs.joints()) {
            var share = 0f;
            var tail = joint.tail();
            if (below(joint.bone(), head, parents) && tail.size() == 3) {
                var t = Math.min(Math.max((top - tail.getFloat(1)) / drop, 0f), 1f);
                share = t * t * (3f - 2f * t);
            }
            shared += share > 0f ? 1 : 0;
            out.addJoints(share > 0f ? joint.withLookShare(share) : joint);
        }
        if (shared == 0) {
            return model;
        }
        out.setLookBone(head + 1).setLookNeck(neck + 1);
        System.out.println("[YSM] hair look: " + shared + " joints below the head follow the neck by their depth");
        return model.withSprings(ByteBuffer.wrap(ProtoUtil.serializeToArray(out.build())));
    }

    private static boolean below(int bone, int head, int[] parents) {
        for (var b = parents[bone]; b >= 0; b = parents[b]) {
            if (b == head) {
                return true;
            }
        }
        return false;
    }

    private static boolean turned(BoneProto bone) {
        var rotate = bone.rotate();
        for (var k = 0; k < rotate.size(); k++) {
            if (rotate.getFloat(k) != 0f) {
                return true;
            }
        }
        return false;
    }

    /** The bone's pivot height, model units (pivots are pixels). */
    private static float pivotY(BoneProto bone) {
        return bone.pivot().size() == 3 ? bone.pivot().getFloat(1) / 16f : 0f;
    }
}
