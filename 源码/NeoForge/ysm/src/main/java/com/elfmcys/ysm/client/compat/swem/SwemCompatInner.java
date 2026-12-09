package com.elfmcys.ysm.client.compat.swem;

import com.elfmcys.ysm.YesSteveModel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.jetbrains.annotations.Nullable;

final class SwemCompatInner {
    private record HorseAccess(Method gait, Field jumpHeight) {}
    private static final ClassValue<Optional<HorseAccess>> ACCESS = new ClassValue<>() {
        @Override protected Optional<HorseAccess> computeValue(Class<?> type) {
            try {
                return Optional.of(new HorseAccess(type.getMethod("getGait"), type.getField("jumpHeight")));
            } catch (ReflectiveOperationException unavailable) {
                return Optional.empty();
            }
        }
    };

    static boolean isRiding(LivingEntity rider) {
        Entity horse = rider.getVehicle();
        return horse != null && BuiltInRegistries.ENTITY_TYPE.getKey(horse.getType()).getNamespace().equals("swem")
            && ACCESS.get(horse.getClass()).isPresent();
    }

    @Nullable static String getAnimation(LivingEntity rider) {
        if (!isRiding(rider)) return null;
        Entity horse = rider.getVehicle();
        HorseAccess access = ACCESS.get(horse.getClass()).orElseThrow();
        try {
            double height = access.jumpHeight().getDouble(horse);
            if (height > 0) return "swem:jump_lv" + Math.min(Mth.ceil(height), 5);
            if (horse.getX() == horse.xo && horse.getZ() == horse.zo) return "swem:idle";
            Object gait = access.gait().invoke(horse);
            return gait instanceof Enum<?> value ? "swem:" + value.name().toLowerCase(Locale.ROOT) : null;
        } catch (ReflectiveOperationException inaccessible) {
            YesSteveModel.LOGGER.debug("Cannot read SWEM horse animation", inaccessible);
            return null;
        }
    }
}
