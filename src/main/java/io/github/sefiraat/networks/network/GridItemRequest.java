package io.github.sefiraat.networks.network;

import io.github.sefiraat.networks.network.stackcaches.ItemRequest;
import io.github.sefiraat.networks.utils.StackUtils;
import lombok.Getter;
import org.bukkit.Tag;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@Getter
public class GridItemRequest extends ItemRequest {

    private final Player player;

    public GridItemRequest(@NotNull ItemStack itemStack, int amount, Player player) {
        super(itemStack, clampAmount(itemStack, amount));
        this.player = player;
    }

    public static boolean blocksWithdrawal(@Nullable ItemStack item) {
        return item != null && Tag.SHULKER_BOXES.isTagged(item.getType());
    }

    /** 潜影盒、收纳袋每次最多取一组（通常为 1 件），避免自定义数量把多件容器叠成超堆叠物品。 */
    private static int clampAmount(@NotNull ItemStack itemStack, int amount) {
        if (StackUtils.isContentContainer(itemStack)) {
            return Math.min(amount, Math.max(1, itemStack.getMaxStackSize()));
        }
        return amount;
    }
}
