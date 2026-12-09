package com.elfmcys.ysm.client.compat.tlm.gui;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.compat.tlm.TlmMaidEntity;
import com.elfmcys.ysm.client.gui.PlayerModelScreen;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.network.NetworkHandler;
import com.github.tartaricacid.touhoulittlemaid.network.message.YsmMaidModelMessage;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.world.entity.LivingEntity;
import org.jetbrains.annotations.Nullable;

/**
 * 女仆模型选择界面：复用 {@link PlayerModelScreen} 的模型目录/分页/搜索/材质页 UI，只把“选中结果”的去向改成 TLM 的
 * 网络包。移植自 lhx28 的 ysm3_fix_1.21.1（按本分支 {@code PlayerModelScreen} 已有的材质页钩子改写）。
 *
 * <p>
 * 数据流：
 * <ol>
 * <li>TLM 女仆 GUI 的“YSM 皮肤”按钮 post {@code OpenYsmMaidScreenEvent}，{@code TlmEvents} 用本类打开界面；</li>
 * <li>用户选模型/材质 → 经 TLM 的 {@code NetworkHandler.CHANNEL} 发 serverbound {@link YsmMaidModelMessage}（YSM 不注册
 * 该消息，注册与校验（主人、{@code MAID_CHANGE_MODEL} 配置）都在 TLM）；</li>
 * <li>本地先乐观应用（{@link TlmMaidEntity#setYsmModel} + 乐观写入 TLM synched 显示名），服务端批准后 TLM 的 synched
 * data 会以同样字符串推给同一幂等方法；被拒绝时超时撤销本地写入的名字，TLM 推回旧路径。</li>
 * <li>显示名统一由 {@link TlmMaidModelNames} 解析（catalog 本地化 manifest 名 → 规范化文件名），底部名称、发包
 * {@code name}、本地乐观名一致。</li>
 * </ol>
 * 女仆的选择与玩家自己的选择互不影响：不走 {@code ClientSelectionOwner}，材质页按女仆已安装的模型打开。
 *
 * <p>
 * TLM 类型 import 只出现在兼容包（{@code client/compat/tlm/**}）；本类仅由 {@code TlmEvents} 在 TLM 事件里实例化。
 */
public class TlmMaidModelScreen extends PlayerModelScreen {
    /** 乐观选择最多等这么久（毫秒）让服务端回同步；超时说明被 TLM 拒绝，界面回到女仆现有模型名。 */
    private static final long PENDING_ACK_TIMEOUT_MS = 3000L;

    private final ClientModelService service = ClientModelService.instance();
    private final EntityMaid maid;
    private boolean previewFailureReported;
    /** 上一次选中但服务端尚未回同步的模型路径/名称（用于底部名称“立刻正确”，不等网络往返）。 */
    private @Nullable String pendingModelPath;
    private String pendingModelName = "";
    /** 乐观写 synched 显示名之前的旧值；被 TLM 拒绝时用它撤销本地写入。 */
    private Component pendingPreviousName = Component.empty();
    private long pendingSince;

    public TlmMaidModelScreen(EntityMaid maid) {
        this.maid = maid;
    }

    /** 模型卡片：改发 TLM 的 {@code YsmMaidModelPackage}，不走玩家选模型通道（那会改掉玩家自己的模型）。 */
    @Override
    protected void selectModel(ModelId hash, String defaultTexture) {
        if (hash == null) {
            return;
        }
        select(service.displayPath(hash), defaultTexture);
    }

    /** 材质页：同一个模型换材质，同样发给 TLM。 */
    @Override
    protected void selectTexture(SelectionTarget target) {
        if (target.modelId() == null) {
            return;
        }
        select(service.displayPath(target.modelId()), target.texture());
    }

    private void select(String path, String texture) {
        if (!hasCurrentWorld() || maid == null || path == null || path.isBlank()) {
            return;
        }
        String textureName = texture == null ? "" : texture;
        Component name = TlmMaidModelNames.component(path, null, null);
        // 本地乐观应用：界面预览立刻切换；服务端批准/拒绝后 TLM 的 synched data 会覆盖回真实值（幂等）。
        var animatable = TlmMaidEntity.of(maid);
        if (animatable != null) {
            animatable.setYsmModel(path, textureName);
        }
        // 补写 TLM 的 synched 显示名（女仆显示名/头顶/手办与存储物品 tooltip），不等服务器回同步；只改名字，
        // 不动服务端权威的 id/texture：被拒绝时由 settlePendingSelection 撤销。
        String nameText = name.getString();
        pendingPreviousName = maid.getYsmModelName();
        if (!nameText.isBlank() && !nameText.equals(pendingPreviousName.getString())) {
            maid.setYsmModel(maid.getYsmModelId(), maid.getYsmModelTexture(), name);
        }
        pendingModelPath = path;
        pendingModelName = nameText;
        pendingSince = Util.getMillis();
        NetworkHandler.CHANNEL.sendToServer(new YsmMaidModelMessage(maid.getId(), path, textureName, name));
        YesSteveModel.LOGGER.debug("[YSM/TLM] maid {} selects YSM model path='{}' texture='{}' name='{}'",
            maid.getId(), path, textureName, nameText);
    }

