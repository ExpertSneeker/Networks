package com.ytdd9527.networksexpansion.api.assembly;

import com.ytdd9527.networksexpansion.api.assembly.AssemblyBuffer.Kind;
import com.ytdd9527.networksexpansion.api.assembly.AssemblyBuffer.Lot;
import com.ytdd9527.networksexpansion.api.assembly.AssemblyBuffer.Origin;
import com.ytdd9527.networksexpansion.implementation.machines.assembly.AssemblyDrive;
import com.ytdd9527.networksexpansion.implementation.machines.drive.CellDrive;
import com.ytdd9527.networksexpansion.implementation.machines.drive.EnderDrive;
import com.ytdd9527.networksexpansion.utils.ItemKey;
import io.github.sefiraat.networks.NetworkStorage;
import io.github.sefiraat.networks.Networks;
import io.github.sefiraat.networks.network.NetworkRoot;
import io.github.sefiraat.networks.network.stackcaches.ItemRequest;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Location;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One dispatch. Batch and sequential fetch share allocation, ownership and accounting. */
final class AssemblyProduction {
    private final MachineState state;
    private final AssemblyBuffer buffer;
    private final BlockMenu menu;
    private final Location location;
    private final Location controller;
    private final boolean batch;
    private final long changes;
    private final Map<ItemKey, Integer> symbols = new LinkedHashMap<>();
    private final Map<ItemKey, String> templates = new HashMap<>();
    private Map<ItemKey, Long> barrelAdjustments;
    private final List<Order> proposals = new ArrayList<>();
    private final List<Lot> retry = new ArrayList<>();
    private final StringBuilder manifest = new StringBuilder();
    private NetworkRoot root;
    private long now;
    private boolean changed;

    private record Order(Origin origin, ItemStack card, Recipe recipe, long limit, int units) {
        int slot() { return origin.slot(); }
        Lot product() { return new Lot(origin, Kind.PRODUCT, recipe.outputExactKey()); }
        Lot input(ItemKey key) { return new Lot(origin, Kind.INPUT, key); }
        Order limited(long limit) { return new Order(origin, card, recipe, limit, units); }
    }

    AssemblyProduction(BlockMenu menu, MachineState state, NetworkRoot root) {
        this.menu = menu;
        this.state = state;
        this.buffer = state.buffer;
        this.location = menu.getLocation();
        this.root = root;
        this.controller = root.getNodePosition();
        this.batch = Networks.getConfigManager().isAssemblyBatchFetch();
        this.changes = state.changes;
    }

    boolean propose() {
        if (!state.available() || state.journal.busy()) return false;
        now = System.currentTimeMillis();
        if (state.throttled) return false;
        for (Lot lot : buffer.rotate(now)) {
            if (room(lot.key()) > 0) retry.add(lot);
            else buffer.defer(lot, now);
        }
        if (!state.outputThrottled) {
            for (int i = 0; i < AssemblyBuffer.ROWS; i++) collect(i);
        }
        if (proposals.isEmpty() && retry.isEmpty()) return false;
        String before = buffer.encode();
        // Each side of a checkpoint and its item dictionary get at most one quarter of the
        // byte budget. Reserve for every new exact lot, including the whole output being refused.
        // Base64 is ASCII. Header, integer, UUID and bounded receipt rows fit in the fourth quarter.
        long budget = AssemblyFiles.MAX_BYTES / 4 - before.length();
        for (var it = proposals.iterator(); it.hasNext();) {
            Order order = it.next();
            long bytes = 128L + template(order.product().key()).length();
            for (Ingredient ingredient : order.recipe().ingredients()) {
                if (buffer.amount(order.input(ingredient.exactKey())) == 0) {
                    bytes += 128L + template(ingredient.exactKey()).length();
                }
            }
            if (bytes > budget) {
                state.saturated[order.slot()] = true;
                state.nextProbeAt[order.slot()] = now + AssemblyRound.PROBE_RETRY_MS;
                it.remove();
            } else {
                budget -= bytes;
            }
        }
        if (proposals.isEmpty() && retry.isEmpty()) return false;
        manifest.append("NETWORK\t").append(controller.getBlockX()).append('\t')
            .append(controller.getBlockY()).append('\t').append(controller.getBlockZ()).append('\t')
            .append(batch).append('\n');
        for (Order order : proposals) {
            int i = order.slot();
            int output = symbol(order.recipe().outputExactKey());
            manifest.append("PLAN\t").append(i).append('\t').append(order.origin().generation()).append('\t')
                .append(state.cachedMode[i]).append('\t').append(state.cachedRemaining[i]).append('\t')
                .append(state.cachedKeep[i]).append('\t').append(order.limit()).append('\t')
                .append(output).append('\t').append(order.units()).append('\n');
            for (Ingredient item : order.recipe().ingredients()) {
                int input = symbol(item.exactKey());
                manifest.append("NEED\t").append(i).append('\t').append(input).append('\t')
                    .append(item.amountPerCraft()).append('\n');
            }
        }
        for (Lot lot : retry) {
            int key = symbol(lot.key());
            manifest.append("RETRY\t").append(lot.origin().slot()).append('\t')
                .append(lot.origin().generation()).append('\t').append(lot.kind()).append('\t')
                .append(key).append('\t').append(buffer.amount(lot)).append('\n');
        }
        state.journal.submit(before, manifest.toString(), this::valid, this::execute);
        return true;
    }

