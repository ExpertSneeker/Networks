package com.ytdd9527.networksexpansion.api.assembly;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Pure arithmetic. A claim cannot spend another slot's carry. Only newly fetched items form the pool. */
final class BatchAllocation<K> {
    record Claim<K>(int index, long limit, Map<K, Integer> per, Map<K, Long> carry) {
        Claim {
            if (limit <= 0 || limit > Integer.MAX_VALUE || per.isEmpty() || !per.keySet().containsAll(carry.keySet())) {
                throw new IllegalArgumentException("claim");
            }
            per.forEach((key, n) -> {
                long held = carry.getOrDefault(key, 0L);
                if (n <= 0 || limit * n > Integer.MAX_VALUE || held < 0 || held > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("claim bounds");
                }
            });
        }

        long needed(K key) {
            return Math.max(0, limit * per.get(key) - carry.getOrDefault(key, 0L));
        }
    }

    record Share<K>(int index, long crafts, Map<K, Long> leftover) {}

    private final List<Claim<K>> claims;
    private final Map<K, Long> demand = new LinkedHashMap<>();

    BatchAllocation(List<Claim<K>> claims) {
        this.claims = List.copyOf(claims);
        for (Claim<K> claim : claims) {
            for (K key : claim.per().keySet()) {
                long need = claim.needed(key);
                if (need != 0) demand.merge(key, need, Math::addExact);
            }
        }
    }

    Map<K, Long> demand() {
        return java.util.Collections.unmodifiableMap(demand);
    }

    List<Share<K>> settle(Map<K, Long> taken) {
        Map<K, Long> pool = new LinkedHashMap<>(taken);
        pool.forEach((key, amount) -> {
            if (amount < 0 || amount > demand.getOrDefault(key, 0L)) {
                throw new IllegalStateException("unexpected receipt");
            }
        });
        List<Share<K>> shares = new ArrayList<>(claims.size());
        for (Claim<K> claim : claims) {
            // First find a complete recipe. No subtraction is allowed in this pass.
            long crafts = claim.limit();
            for (var cost : claim.per().entrySet()) {
                K key = cost.getKey();
                long available = claim.carry().getOrDefault(key, 0L) + pool.getOrDefault(key, 0L);
                crafts = Math.min(crafts, available / cost.getValue());
            }
            Map<K, Long> leftover = new LinkedHashMap<>();
            for (var cost : claim.per().entrySet()) {
                K key = cost.getKey();
                long delta = claim.carry().getOrDefault(key, 0L) - crafts * cost.getValue();
                if (delta < 0) pool.merge(key, delta, Math::addExact);
                if (delta > 0) leftover.put(key, delta);
            }
            shares.add(new Share<>(claim.index(), crafts, leftover));
        }
        // A later line may need a shared input which an earlier incomplete recipe could not consume.
        // Only after every complete recipe has settled, assign the exact unspent units to the claimants.
        for (int i = 0; i < claims.size(); i++) {
            Claim<K> claim = claims.get(i);
            Share<K> share = shares.get(i);
            for (var cost : claim.per().entrySet()) {
                K key = cost.getKey();
                long rest = pool.getOrDefault(key, 0L);
                if (rest == 0) continue;
                long spent = Math.max(0L, share.crafts() * cost.getValue() - claim.carry().getOrDefault(key, 0L));
                long give = Math.min(rest, claim.needed(key) - spent);
                if (give > 0) {
                    share.leftover().merge(key, give, Math::addExact);
                    pool.put(key, rest - give);
                }
            }
        }
        if (pool.values().stream().anyMatch(n -> n != 0L)) throw new IllegalStateException("unassigned input");
        return shares;
    }

    static long targetBatches(long remaining, int units) {
        return remaining > 0 ? 1L + (remaining - 1L) / units : 0L;
    }

    static long addStock(long stock, long addition) {
        return stock >= Long.MAX_VALUE - addition ? Long.MAX_VALUE : stock + addition;
    }
}
