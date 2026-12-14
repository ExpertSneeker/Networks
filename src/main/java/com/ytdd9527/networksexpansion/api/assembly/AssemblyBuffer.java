package com.ytdd9527.networksexpansion.api.assembly;

import com.ytdd9527.networksexpansion.implementation.items.assembly.core.AssemblyCard;
import com.ytdd9527.networksexpansion.utils.ItemKey;
import org.bukkit.Location;
import org.bukkit.inventory.ItemStack;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Main-thread-owned stock. A slot can leave an old card draining while its replacement operates. */
final class AssemblyBuffer {
    static final int ROWS = 9;
    static final int PER_SLOT = 2 * (AssemblyCard.MAX_ENTRIES + 1);
    static final int RETRIES = 18;
    static final int MAX_DROP_STACKS = 96;
    private final LinkedHashMap<Lot, Long> quantities = new LinkedHashMap<>();
    private final Map<Lot, Long> retryAt = new HashMap<>();
    private static final Map<Location, Map<ItemKey, Long>> OUTSTANDING = new HashMap<>();
    private Location network;

    enum Kind { INPUT, PRODUCT }

    record Origin(int slot, UUID generation) {
        Origin {
            if (slot < 0 || slot >= ROWS) throw new IllegalArgumentException("slot");
        }

        static Origin of(int slot, String instance, String recipe) {
            return new Origin(slot, UUID.nameUUIDFromBytes((instance + ":" + recipe).getBytes(StandardCharsets.UTF_8)));
        }
    }

    record Lot(Origin origin, Kind kind, ItemKey key) {}

    long amount(Lot lot) {
        return quantities.getOrDefault(lot, 0L);
    }

    long count(ItemKey item) {
        return quantities.entrySet().stream().filter(e -> e.getKey().key().equals(item))
            .mapToLong(Map.Entry::getValue).sum();
    }

    long total(int slot, Kind kind) {
        long n = 0;
        for (var entry : quantities.entrySet()) {
            Lot lot = entry.getKey();
            if ((slot < 0 || slot == lot.origin().slot()) && kind == lot.kind()) n += entry.getValue();
        }
        return n;
    }

    long detached(int slot, Origin current) {
        long total = 0;
        for (var entry : quantities.entrySet()) {
            Origin source = entry.getKey().origin();
            if (source.slot() == slot && !source.equals(current)) total += entry.getValue();
        }
        return total;
    }

    boolean fits(Origin origin, Recipe recipe) {
        int count = 1;
        for (Lot lot : quantities.keySet()) {
            if (lot.origin().slot() == origin.slot()) count++;
        }
        for (Ingredient ingredient : recipe.ingredients()) {
            if (amount(new Lot(origin, Kind.INPUT, ingredient.exactKey())) == 0) count++;
        }
        return count <= PER_SLOT;
    }

    void set(Lot lot, long n) {
        if (n < 0 || n > Integer.MAX_VALUE) throw new IllegalStateException("lot bounds");
        long old = amount(lot);
        if (old == n) return;
        if (n == 0) {
            quantities.remove(lot);
            retryAt.remove(lot);
        } else {
            if (old == 0 && quantities.keySet().stream()
                    .filter(l -> l.origin().slot() == lot.origin().slot()).count() >= PER_SLOT) {
                throw new IllegalStateException("full slot ledger");
            }
            quantities.put(lot, n);
        }
        account(lot, n - old);
    }

    void attach(Location root) {
        if (java.util.Objects.equals(root, network)) return;
        quantities.forEach((lot, count) -> account(lot, -count));
        network = root == null ? null : root.clone();
        quantities.forEach(this::account);
    }

    private void account(Lot lot, long delta) {
        if (lot.kind() != Kind.PRODUCT || network == null) return;
        var stock = OUTSTANDING.computeIfAbsent(network, k -> new HashMap<>());
        long balance = stock.merge(lot.key(), delta, Math::addExact);
        if (balance < 0) throw new IllegalStateException("negative reservation");
        if (balance == 0) stock.remove(lot.key());
        if (stock.isEmpty()) OUTSTANDING.remove(network);
    }

    static long outstanding(Location root, ItemKey key) {
        return OUTSTANDING.getOrDefault(root, Map.of()).getOrDefault(key, 0L);
    }

    boolean empty() {
        return quantities.isEmpty();
    }

    List<Lot> lots() {
        return List.copyOf(quantities.keySet());
    }

    /** Move inspected lots to the tail, including failures. Never scan an unbounded backlog. */
    List<Lot> rotate(long now) {
        List<Lot> due = new ArrayList<>();
        int checks = Math.min(RETRIES, quantities.size());
        for (int i = 0; i < checks; i++) {
            var oldest = quantities.pollFirstEntry();
            Lot lot = oldest.getKey();
            quantities.put(lot, oldest.getValue());
            if (now >= retryAt.getOrDefault(lot, 0L)) due.add(lot);
        }
        return due;
    }

    void defer(Lot lot, long now) {
        if (amount(lot) > 0) retryAt.put(lot, now + AssemblyRound.PROBE_RETRY_MS);
    }

    long dropStacks() {
        long stacks = 0;
        for (var e : quantities.entrySet()) {
            stacks += BatchAllocation.targetBatches(e.getValue(), e.getKey().key().getItemStack().getMaxStackSize());
        }
        return stacks;
    }

    static String encode(ItemKey item) {
        return Base64.getEncoder().encodeToString(item.getItemStack().asOne().serializeAsBytes());
    }

    String encode() {
        StringBuilder text = new StringBuilder();
        quantities.forEach((lot, n) -> text.append("LOT\t").append(lot.origin().slot()).append('\t')
            .append(lot.origin().generation()).append('\t').append(lot.kind()).append('\t')
            .append(n).append('\t').append(encode(lot.key())).append('\n'));
        return text.append("END\t").append(quantities.size()).append('\n').toString();
    }

    static AssemblyBuffer decode(String body) {
        AssemblyBuffer result = new AssemblyBuffer();
        for (String row : body.split("\n")) {
            String[] fields = row.split("\t", -1);
            if (fields.length == 2 && fields[0].equals("END") && Integer.parseInt(fields[1]) == result.quantities.size()) {
                if (result.encode().length() > AssemblyFiles.MAX_BYTES / 4) throw new IllegalArgumentException("lot size");
                return result;
            }
            if (fields.length != 6 || !fields[0].equals("LOT")) throw new IllegalArgumentException("lot format");
            ItemStack item = ItemStack.deserializeBytes(Base64.getDecoder().decode(fields[5]));
            Origin origin = new Origin(Integer.parseInt(fields[1]), UUID.fromString(fields[2]));
            Lot lot = new Lot(origin, Kind.valueOf(fields[3]), ItemKey.exact(item));
            long n = Long.parseLong(fields[4]);
            if (item.getType().isAir() || item.getAmount() != 1 || n <= 0 || result.amount(lot) > 0) {
                throw new IllegalArgumentException("invalid lot");
            }
            result.set(lot, n);
        }
        throw new IllegalArgumentException("missing ledger footer");
    }
}