    private String template(ItemKey item) {
        return templates.computeIfAbsent(item, AssemblyBuffer::encode);
    }

    private int symbol(ItemKey item) {
        return symbols.computeIfAbsent(item, key -> {
            int index = symbols.size();
            manifest.append("ITEM\t").append(index).append('\t').append(template(key)).append('\n');
            return index;
        });
    }

    private void collect(int i) {
        if (now < state.nextProbeAt[i] || state.cachedGear[i] <= 0) return;
        ItemStack card = menu.getItemInSlot(AssemblyDrive.RECIPE_SLOTS[i]);
        Recipe recipe = AssemblyRound.readRecipe(menu, i, card, state);
        if (recipe == null || card == null) return;
        Origin origin = Origin.of(i, state.recipeInstance[i], AssemblyRound.cardToken(card));
        if (buffer.amount(new Lot(origin, Kind.PRODUCT, recipe.outputExactKey())) > 0) {
            state.blocked[i] = true;
            return;
        }
        state.blocked[i] = false;
        state.saturated[i] = !buffer.fits(origin, recipe);
        if (state.saturated[i]) return;
        int units = recipe.output().getAmount();
        long cap = AssemblyRound.gearCap(state.cachedGear[i]);
        if (cap < 0) cap = Integer.MAX_VALUE;
        cap = Math.min(cap, Integer.MAX_VALUE / units);
        for (Ingredient cost : recipe.ingredients()) cap = Math.min(cap, Integer.MAX_VALUE / cost.amountPerCraft());
        if (state.cachedMode[i] == AssemblyDrive.MODE_PLAN) {
            cap = Math.min(cap, BatchAllocation.targetBatches(state.cachedRemaining[i], units));
        }
        if (cap <= 0) return;
        Order order = new Order(origin, card.clone(), recipe, cap, units);
        cap = limitStock(order, 0);
        if (cap <= 0) return;
        if (state.starved[i]) {
            var stock = root.getAllNetworkItemsKeyedView();
            for (Ingredient cost : recipe.ingredients()) {
                long seen = Math.max(0, stock.getOrDefault(cost.exactKey(), 0L));
                long held = buffer.amount(order.input(cost.exactKey()));
                if (BatchAllocation.addStock(seen, held) < cost.amountPerCraft()) return;
            }
        }
        cap = Math.min(cap, room(recipe.outputExactKey()) / units);
        if (cap <= 0) {
            state.blocked[i] = true;
            state.nextProbeAt[i] = now + AssemblyRound.PROBE_RETRY_MS;
            return;
        }
        proposals.add(order.limited(cap));
    }

    private long room(ItemKey key) {
        return Math.max(0L, root.getLeftCapacityFor(key.getItemStack()));
    }

    private long limitStock(Order order, long reserved) {
        int slot = order.slot();
        if (state.cachedMode[slot] != AssemblyDrive.MODE_REPLENISH) return order.limit();
        long target = state.cachedKeep[slot];
        if (target <= 0) return 0;
        ItemKey key = order.recipe().outputExactKey();
        long stock = Math.max(0L, root.getAllNetworkItemsKeyedView().getOrDefault(key, 0L));
        if (barrelAdjustments == null) barrelAdjustments = AssemblyTransfer.barrelAdjustments(root);
        long delta = barrelAdjustments.getOrDefault(key, 0L);
        stock = delta > 0 ? BatchAllocation.addStock(stock, delta) : Math.max(0L, stock + delta);
        stock = BatchAllocation.addStock(stock, AssemblyBuffer.outstanding(controller, key));
        stock = BatchAllocation.addStock(stock, reserved);
        String channel = AssemblyRound.smartChannel(menu);
        if (channel != null) {
            stock = BatchAllocation.addStock(stock, Math.max(0L, EnderDrive.channelStock(channel, order.recipe().output())));
        }
        return stock >= target ? 0 : Math.min(order.limit(), (target - stock) / order.units());
    }

