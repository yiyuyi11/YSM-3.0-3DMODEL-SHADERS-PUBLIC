package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.model.domain.ModelId;
import com.google.common.collect.Sets;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

import java.util.Set;
import java.util.regex.Pattern;

public class AuthModelsCapability {
    /** A model as saved before ModelId: its bare content hash, which names the same model as {@code hash:<hex>}. */
    private static final Pattern LEGACY_HASH = Pattern.compile("[0-9a-f]{64}");

    private Set<ModelId> authModels = Sets.newHashSet();

    public void addModel(ModelId modelHash) {
        authModels.add(modelHash);
    }

    public void copyFrom(AuthModelsCapability source) {
        this.authModels = source.authModels;
    }

    public boolean removeModel(ModelId modelHash) {
        return authModels.remove(modelHash);
    }

    public boolean containModel(ModelId modelHash) {
        return authModels.contains(modelHash);
    }

    public Set<ModelId> getAuthModels() {
        return authModels;
    }

    public void setAuthModels(Set<ModelId> authModels) {
        this.authModels = Sets.newHashSet(authModels);
    }

    public void clear() {
        authModels.clear();
    }

    public ListTag serializeNBT() {
        ListTag listTag = new ListTag();
        for (ModelId modelHash : authModels) {
            listTag.add(StringTag.valueOf(modelHash.toString()));
        }
        return listTag;
    }

    public void deserializeNBT(ListTag nbt) {
        this.authModels.clear();
        for (Tag tag : nbt) {
            try {
                authModels.add(parseStored(tag.getAsString()));
            } catch (IllegalArgumentException ignored) {
                // Old path-based authorization entries are intentionally not migrated.
            }
        }
    }

    /**
     * A saved model identity: a ModelId, or a bare content hash saved before ModelId (grants, the selected model),
     * read as the {@code hash:<hex>} id the same model has now.
     *
     * @throws IllegalArgumentException if it is neither
     */
    static ModelId parseStored(String text) {
        return ModelId.parse(LEGACY_HASH.matcher(text).matches() ? "hash:" + text : text);
    }
}
