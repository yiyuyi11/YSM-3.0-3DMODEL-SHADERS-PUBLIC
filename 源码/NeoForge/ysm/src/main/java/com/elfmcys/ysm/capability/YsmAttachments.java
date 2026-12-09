package com.elfmcys.ysm.capability;

import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.Tag;
import net.neoforged.neoforge.attachment.*;
import net.neoforged.neoforge.registries.*;

public final class YsmAttachments {
    public static final DeferredRegister<AttachmentType<?>> TYPES =
        DeferredRegister.create(NeoForgeRegistries.Keys.ATTACHMENT_TYPES, "ysm");

    static <T, S extends Tag> Supplier<AttachmentType<T>> persistent(String name, Supplier<T> factory,
            Function<T, S> save, BiConsumer<T, S> load) {
        return TYPES.register(name, () -> AttachmentType.builder(factory)
            .serialize(new IAttachmentSerializer<S, T>() {
                public T read(IAttachmentHolder holder, S tag, HolderLookup.Provider registries) {
                    T value = factory.get();
                    load.accept(value, tag);
                    return value;
                }
                public S write(T value, HolderLookup.Provider registries) {
                    return save.apply(value);
                }
            }).build());
    }
    static final Supplier<AttachmentType<AuthModelsCapability>> OWN_MODELS = persistent("own_models", AuthModelsCapability::new, AuthModelsCapability::serializeNBT, AuthModelsCapability::deserializeNBT);
    static final Supplier<AttachmentType<ModelInfoCapability>> MODEL_ID = persistent("model_id", ModelInfoCapability::new, ModelInfoCapability::serializeNBT, ModelInfoCapability::deserializeNBT);
    static final Supplier<AttachmentType<ProjectileModelInfoCapability>> PROJECTILE_MODEL_ID = persistent("projectile_model_id", ProjectileModelInfoCapability::new, ProjectileModelInfoCapability::serializeNBT, ProjectileModelInfoCapability::deserializeNBT);
    static final Supplier<AttachmentType<VehicleModelInfoCapability>> VEHICLE_MODEL_ID = persistent("vehicle_model_id", VehicleModelInfoCapability::new, VehicleModelInfoCapability::serializeNBT, VehicleModelInfoCapability::deserializeNBT);
}
