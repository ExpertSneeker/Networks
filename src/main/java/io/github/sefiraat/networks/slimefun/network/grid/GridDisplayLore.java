package io.github.sefiraat.networks.slimefun.network.grid;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.List;

/** 网格显示额外两行提示。保留原物品的 Adventure 组件，取货时才能匹配真实库存。 */
public final class GridDisplayLore {
    private GridDisplayLore() {}

    public static void append(ItemMeta meta, List<String> lines) {
        List<Component> original = meta.lore();
        List<Component> display = original == null ? new ArrayList<>() : new ArrayList<>(original);
        for (String line : lines) {
            display.add(LegacyComponentSerializer.legacySection().deserialize(line));
        }
        meta.lore(display);
    }

    public static boolean remove(ItemMeta meta) {
        List<Component> display = meta.lore();
        if (display == null || display.size() < 2) {
            return false;
        }
        int originalSize = display.size() - 2;
        meta.lore(originalSize == 0 ? null : display.subList(0, originalSize));
        return true;
    }
}
