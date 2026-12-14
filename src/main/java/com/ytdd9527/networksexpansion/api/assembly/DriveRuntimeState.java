package com.ytdd9527.networksexpansion.api.assembly;

import com.ytdd9527.networksexpansion.utils.ItemKey;
import org.bukkit.inventory.ItemStack;

public final class DriveRuntimeState {
    public volatile MachineState machineState;

    public long pendingCount(ItemStack item) {
        return machineState == null ? 0 : machineState.buffer.count(ItemKey.exact(item));
    }
}