    /** 材质页/材质按钮的“当前模型”取女仆已安装的模型（而不是玩家的选择）。 */
    @Override
    protected @Nullable SelectionTarget currentTextureTarget() {
        if (!hasCurrentWorld() || maid == null) {
            return null;
        }
        var animatable = TlmMaidEntity.of(maid);
        if (animatable == null || animatable.getModelHash() == null) {
            return null;
        }
        return new SelectionTarget(animatable.getModelHash(), animatable.getRequestedTextureName());
    }

    /** 材质页不需要玩家选择会话的状态：女仆有已选模型即可（能否真正改由 TLM 服务端决定）。 */
    @Override
    protected boolean canOpenTexturePage() {
        return hasCurrentWorld() && maid != null && maid.isAlive() && currentTextureTarget() != null;
    }

    @Override
    protected boolean permitsTextureTarget(SelectionTarget target) {
        return true;
    }

    /**
     * 材质页打开前要求一份“该模型 + 该材质”的已就绪资源。女仆的模型资源请求主体是 {@code LivingEntity}
     * （{@code TlmMaidEntity#resourceSubjectType}），所以这里用同一主体类型请求，否则拿到的是玩家绑定的另一份资源。
     */
    @Override
    protected ResourceRequest textureRequest(SelectionTarget target) {
        return service.resourceRequest(target.identity(), "player", target.texture(), ModelResourcePurpose.FULL,
            LivingEntity.class);
    }

    /**
     * 左侧大预览画女仆本身（2.6.5 同款），否则用户看到的是玩家模型的预览。女仆已选 YSM 模型时走 TLM → YSM 渲染链；
     * 未选时显示 TLM 原生模型，正好作为“当前状态”参照。
     */
    @Override
    protected void renderReferenceEntity(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        if (maid == null || !maid.isAlive()) {
            return;
        }
        var window = Minecraft.getInstance().getWindow();
        double scale = window.getGuiScale();
        RenderSystem.enableScissor((int)((x + 5) * scale), (int)(window.getHeight() - ((y + 200) * scale)),
            (int)(125 * scale), (int)(171 * scale));
        try {
            InventoryScreen.renderEntityInInventoryFollowsMouse(graphics, x + 67, y + 190, 70, x + 67 - mouseX,
                y + 85 - mouseY, maid);
        } catch (RuntimeException failure) {
            // 兼容层不让预览异常升级为 GUI 崩溃：退化为只显示名字。
            if (!previewFailureReported) {
                previewFailureReported = true;
                YesSteveModel.LOGGER.warn("[YSM/TLM] maid model screen preview failed to render", failure);
            }
        } finally {
            RenderSystem.disableScissor();
        }

        var lines = font.split(FormattedText.of(currentModelLabel()), 125);
        int lineY = y + 205;
        for (var line : lines) {
            graphics.drawString(font, line, x + (135 - font.width(line)) / 2, lineY, 0xF3EFE0);
            lineY += 10;
        }
    }

    /**
     * 底部“当前模型名”：刚选中、服务端尚未回同步时显示本次发包的 name；否则按女仆已装模型路径查 catalog 本地化名，
     * 查不到再用 TLM synched 名，最后退规范化文件名。
     */
    private String currentModelLabel() {
        settlePendingSelection();
        if (pendingModelPath != null && !pendingModelName.isEmpty()) {
            return pendingModelName;
        }
        return TlmMaidModelNames.resolve(maid.getYsmModelId(), null, maid.getYsmModelName());
    }

    /** 每 tick 结算乐观选择：服务端回同步（synched id 变成新路径）即结束；超时视为拒绝并撤销本地写入。 */
    @Override
    public void tick() {
        super.tick();
        settlePendingSelection();
    }

    private void settlePendingSelection() {
        if (pendingModelPath == null || pendingModelPath.isBlank()) {
            return;
        }
        if (pendingModelPath.equals(maid.getYsmModelId())) {
            // 服务端已批准：synched data 已是权威值（与本地乐观值相同），结束挂起状态。
            pendingModelPath = null;
            pendingModelName = "";
            return;
        }
        if (Util.getMillis() - pendingSince <= PENDING_ACK_TIMEOUT_MS) {
            return;
        }
        // 超时说明服务端没接受（例如换模型被配置禁用）：撤销本地乐观写入的显示名，回到女仆现有模型。
        maid.setYsmModel(maid.getYsmModelId(), maid.getYsmModelTexture(), pendingPreviousName);
        pendingModelPath = null;
        pendingModelName = "";
        pendingPreviousName = Component.empty();
    }
}
