package com.elfmcys.ysm.client.compat.tlm.gui;

import com.elfmcys.ysm.client.gui.button.CatalogModelTooltipFormatter;
import com.elfmcys.ysm.model.catalog.client.entry.CatalogModelMetadata;
import com.elfmcys.ysm.model.catalog.client.entry.ClientCatalogEntry;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.elfmcys.ysm.util.ModelIdUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

/**
 * 女仆 YSM 模型显示名的统一解析（名称修正）。移植自 lhx28 的 ysm3_fix_1.21.1。
 *
 * <p>
 * 名称只有一个语义来源：模型目录（catalog）里该模型 manifest 的本地化 {@code metadata.name}，取不到时退回
 * “规范化的文件名”。目录展示路径（如 {@code local:Hakurei_Reimu.ysm}、{@code builtin:wine_fox/01_taisho_maid}）
 * 先在这里去掉 {@code local:}/{@code builtin:}/{@code global:} 前缀再交给 {@link ModelIdUtil#getFileNameFromPath}
 * （ysm3_fix_1.21.1 改的是 {@code ModelIdUtil} 本身；这里只在女仆路径上做，玩家界面的名字不变）。
 *
 * <p>
 * 三个调用点共用本解析，保证“卡片名 = 界面底部名称 = 发给 TLM 的 name = 本地乐观名”完全一致：
 * <ol>
 * <li>{@link TlmMaidModelScreen#selectModel}：选中模型时算发包 name（不能依赖 renderTarget 是否就绪）；</li>
 * <li>{@link TlmMaidModelScreen#renderReferenceEntity}：界面底部“当前模型名”；</li>
 * <li>本地乐观写入 TLM synched {@code DATA_YSM_MODEL_NAME} 的值（同一字符串）。</li>
 * </ol>
 */
public final class TlmMaidModelNames {
    /** 目录展示路径（{@code CatalogLocation#value()}）的命名空间前缀。 */
    private static final String[] NAMESPACE_PREFIXES = { "builtin:", "local:", "global:" };

    private TlmMaidModelNames() {}

    /**
     * 解析模型显示名。
     *
     * @param modelId     模型目录路径（可带 {@code local:}/{@code builtin:}/{@code global:} 前缀），可为空
     * @param renderTarget 已就绪的模型渲染目标，可为空（卡片未激活/资源未 ready 时）
     * @param savedName    TLM synched 里已保存的显示名，可为空（仅在目录解析失败时兜底）
     */
    public static String resolve(String modelId, @Nullable ModelRenderTarget renderTarget,
        @Nullable Component savedName) {
        if (modelId == null || modelId.isBlank()) {
            return savedName == null ? "" : savedName.getString();
        }
        String catalogName = catalogName(modelId);
        if (catalogName != null && !catalogName.isBlank()) {
            return catalogName;
        }
        String fallback = fallbackFileName(modelId);
        if (renderTarget != null) {
            try {
                String name = renderTarget.getDisplayName(fallback);
                if (name != null && !name.isBlank()) {
                    return name;
                }
            } catch (RuntimeException ignored) {
                // 元数据尚未就绪：继续退回已保存的名字/文件名，不阻断选择。
            }
        }
        if (savedName != null && !savedName.getString().isBlank()) {
            return savedName.getString();
        }
        return fallback;
    }

    /** 同 {@link #resolve(String, ModelRenderTarget, Component)}，直接给出发给 TLM 的 {@link Component}。 */
    public static Component component(String modelId, @Nullable ModelRenderTarget renderTarget,
        @Nullable Component savedName) {
        return Component.literal(resolve(modelId, renderTarget, savedName));
    }

    /** 规范化文件名兜底（去命名空间前缀、去扩展名），供名称不一致时做最终 fallback。 */
    public static String fallbackFileName(String modelId) {
        String path = modelId == null ? "" : modelId;
        for (var prefix : NAMESPACE_PREFIXES) {
            if (path.startsWith(prefix)) {
                path = path.substring(prefix.length());
                break;
            }
        }
        return ModelIdUtil.getFileNameFromPath(path);
    }

    /** 模型目录里的本地化 manifest 名称；目录未就绪/模型未发布时返回 {@code null}。 */
    private static @Nullable String catalogName(String modelId) {
        try {
            var service = ClientModelService.instance();
            var published = service.resolvePath(modelId).orElse(null);
            if (published == null) {
                return null;
            }
            ClientCatalogEntry entry = service.catalog().find(published).orElse(null);
            if (entry == null) {
                return null;
            }
            var metadata = CatalogModelMetadata.from(entry);
            String locale = Minecraft.getInstance().getLanguageManager().getSelected();
            return CatalogModelTooltipFormatter.displayName(metadata, locale);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
}