    private boolean valid() {
        if (!state.enabled || !state.available() || state.changes != changes
                || !AssemblyRound.current(menu, state)) return false;
        NetworkRoot live = NetworkStorage.getRoot(location);
        if (live == null || !controller.equals(live.getNodePosition()) || !live.allowAccessInput(location)) return false;
        for (Order order : proposals) {
            ItemStack card = menu.getItemInSlot(AssemblyDrive.RECIPE_SLOTS[order.slot()]);
            if (card == null || !order.card().equals(card)) return false;
        }
        root = live;
        return true;
    }

    private void execute() {
        state.receipt.setLength(0);
        state.receipt.append(manifest);
        now = System.currentTimeMillis();
        AssemblyTransfer.run(() -> {
            // Old outputs can be credited once, regardless of which card is now installed.
            for (Lot lot : retry) if (lot.kind() == Kind.PRODUCT) offer(lot);
            // A display snapshot may precede a same-tick receipt or a direct inventory edit.
            // At most one forced refresh for the whole pending batch, only for live keep orders.
            if (changed || proposals.stream().anyMatch(order ->
                    state.cachedMode[order.slot()] == AssemblyDrive.MODE_REPLENISH)) refreshStock();
            if (root.allowAccessOutput(location)) {
                if (batch) process(proposals);
                else for (Order order : proposals) process(List.of(order));
            }
            // Same-generation carry had first refusal. Refund only what remains.
            for (Lot lot : retry) if (lot.kind() == Kind.INPUT) offer(lot);
            if (changed) root.markDirty();
            return null;
        });
        if (changed) {
            AssemblyRound.invalidateStock(controller, state);
            for (Order order : proposals) state.rowDisplays[order.slot()] = null;
        }
        if (menu.hasViewer()) AssemblyDisplay.refreshDisplays(menu, state, root, null);
        else AssemblyDisplay.refreshIdleStatusIcon(menu, state, root);
    }

    private void process(List<Order> candidates) {
        List<Order> orders = new ArrayList<>();
        Map<ItemKey, Long> reserved = new HashMap<>();
        List<BatchAllocation.Claim<ItemKey>> claims = new ArrayList<>();
        for (Order candidate : candidates) {
            ItemKey output = candidate.recipe().outputExactKey();
            long cap = limitStock(candidate, reserved.getOrDefault(output, 0L));
            cap = Math.min(cap, room(output) / candidate.units());
            if (cap <= 0) continue;
            Order order = candidate.limited(cap);
            Map<ItemKey, Integer> per = new LinkedHashMap<>();
            Map<ItemKey, Long> carry = new HashMap<>();
            for (Ingredient input : order.recipe().ingredients()) {
                ItemKey key = input.exactKey();
                per.put(key, input.amountPerCraft());
                long held = buffer.amount(order.input(key));
                if (held > 0) carry.put(key, held);
            }
            // Avoid collecting another full load for a missing counterpart.
            if (!carry.isEmpty()) {
                var stock = root.getAllNetworkItemsKeyedView();
                for (var cost : per.entrySet()) {
                    long have = BatchAllocation.addStock(Math.max(0L, stock.getOrDefault(cost.getKey(), 0L)),
                        carry.getOrDefault(cost.getKey(), 0L));
                    cap = Math.min(cap, have / cost.getValue());
                }
                if (cap <= 0) {
                    state.starved[order.slot()] = true;
                    continue;
                }
            }
            reserved.merge(output, cap * order.units(), Math::addExact);
            orders.add(order.limited(cap));
            claims.add(new BatchAllocation.Claim<>(order.slot(), cap, per, carry));
        }
        if (orders.isEmpty()) return;
        BatchAllocation<ItemKey> allocation = new BatchAllocation<>(claims);
        List<BatchAllocation.Share<ItemKey>> shares = allocation.settle(fetch(allocation.demand()));
        // Charge completed products now, including the part which has not yet been delivered.
        for (int i = 0; i < orders.size(); i++) {
            Order order = orders.get(i);
            BatchAllocation.Share<ItemKey> share = shares.get(i);
            int slot = order.slot();
            for (Ingredient item : order.recipe().ingredients()) {
                ItemKey key = item.exactKey();
                buffer.set(order.input(key), share.leftover().getOrDefault(key, 0L));
            }
            state.starved[slot] = share.crafts() < order.limit();
            if (share.crafts() == 0) {
                state.nextProbeAt[slot] = now + AssemblyRound.PROBE_RETRY_MS;
                continue;
            }
            changed = true;
            long produced = share.crafts() * order.units();
            buffer.set(order.product(), produced);
            state.receipt.append("MAKE\t").append(slot).append('\t').append(produced).append('\n');
            if (state.cachedMode[slot] == AssemblyDrive.MODE_PLAN) {
                AssemblyRound.settlePlanProgress(menu, AssemblyDrive.RECIPE_SLOTS[slot], order.card(),
                    state.cachedRemaining[slot], share.crafts(), order.units(), state, slot);
            }
            offer(order.product());
            state.blocked[slot] = buffer.amount(order.product()) > 0;
            if (state.cachedMode[slot] == AssemblyDrive.MODE_PLAN && state.cachedRemaining[slot] == 0) {
                state.starved[slot] = false;
            }
        }
        if (changed && !batch) refreshStock();
    }

