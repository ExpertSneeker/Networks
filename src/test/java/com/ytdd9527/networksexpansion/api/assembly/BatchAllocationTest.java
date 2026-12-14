package com.ytdd9527.networksexpansion.api.assembly;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class BatchAllocationTest {
    private static final Map<String, Integer> SOLAR = Map.of("glass", 3, "silicon", 3, "iron", 3);

    @Test
    void incompleteSolarBatchHasExactChange() {
        var order = new BatchAllocation.Claim<>(0, 100L, SOLAR, Map.of());
        var allocation = new BatchAllocation<>(List.of(order));
        var actual = Map.of("glass", 300L, "silicon", 150L, "iron", 300L);
        var share = allocation.settle(actual).getFirst();
        assertEquals(50L, share.crafts());
        assertEquals(Map.of("glass", 150L, "iron", 150L), share.leftover());
        var refill = new BatchAllocation<>(List.of(new BatchAllocation.Claim<>(0, 50L, SOLAR, share.leftover())));
        assertEquals(Map.of("silicon", 150L), refill.demand());
        assertEquals(new BatchAllocation.Share<>(0, 50, Map.of()), refill.settle(refill.demand()).getFirst());
    }

    @Test
    void aShortFirstLineDoesNotConsumeAnotherLinesCompleteRecipe() {
        var allocation = new BatchAllocation<>(List.of(
            new BatchAllocation.Claim<>(0, 100L, SOLAR, Map.of("glass", 29L)),
            new BatchAllocation.Claim<>(1, 20L, Map.of("glass", 2), Map.of())));
        var shares = allocation.settle(Map.of("glass", 41L, "iron", 300L));
        assertEquals(0, shares.getFirst().crafts());
        assertEquals(20, shares.getLast().crafts());
        assertEquals(Map.of("glass", 30L, "iron", 300L), shares.getFirst().leftover());
        assertEquals(Map.of(), shares.getLast().leftover());
    }

    @Test
    void aClaimNeverStealsExistingCarryEvenWhenIdentical() {
        var allocation = new BatchAllocation<>(List.of(
            new BatchAllocation.Claim<>(0, 9L, Map.of("plain", 3), Map.of()),
            new BatchAllocation.Claim<>(1, 9L, Map.of("plain", 3), Map.of("plain", 28L))));
        var shares = allocation.settle(Map.of());
        assertEquals(0, shares.getFirst().crafts());
        assertEquals(9, shares.getLast().crafts());
        assertEquals(Map.of("plain", 1L), shares.getLast().leftover());
    }

    @Test
    void rejectsUnknownReceiptsAndNegativeOrHugeBounds() {
        var allocation = new BatchAllocation<>(List.of(new BatchAllocation.Claim<>(3, 1L, SOLAR, Map.of())));
        assertThrows(IllegalStateException.class, () -> allocation.settle(Map.of("other", 1L)));
        assertThrows(IllegalStateException.class, () -> allocation.settle(Map.of("iron", -1L)));
        assertThrows(IllegalStateException.class, () -> allocation.settle(Map.of("iron", 4L)));
        assertThrows(IllegalArgumentException.class,
            () -> new BatchAllocation.Claim<>(3, Integer.MAX_VALUE, SOLAR, Map.of()));
        assertThrows(IllegalArgumentException.class,
            () -> new BatchAllocation.Claim<>(3, 0, SOLAR, Map.of()));
    }

    @Test
    void infinityAndLargeGoalsDoNotWrap() {
        assertEquals(1L + (Long.MAX_VALUE - 1L) / 9, BatchAllocation.targetBatches(Long.MAX_VALUE, 9));
        assertEquals(Long.MAX_VALUE, BatchAllocation.addStock(Long.MAX_VALUE - 1, 10));
        assertEquals(0, BatchAllocation.targetBatches(0, 4));
        assertEquals(2, BatchAllocation.targetBatches(5, 4));
        var rows = new ArrayList<BatchAllocation.Claim<Integer>>();
        for (int i = 0; i < 9; i++) rows.add(new BatchAllocation.Claim<>(i, Integer.MAX_VALUE, Map.of(7, 1), Map.of()));
        var allocation = new BatchAllocation<>(rows);
        assertEquals(9L * Integer.MAX_VALUE, allocation.demand().get(7));
        assertEquals(9L * Integer.MAX_VALUE, allocation.settle(allocation.demand()).stream()
            .mapToLong(BatchAllocation.Share::crafts).sum());
    }

    @Test
    void seededNineLineFuzzConservesPerItemAndPerOrigin() {
        var random = new Random(0xC0A54);
        for (int round = 0; round < 10000; round++) {
            var claims = new ArrayList<BatchAllocation.Claim<Integer>>();
            for (int i = 0; i < 9; i++) {
                long batch = 1 + random.nextInt(8192);
                var per = new HashMap<Integer, Integer>();
                var carry = new HashMap<Integer, Long>();
                int count = 1 + random.nextInt(18);
                for (int item = 0; item < count; item++) {
                    int key = random.nextInt(22);
                    per.put(key, 1 + random.nextInt(64));
                    if (random.nextBoolean()) carry.put(key, (long) random.nextInt(4096));
                }
                claims.add(new BatchAllocation.Claim<>(i, batch, per, carry));
            }
            var allocation = new BatchAllocation<>(claims);
            var received = new HashMap<Integer, Long>();
            allocation.demand().forEach((item, n) -> received.put(item, random.nextLong(n + 1)));
            var shares = allocation.settle(received);
            var net = new HashMap<Integer, Long>();
            for (int i = 0; i < 9; i++) {
                var claim = claims.get(i);
                var share = shares.get(i);
                assertEquals(i, share.index());
                assertTrue(share.crafts() >= 0 && share.crafts() <= claim.limit());
                claim.per().forEach((key, cost) -> {
                    long fetched = cost * share.crafts() + share.leftover().getOrDefault(key, 0L)
                        - claim.carry().getOrDefault(key, 0L);
                    assertTrue(fetched >= 0 && fetched <= claim.needed(key));
                    if (fetched > 0) net.merge(key, fetched, Math::addExact);
                });
            }
            received.values().removeIf(n -> n == 0);
            assertEquals(received, net);
        }
    }
}
