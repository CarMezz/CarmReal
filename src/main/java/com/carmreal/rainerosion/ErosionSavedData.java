package com.carmreal.rainerosion;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Persistent per-level cumulative erosion wear map using Minecraft 26.3 {@link SavedDataType} and {@link Codec}.
 * Ensures soil erosion progress survives world saves and restarts, and tracks permanently eroded block totals.
 */
public final class ErosionSavedData extends SavedData {
    private static final int MAX_TRACKED_ENTRIES = 65536;

    public record WearEntry(long pos, int wear) {
        public static final Codec<WearEntry> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.LONG.fieldOf("pos").forGetter(WearEntry::pos),
                Codec.INT.fieldOf("wear").forGetter(WearEntry::wear)
        ).apply(instance, WearEntry::new));
    }

    public static final Codec<ErosionSavedData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            WearEntry.CODEC.listOf().optionalFieldOf("entries", List.of()).forGetter(ErosionSavedData::encodeEntries),
            Codec.LONG.optionalFieldOf("totalEroded", 0L).forGetter(ErosionSavedData::getTotalEroded)
    ).apply(instance, ErosionSavedData::new));

    public static final SavedDataType<ErosionSavedData> TYPE = new SavedDataType<>(
            Identifier.fromNamespaceAndPath(RainErosionMod.MODID, "erosion_state"),
            ErosionSavedData::new,
            CODEC,
            null
    );

    private final Map<Long, Integer> wearMap = new HashMap<>();
    private long totalEroded = 0L;

    public ErosionSavedData() {
    }

    private ErosionSavedData(final List<WearEntry> entries, final long totalEroded) {
        for (WearEntry entry : entries) {
            if (entry.wear() > 0) {
                this.wearMap.put(entry.pos(), entry.wear());
            }
        }
        this.totalEroded = Math.max(0L, totalEroded);
    }

    private List<WearEntry> encodeEntries() {
        List<WearEntry> list = new ArrayList<>(this.wearMap.size());
        for (Map.Entry<Long, Integer> e : this.wearMap.entrySet()) {
            list.add(new WearEntry(e.getKey(), e.getValue()));
        }
        return list;
    }

    public static ErosionSavedData get(final ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(TYPE);
    }

    public int addWear(final BlockPos pos, final int amount) {
        if (amount <= 0) {
            return getWear(pos);
        }
        long key = pos.asLong();
        if (!this.wearMap.containsKey(key) && this.wearMap.size() >= MAX_TRACKED_ENTRIES) {
            pruneOldest(MAX_TRACKED_ENTRIES / 8);
        }
        int next = this.wearMap.getOrDefault(key, 0) + amount;
        this.wearMap.put(key, next);
        setDirty();
        return next;
    }

    public int getWear(final BlockPos pos) {
        return this.wearMap.getOrDefault(pos.asLong(), 0);
    }

    public boolean clear(final BlockPos pos) {
        Integer removed = this.wearMap.remove(pos.asLong());
        if (removed != null) {
            setDirty();
            return true;
        }
        return false;
    }

    public void incrementEroded() {
        this.totalEroded++;
        setDirty();
    }

    public long getTotalEroded() {
        return this.totalEroded;
    }

    public int getTrackedCount() {
        return this.wearMap.size();
    }

    private void pruneOldest(final int countToRemove) {
        Iterator<Long> it = this.wearMap.keySet().iterator();
        int removed = 0;
        while (it.hasNext() && removed < countToRemove) {
            it.next();
            it.remove();
            removed++;
        }
        if (removed > 0) {
            setDirty();
        }
    }
}