    private void refreshStock() {
        root.markDirty();
        barrelAdjustments = null;
    }

    private Map<ItemKey, Long> fetch(Map<ItemKey, Long> demand) {
        Map<ItemKey, Long> result = new HashMap<>();
        List<ItemRequest> requests = new ArrayList<>();
        List<ItemKey> keys = new ArrayList<>();
        // Preserve the direct drive fast path only when its input view is also the authorized output view.
        var direct = root.getInputAbleCellDriveMenus();
        boolean permitted = !direct.isEmpty() && direct.equals(root.getOutputAbleCellDriveMenus());
        for (var need : demand.entrySet()) {
            ItemKey key = need.getKey();
            long remaining = need.getValue();
            if (permitted) {
                long actual = CellDrive.getStorage().takeItemDirectAmount(root.getDriveCache(), direct, key, remaining);
                if (actual < 0 || actual > remaining) throw new IllegalStateException("invalid cell receipt");
                if (actual > 0) result.put(key, actual);
                remaining -= actual;
            }
            while (remaining > 0) {
                int n = (int) Math.min(Integer.MAX_VALUE, remaining);
                keys.add(key);
                requests.add(new ItemRequest(key.getItemStack(), n));
                remaining -= n;
            }
        }
        if (!requests.isEmpty()) {
            List<ItemStack> fetched = batch ? root.getItemStacksBatch(location, requests) : new ArrayList<>();
            if (!batch) for (ItemRequest request : requests) fetched.add(root.getItemStack(location, request));
            if (!fetched.isEmpty() && fetched.size() != requests.size()) throw new IllegalStateException("receipt count");
            for (int i = 0; i < requests.size(); i++) {
                ItemStack stack = fetched.isEmpty() ? null : fetched.get(i);
                int actual = stack == null || stack.getType().isAir() ? 0 : stack.getAmount();
                if (actual < 0 || actual != requests.get(i).getReceivedAmount() || actual > requests.get(i).getOriginalAmount()
                        || (actual > 0 && !keys.get(i).matches(stack))) {
                    throw new IllegalStateException("inconsistent withdrawal");
                }
                if (actual > 0) result.merge(keys.get(i), (long) actual, Math::addExact);
            }
        }
        if (!result.isEmpty()) changed = true;
        result.forEach((k, n) -> state.receipt.append("TAKE\t").append(symbols.get(k)).append('\t').append(n).append('\n'));
        return result;
    }

    private void offer(Lot lot) {
        long n = buffer.amount(lot);
        if (n == 0) return;
        long attempt = Math.min(n, room(lot.key()));
        if (attempt <= 0) {
            buffer.defer(lot, now);
            return;
        }
        ItemStack incoming = lot.key().getItemStack();
        incoming.setAmount(Math.toIntExact(attempt));
        root.addItemStack(location, incoming);
        int left = incoming.getType().isAir() ? 0 : incoming.getAmount();
        if (left < 0 || left > attempt || (left != 0 && !lot.key().matches(incoming))) {
            throw new IllegalStateException("inconsistent deposit");
        }
        long accepted = attempt - left;
        if (accepted > 0) {
            changed = true;
            buffer.set(lot, n - accepted);
            state.receipt.append("SEND\t").append(lot.origin().slot()).append('\t').append(lot.origin().generation())
                .append('\t').append(lot.kind()).append('\t').append(symbols.get(lot.key())).append('\t')
                .append(accepted).append('\n');
        }
        buffer.defer(lot, now);
    }
}
