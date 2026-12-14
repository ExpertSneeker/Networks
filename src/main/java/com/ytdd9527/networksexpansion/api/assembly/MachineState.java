package com.ytdd9527.networksexpansion.api.assembly;

import com.ytdd9527.networksexpansion.implementation.machines.assembly.AssemblyDrive;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

public final class MachineState {
    AssemblyBuffer buffer = new AssemblyBuffer();
    AssemblyJournal journal;
    final String[] recipeInstance = new String[AssemblyDrive.RECIPE_SLOTS.length];
    final StringBuilder receipt = new StringBuilder();
    final Object[] slotTickets = new Object[AssemblyDrive.RECIPE_SLOTS.length];
    final boolean[] starved = new boolean[AssemblyDrive.RECIPE_SLOTS.length];
    final boolean[] saturated = new boolean[AssemblyDrive.RECIPE_SLOTS.length];
    long changes;
    boolean ready;
    boolean quarantined;
    boolean throttled;
    boolean outputThrottled;
    long displayInputs = -1L;
    long displayProducts = -1L;

    public boolean available() {
        return ready && !quarantined;
    }

    public final boolean[] blocked = new boolean[AssemblyDrive.RECIPE_SLOTS.length];
    boolean displayThrottle;
    boolean displayOutputThrottle;
    public final long[] nextProbeAt = new long[AssemblyDrive.RECIPE_SLOTS.length];
    public final long[] cachedMode = new long[AssemblyDrive.RECIPE_SLOTS.length];
    public final long[] cachedTarget = new long[AssemblyDrive.RECIPE_SLOTS.length];
    public final long[] cachedKeep = new long[AssemblyDrive.RECIPE_SLOTS.length];
    public final long[] cachedRemaining = new long[AssemblyDrive.RECIPE_SLOTS.length];
    public final int[] cachedGear = new int[AssemblyDrive.RECIPE_SLOTS.length];
    public final ItemStack[] slotItemRefs = new ItemStack[AssemblyDrive.RECIPE_SLOTS.length];
    public final Recipe[] slotRecipes = new Recipe[AssemblyDrive.RECIPE_SLOTS.length];
    public final boolean[] lineNeedsStock = new boolean[AssemblyDrive.RECIPE_SLOTS.length];
    public boolean enabled = true;
    public boolean needsStockSnapshot;
    public int maxGear = AssemblyRound.GEAR_MAX - 1;
    public volatile long nextRun;
    @Nullable
    public Boolean lastStatusEnabled;
    @Nullable
    public Boolean lastStatusHadRoot;
    @Nullable
    public Boolean lastToggleEnabled;
    public final RowDisplay[] rowDisplays = new RowDisplay[AssemblyDrive.RECIPE_SLOTS.length];
    @Nullable
    public CachedSnapshot snapshot;
}
