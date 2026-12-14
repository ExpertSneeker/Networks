package com.ytdd9527.networksexpansion.api.assembly;

import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import com.ytdd9527.networksexpansion.api.cell.StorageCell;
import com.ytdd9527.networksexpansion.api.cell.VoidCellSupport;
import com.ytdd9527.networksexpansion.implementation.items.assembly.core.AssemblyCard;
import com.ytdd9527.networksexpansion.implementation.items.assembly.core.SmartCore;
import com.ytdd9527.networksexpansion.implementation.machines.assembly.AssemblyDrive;
import com.ytdd9527.networksexpansion.utils.ItemKey;
import io.github.sefiraat.networks.NetworkStorage;
import io.github.sefiraat.networks.network.NetworkRoot;
import io.github.sefiraat.networks.utils.Keys;
import io.github.sefiraat.networks.utils.StackUtils;
import io.github.thebusybiscuit.slimefun4.libraries.dough.data.persistent.PersistentDataAPI;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class AssemblyRound {

    public static final long MIN_INTERVAL_MS = 1000L;
    public static final long BACKOFF_INTERVAL_MS = 3000L;
    public static final long PROBE_RETRY_MS = 2000L;
    public static final int GEAR_MIN = 0;
    public static final int GEAR_MAX = 13;
    public static final long[] GEAR_LADDER = {1L, 4L, 8L, 16L, 32L, 64L, 128L, 256L, 512L, 1024L, 1728L, 3456L};

    public static final Map<Location, DriveRuntimeState> RUNTIME_STATES = new ConcurrentHashMap<>();
    public static final Set<Location> ACTIVE_DRIVES = ConcurrentHashMap.newKeySet();
    private static final long SNAPSHOT_TTL_MS = 5000L;
    private static final Map<Location, SharedSnapshot> SHARED_SNAPSHOT_BY_NETWORK = new ConcurrentHashMap<>();
    private static final long SHARED_SNAPSHOT_IDLE_MS = 3_600_000L;

    private AssemblyRound() {
    }

    public static DriveRuntimeState runtimeState(@NotNull Location loc) {
        return RUNTIME_STATES.computeIfAbsent(loc, k -> new DriveRuntimeState());
    }

    @NotNull
    public static CachedSnapshot sharedSnapshot(@NotNull NetworkRoot root) {
        long now = System.currentTimeMillis();
        Location networkId = root.getNodePosition();
        SharedSnapshot shared = SHARED_SNAPSHOT_BY_NETWORK.compute(networkId, (k, old) ->
            old != null && now < old.expiresAtMs()
                ? new SharedSnapshot(old.keyed(), old.expiresAtMs(), now)
                : new SharedSnapshot(root.getAllNetworkItemsKeyedView(), now + SNAPSHOT_TTL_MS, now));
        evictStaleNetworks(now);
        return new CachedSnapshot(shared.expiresAtMs(), shared.keyed());
    }

    private static void evictStaleNetworks(long now) {
        if (SHARED_SNAPSHOT_BY_NETWORK.size() <= 1) {
            return;
        }
        SHARED_SNAPSHOT_BY_NETWORK.values().removeIf(e -> now - e.lastAccessAtMs() > SHARED_SNAPSHOT_IDLE_MS);
    }

    static void invalidateStock(Location controller, MachineState state) {
        SHARED_SNAPSHOT_BY_NETWORK.remove(controller);
        state.snapshot = null;
    }

    public static boolean current(BlockMenu menu, MachineState state) {
        Location location = menu.getLocation();
        DriveRuntimeState runtime = RUNTIME_STATES.get(location);
        if (runtime == null || runtime.machineState != state || !location.isChunkLoaded()) return false;
        SlimefunBlockData data = StorageCacheUtils.getBlock(location);
        return data != null && data.isDataLoaded() && !data.isPendingRemove() && data.getBlockMenu() == menu
            && StorageCacheUtils.getSfItem(location) instanceof AssemblyDrive
            && (state.journal == null || state.journal.matches(data));
    }

    public static boolean attach(BlockMenu menu, MachineState state) {
        if (!current(menu, state)) return false;
        if (state.journal == null) {
            if (AssemblyJournal.inFlight(menu.getLocation())) return false;
            state.journal = new AssemblyJournal(StorageCacheUtils.getBlock(menu.getLocation()), state);
        }
        return state.available();
    }

    public static void release(Location location) {
        DriveRuntimeState runtime = RUNTIME_STATES.remove(location);
        ACTIVE_DRIVES.remove(location);
        if (runtime != null && runtime.machineState != null) release(runtime.machineState);
    }

    static void release(MachineState state) {
        // Invalidate queued work and let a pending commit finish without blocking chunk unload.
        // A replacement cannot attach to the same address until that writer has drained.
        state.buffer.attach(null);
        state.ready = false;
    }

    static void changeCard(MachineState state, int index) {
        state.journal.rotate(index);
        state.changes++;
        state.slotTickets[index] = new Object();
    }

    public static boolean tick(BlockMenu menu, MachineState state, @Nullable NetworkRoot root) {
        if (!attach(menu, state)) return false;
        state.buffer.attach(root == null ? null : root.getNodePosition());
        state.throttled = state.enabled && root != null && !root.allowAccessInput(menu.getLocation());
        state.outputThrottled = state.enabled && root != null && !root.allowAccessOutput(menu.getLocation());
        if (!state.enabled || root == null || state.journal.busy()) return false;
        return AssemblyTransfer.run(() -> new AssemblyProduction(menu, state, root).propose());
    }

    public static boolean retire(BlockMenu menu, MachineState state) {
        Location location = menu.getLocation();
        SlimefunBlockData data = StorageCacheUtils.getBlock(location);
        if (data == null || !data.isDataLoaded() || !data.isPendingRemove() || data.getBlockMenu() != menu
                || !(StorageCacheUtils.getSfItem(location) instanceof AssemblyDrive)) return false;
        if (AssemblyJournal.inFlight(location)) return false;
        if (state.journal == null) state.journal = new AssemblyJournal(data, state);
        if (!state.available() || state.buffer.dropStacks() > AssemblyBuffer.MAX_DROP_STACKS) return false;
        return state.journal.retire(data, () -> {
            NetworkRoot root = NetworkStorage.getRoot(location);
            int ordinal = 0;
            for (AssemblyBuffer.Lot lot : state.buffer.lots()) {
                ItemStack item = lot.key().getItemStack();
                long remaining = state.buffer.amount(lot);
                long initial = remaining;
                if (root != null && root.allowAccessInput(location)) {
                    item.setAmount(Math.toIntExact(remaining));
                    AssemblyTransfer.run(() -> {
                        root.addItemStack(location, item);
                        root.markDirty();
                        return null;
                    });
                    int left = item.getType().isAir() ? 0 : item.getAmount();
                    if (left < 0 || left > remaining) throw new IllegalStateException("invalid break receipt");
                    remaining = left;
                }
                long dropped = remaining;
                while (remaining > 0) {
                    ItemStack drop = lot.key().getItemStack();
                    int count = (int) Math.min(drop.getMaxStackSize(), remaining);
                    drop.setAmount(count);
                    var entity = location.getWorld().dropItemNaturally(location.clone().add(0.5, 1, 0.5), drop);
                    if (!entity.isValid()) throw new IllegalStateException("drop rejected");
                    remaining -= count;
                }
                state.receipt.append("RETURN\t").append(ordinal++).append('\t')
                    .append(initial - dropped).append('\t').append(dropped).append('\n');
                state.buffer.set(lot, 0L);
            }
        });
    }

    static void settlePlanProgress(
            @NotNull BlockMenu blockMenu,
            int slot,
            @NotNull ItemStack blueprint,
            long remaining,
            long feasible,
            long units,
            @NotNull MachineState state,
            int index) {
        long left = Math.max(0L, remaining - feasible * units);
        BlueprintMeta.setMetaLong(blueprint, Keys.CRAFT_REMAINING, left);
        if (left <= 0L) {
            BlueprintMeta.setMetaLong(blueprint, Keys.CRAFT_TARGET, 0L);
        }
        state.cachedRemaining[index] = left;
        if (left <= 0L) {
            state.cachedTarget[index] = 0L;
        }
        blockMenu.replaceExistingItem(slot, blueprint);
        blockMenu.markDirty();
        state.slotItemRefs[index] = blueprint.clone();
    }

    @Nullable
    static String smartChannel(@NotNull BlockMenu blockMenu) {
        ItemStack core = blockMenu.getItemInSlot(AssemblyDrive.SMART_SLOT);
        if (core == null || !SmartCore.isSmartCore(core)) {
            return null;
        }
        return SmartCore.getChannel(core);
    }

    public static void updateStockFlag(@NotNull MachineState state, int index, @Nullable ItemStack blueprint) {
        state.changes++;
        state.slotTickets[index] = new Object();
        state.rowDisplays[index] = null;
        state.blocked[index] = false;
        state.saturated[index] = false;
        state.starved[index] = false;
        state.nextProbeAt[index] = 0L;
        state.slotItemRefs[index] = null;
        state.slotRecipes[index] = null;
        if (blueprint == null || blueprint.getType().isAir() || !AssemblyCard.isCard(blueprint)) {
            state.lineNeedsStock[index] = false;
            state.cachedMode[index] = AssemblyDrive.MODE_CONTINUOUS;
            state.cachedTarget[index] = 0L;
            state.cachedKeep[index] = 0L;
            state.cachedRemaining[index] = 0L;
            state.cachedGear[index] = GEAR_MIN;
        } else {
            state.cachedMode[index] = BlueprintMeta.getMetaLong(blueprint, Keys.CRAFT_MODE, AssemblyDrive.MODE_CONTINUOUS);
            state.cachedTarget[index] = BlueprintMeta.getMetaLong(blueprint, Keys.CRAFT_TARGET, 0L);
            state.cachedKeep[index] = BlueprintMeta.getMetaLong(blueprint, Keys.CRAFT_KEEP, 0L);
            state.cachedGear[index] = Math.min(gearOf(blueprint), state.maxGear);
            long target = state.cachedTarget[index];
            state.cachedRemaining[index] = target > 0
                ? BlueprintMeta.getMetaLong(blueprint, Keys.CRAFT_REMAINING, target)
                : 0L;
            state.lineNeedsStock[index] =
                state.cachedMode[index] == AssemblyDrive.MODE_REPLENISH && state.cachedGear[index] > GEAR_MIN;
        }
        state.needsStockSnapshot = anyNeedsStock(state);
    }

    private static boolean anyNeedsStock(@NotNull MachineState state) {
        for (boolean need : state.lineNeedsStock) {
            if (need) {
                return true;
            }
        }
        return false;
    }

    static long gearCap(int gear) {
        if (gear <= GEAR_MIN) {
            return 0L;
        }
        if (gear > GEAR_LADDER.length) {
            return -1L;
        }
        return GEAR_LADDER[gear - 1];
    }

    public static int gearOf(@NotNull ItemStack blueprint) {
        long raw = BlueprintMeta.getMetaLong(blueprint, Keys.CRAFT_GEAR, 1L);
        return (int) Math.max(GEAR_MIN, Math.min(GEAR_MAX, raw));
    }

    public static long craftableFromSnapshot(@NotNull Recipe recipe, @NotNull CachedSnapshot snapshot) {
        long craftable = Long.MAX_VALUE;
        for (Ingredient ingredient : recipe.ingredients()) {
            Long have = snapshot.keyed().get(ingredient.exactKey());
            long count = have == null ? 0L : Math.max(0L, have);
            craftable = Math.min(craftable, count / ingredient.amountPerCraft());
            if (craftable == 0L) {
                return 0L;
            }
        }
        return craftable;
    }

    public static long snapshotStock(@NotNull CachedSnapshot snapshot, @NotNull ItemKey key) {
        Long have = snapshot.keyed().get(key);
        return have == null ? 0L : Math.max(0L, have);
    }

    @Nullable
    public static Recipe readRecipe(@NotNull BlockMenu blockMenu, int index, @Nullable ItemStack item, @Nullable MachineState state) {
        if (item == null || item.getType().isAir()) {
            return null;
        }
        if (state != null) {
            if (state.slotItemRefs[index] == item) {
                return state.slotRecipes[index];
            }
            ItemStack cachedRef = state.slotItemRefs[index];
            if (cachedRef != null && item.isSimilar(cachedRef)) {
                return state.slotRecipes[index];
            }
        }
        Recipe recipe = isSlotMarker(item) || !AssemblyCard.isCard(item) ? null : parseRecipe(item);
        if (state != null) {
            state.slotItemRefs[index] = item.clone();
            state.slotRecipes[index] = recipe;
        }
        return recipe;
    }

    @Nullable
    static String cardToken(@NotNull ItemStack item) {
        if (item.getType() != Material.PAPER || !item.hasItemMeta()) {
            return null;
        }
        var meta = item.getItemMeta();
        if (meta == null) {
            return null;
        }
        String token = PersistentDataAPI.getString(meta, Keys.ASSEMBLY_CARD_HASH);
        return token == null || token.isEmpty() ? null : token;
    }

    @Nullable
    private static Recipe parseRecipe(@NotNull ItemStack item) {
        AssemblyCard.RecipeEntry entry = AssemblyCard.readCard(item);
        return entry == null ? null : toRecipe(entry.ingredients(), entry.output());
    }

    @Nullable
    private static Recipe toRecipe(@NotNull List<ItemStack> rawIngredients, @NotNull ItemStack rawOutput) {
        if (rawIngredients.isEmpty() || rawIngredients.size() > AssemblyCard.MAX_ENTRIES
                || rawOutput.getType().isAir() || rawOutput.getAmount() <= 0 || StackUtils.isBlacklisted(rawOutput)) {
            return null;
        }
        Map<ItemKey, Integer> costs = new LinkedHashMap<>();
        long total = 0L;
        for (ItemStack requested : rawIngredients) {
            if (StackUtils.isBlacklisted(requested)
                || StorageCell.isStorageCell(requested)
                || VoidCellSupport.isVoidCell(requested)) {
                return null;
            }
            total += requested.getAmount();
            if (requested.getAmount() <= 0 || total > AssemblyCard.MAX_TOTAL_AMOUNT) return null;
            costs.merge(ItemKey.exact(requested), requested.getAmount(), Math::addExact);
        }
        List<Ingredient> ingredients = new ArrayList<>(costs.size());
        for (var cost : costs.entrySet()) {
            ItemStack unit = cost.getKey().getItemStack();
            ingredients.add(new Ingredient(unit, cost.getValue(), new ItemKey(unit), cost.getKey()));
        }
        ItemStack output = rawOutput.clone();
        output.setAmount(Math.max(1, rawOutput.getAmount()));
        return new Recipe(output, List.copyOf(ingredients), new ItemKey(output), ItemKey.exact(output));
    }

    public static boolean isAcceptableRecipeItem(@Nullable ItemStack item) {
        return AssemblyCard.isCard(item);
    }

    public static boolean isSlotMarker(@Nullable ItemStack item) {
        if (item == null || item.getType() != Material.LIME_STAINED_GLASS_PANE || !item.hasItemMeta()) {
            return false;
        }
        var meta = item.getItemMeta();
        return meta != null
            && PersistentDataAPI.getByte(meta, Keys.ASSEMBLY_SLOT_MARKER) == 1;
    }
}
