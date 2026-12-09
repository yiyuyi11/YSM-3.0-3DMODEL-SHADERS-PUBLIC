package com.ysmnpr.endfield;

import com.elfmcys.ysm.client.compat.IrisCompat;
import com.elfmcys.ysm.model.domain.ModelId;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.client.renderer.texture.AbstractTexture;
import org.joml.*;
import java.nio.ByteBuffer;

/** A CPU-skinned external mesh using the same draw table, atlas and material package as live YSM. */
public final class RagdollSurface {
    private final NprRenderer.Slot slot = new NprRenderer.Slot();
    /** GpuArena.releases() when the slot's cell was last valid: releaseAll deletes its page behind it. */
    private int arenaReleases = GpuArena.releases();
    private final Quaternionf turn = new Quaternionf();
    private final Matrix4f modelView = new Matrix4f();
    private final ResourceLocation texture;
    private final AbstractTexture host;
    private final ModelId id;
    public RagdollSurface(ResourceLocation texture, ModelId id) {
        this.texture=texture;
        this.id=id;
        host=Minecraft.getInstance().getTextureManager().getTexture(texture);
    }
    /**
     * The key CorpseSkin submits once per: the NprLod frame in the level pass. A shader pack's shadow pass renders the
     * terrain too, and Physics Mod its bodies at the end of the cutout layer with it: there a key of its own, so that a
     * call neither submits ({@link #available}) nor uses up the level pass's submission of the frame.
     */
    public static long frame() {return IrisCompat.isRenderingShadow() ? ~NprLod.frame : NprLod.frame;}
    public boolean available() {
        return !IrisCompat.isRenderingShadow() && NprConfig.bool("enabled") && NprShaders.ready() && NprRenderer.canSubmit()
            && Minecraft.getInstance().getTextureManager().getTexture(texture)==host;
    }
    /** Whether the stored skin is gone (none yet, or GpuArena released every page): the next frame must upload. */
    public boolean needsUpload() {
        return slot.cell == null || GpuArena.releases() != arenaReleases;
    }
    public void upload(ByteBuffer data,int vertices) {
        GpuArena.ensureConfigured();
        if (GpuArena.releases() != arenaReleases) {
            // the buffer mode changed: the cell's page is deleted and unmapped (its views point at freed memory)
            slot.drop();
            arenaReleases = GpuArena.releases();
        }
        slot.reserve(vertices);
        int copy=slot.copy==0?1:0;
        ByteBuffer dst=GpuArena.beginWrite(slot.cell,copy);
        dst.duplicate().position(0).put(data.duplicate().position(0).limit(vertices*36));
        GpuArena.endWrite(slot.cell,copy,vertices,null,null);
        slot.copy=copy;slot.vertices=vertices;slot.quads=vertices/4;
    }
    /**
     * Queues the corpse for this frame's NPR draw, its physics root at (x, y, z) from the camera (world axes).
     * Physics Mod calls this from the terrain pass, at the end of the cutout layer (LevelRenderer.renderSectionLayer),
     * before the entities: it sets the model-view stack to that pass's view ({@code view}) without applying it, so
     * RenderSystem's model-view is still the identity there. NprRenderer draws all of a frame's captures with one
     * MODEL_VIEW, which every character capture of the entity pass sets to the level's world-to-view turn. Up to 0.8.52
     * the corpse stored the identity there and the turn in its own model, so in any frame with a character captured
     * after it the turn was applied twice and the corpse swung around the camera as it turned. Now its model places it
     * in the camera-relative world space of a character's pose, and the MODEL_VIEW it sets is the main camera's turn
     * as GameRenderer.renderLevel builds it (the frustum matrix the entity pass applies): the same matrix whichever
     * capture sets it last, independent of the callback's matrices.
     */
    public void submit(Matrix4f view,float x,float y,float z,Matrix4f head,int light) {
        var mc=Minecraft.getInstance();var cam=mc.gameRenderer.getMainCamera();
        NprRenderer.PROJECTION.set(RenderSystem.getProjectionMatrix()); // the level's: Physics Mod sets it for its pass
        NprRenderer.MODEL_VIEW.rotation(cam.rotation().conjugate(turn));
        NprRenderer.WORLD_TO_VIEW.rotation(cam.rotation()).transpose();
        NprRenderer.cameraYaw=cam.getYRot();NprRenderer.cameraPitch=cam.getXRot();
        NprRenderer.noteFog();
        var c=NprRenderer.acquire();
        c.slot=slot;
        c.model.translation(x,y,z);
        var toView=NprRenderer.MODEL_VIEW.mul(c.model,modelView); // body frame and head basis in view space, as captured
        c.tier=NprLod.REDUCED;c.local=false;c.texture=texture;c.modelHash=id;c.host=host;c.atlas=host.getId();
        c.light=light;c.prepassed=false;c.sheerPrepassed=false;c.rainWord=0;c.rainDrip=-1;c.rainLine=-1000f; // no water line
        c.waterSky=1;c.waterColor=0;c.rainAnchored=false;c.rainInWater=false;
        toView.transformPosition(c.bodyOrigin.zero());
        toView.transformDirection(c.bodyUp.set(0,1,0)).normalize();
        toView.transformDirection(c.bodyForward.set(0,0,1)).normalize();
        toView.transformDirection(c.bodyRight.set(-1,0,0)).normalize();
        toView.transformPosition(head.getTranslation(c.headCenter));
        toView.transformDirection(head.transformDirection(c.headForward.set(0,0,1))).normalize();
        toView.transformDirection(head.transformDirection(c.headRight.set(-1,0,0))).normalize();
        toView.transformDirection(head.transformDirection(c.headUp.set(0,1,0))).normalize();
        c.size=1f/java.lang.Math.max(1f,c.bodyOrigin.length());c.fading=NprRenderer.mayFade(c,c.bodyOrigin.length());
        float[] r=c.reach;r[0]=x-3;r[1]=x+3;r[2]=y-3;r[3]=y+3;r[4]=z-3;r[5]=z+3;
        NprRenderer.submit(c);
    }
    public void close(){slot.free();}
}
