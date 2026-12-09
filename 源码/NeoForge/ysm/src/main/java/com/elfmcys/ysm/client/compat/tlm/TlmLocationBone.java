package com.elfmcys.ysm.client.compat.tlm;

import com.github.tartaricacid.touhoulittlemaid.geckolib3.core.processor.ILocationBone;

import com.elfmcys.ysm.geckolib3.core.processor.BoneView;

/**
 * 3.0 骨骼（{@link BoneView}，即 {@code AnimatedGeoBone} 的只读视图）到 TLM {@link ILocationBone} 的适配。
 * 移植自 lhx28 的 ysm3_fix_1.21.1（原样）。
 *
 * <p>
 * 单位/符号约定（TLM {@code geckolib3/util/RenderUtils} vs 3.0 {@code format/parser/GeoBuilder}）：
 * <ul>
 * <li><b>旋转 = 弧度</b>：TLM {@code rotateZYX(getRotationZ/Y/X)}；3.0 {@code AnimatedGeoBone} 的
 * {@code rotation} 初值就是弧度（{@code GeoBuilder} 用 {@code Math.toRadians} 且 x/y 取负），动画量同样以弧度
 * 累加 → 直接转发。</li>
 * <li><b>pivot / position = 1/16 格（像素）</b>：TLM {@code RenderUtils} 自己再做 {@code /16} 与 x 取负；3.0
 * {@code GeoBone.pivot} 在解析时就已存为 {@code (-pivotX, pivotY, pivotZ)} 的像素值，{@code BoneView.getPivot*}
 * 原样返回 → 直接转发（不能再乘/除 16）。</li>
 * <li><b>position</b>：两边都是动画偏移量（像素），由各自的渲染器 {@code /16} → 直接转发。</li>
 * </ul>
 *
 * <p>
 * R3（位置语义）如果人工目视发现手持物/头饰偏移，修法只在本类一处：对 {@code getPosition*}/
 * {@code getPivot*} 做缩放或取负。注意这里读的是动画/渲染管线的实时属性数组，必须每次调用时转发、不能缓存数值。
 */
public final class TlmLocationBone implements ILocationBone {
    private final BoneView bone;

    public TlmLocationBone(BoneView bone) {
        this.bone = bone;
    }

    @Override
    public float getRotationX() {
        return bone.getRotationX();
    }

    @Override
    public float getRotationY() {
        return bone.getRotationY();
    }

    @Override
    public float getRotationZ() {
        return bone.getRotationZ();
    }

    @Override
    public float getPositionX() {
        return bone.getPositionX();
    }

    @Override
    public float getPositionY() {
        return bone.getPositionY();
    }

    @Override
    public float getPositionZ() {
        return bone.getPositionZ();
    }

    @Override
    public float getScaleX() {
        return bone.getScaleX();
    }

    @Override
    public float getScaleY() {
        return bone.getScaleY();
    }

    @Override
    public float getScaleZ() {
        return bone.getScaleZ();
    }

    @Override
    public float getPivotX() {
        return bone.getPivotX();
    }

    @Override
    public float getPivotY() {
        return bone.getPivotY();
    }

    @Override
    public float getPivotZ() {
        return bone.getPivotZ();
    }
}
