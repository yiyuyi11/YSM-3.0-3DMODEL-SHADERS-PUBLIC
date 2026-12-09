package com.elfmcys.ysm.geckolib3.geo.render.built;

import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.util.StringPool;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

public class GeoBone {
    private final String name;
    private final int pooledName;
    @Nullable
    private final String parent;
    private final GeoLocator locatorType;
    private final Vector3f rotation;
    private final Vector3f pivot;
    private final boolean debug;
    private final boolean glow;

    public GeoBone(BoneProto bone, GeoLocator locator) {
        if (bone.rotate().size() != 3 || bone.pivot().size() != 3) {
            throw new IllegalArgumentException("Invalid bone metadata");
        }
        this.name = bone.name();
        this.pooledName = StringPool.computeIfAbsent(name);
        this.parent = bone.parentNullOrEmpty() ? null : bone.parentUnsafe();
        this.locatorType = locator;
        this.rotation = new Vector3f(bone.rotate().getFloat(0), bone.rotate().getFloat(1), bone.rotate().getFloat(2));
        this.pivot = new Vector3f(bone.pivot().getFloat(0), bone.pivot().getFloat(1), bone.pivot().getFloat(2));
        this.debug = bone.debug().orElse(false);
        this.glow = name.startsWith("ysmGlow");
    }

    public String name() {
        return name;
    }

    /** The parent bone's name, null for a root. */
    @Nullable
    public String parent() {
        return parent;
    }

    public int pooledName() {
        return pooledName;
    }

    public GeoLocator locatorType() {
        return locatorType;
    }

    public Vector3f rotation() {
        return rotation;
    }

    public Vector3f pivot() {
        return pivot;
    }

    public boolean debug() {
        return debug;
    }

    public boolean glow() {
        return glow;
    }
}
