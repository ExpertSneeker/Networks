package com.ytdd9527.networksexpansion.implementation.machines.networks.grids;

import com.balugaq.jeg.api.recipe_complete.RecipeCompletableRegistry;
import com.balugaq.netex.api.enums.AmountHandleStrategy;
import com.balugaq.netex.api.enums.FeedbackType;
import com.balugaq.netex.api.helpers.Icon;
import com.balugaq.netex.api.helpers.SupportedCraftingTableRecipes;
import com.balugaq.netex.api.keybind.Action;
import com.balugaq.netex.api.keybind.ActionResult;
import com.balugaq.netex.api.keybind.Keybind;
import com.balugaq.netex.api.keybind.Keybinds;
import com.balugaq.netex.api.keybind.MultiActionHandle;
import com.balugaq.netex.api.visual.Screen;
import com.balugaq.netex.utils.BlockMenuUtil;
import com.balugaq.netex.utils.Debug;
import com.balugaq.netex.utils.Lang;
import com.balugaq.netex.utils.RootWriteLock;
import com.ytdd9527.networksexpansion.api.cell.VoidCellSupport;
import com.ytdd9527.networksexpansion.core.machines.AbstractGridNewStyle;
import com.ytdd9527.networksexpansion.utils.itemstacks.ItemStackUtil;
import io.github.sefiraat.networks.NetworkStorage;
import io.github.sefiraat.networks.Networks;
import io.github.sefiraat.networks.events.NetworkCraftEvent;
import io.github.sefiraat.networks.network.GridItemRequest;
import io.github.sefiraat.networks.network.NetworkRoot;
import io.github.sefiraat.networks.network.NodeDefinition;
import io.github.sefiraat.networks.network.stackcaches.ItemRequest;
import io.github.sefiraat.networks.slimefun.network.grid.GridCache;
import io.github.sefiraat.networks.slimefun.network.grid.GridCache.DisplayMode;
import io.github.sefiraat.networks.slimefun.network.grid.SlotLayout;
import io.github.sefiraat.networks.utils.Keys;
import io.github.sefiraat.networks.utils.StackUtils;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.recipes.RecipeType;
import me.mrCookieSlime.CSCoreLibPlugin.general.Inventory.ClickAction;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@NullMarked
@SuppressWarnings("DuplicatedCode")
public class SmartNetworkCraftingGridNewStyle extends AbstractGridNewStyle {
    private static final int[] BACKGROUND_SLOTS = {
        12, 29
    };

    private static final int[] DISPLAY_SLOTS = {
        4, 5, 6, 7,
        13, 14, 15, 16,
        22, 23, 24, 25,
        31, 32, 33, 34
    };

    private static final int RETURN_INGREDIENT_SLOT = 3;
    private static final int RETURN_OUTPUT_SLOT = 21;
    private static final int KEYBIND_BUTTON_SLOT = 28;

    private static final int CHANGE_SORT = 17;
    private static final int FILTER = 8;
    private static final int PAGE_PREVIOUS = 26;
    private static final int PAGE_NEXT = 35;
    private static final int TOGGLE_MODE_SLOT = 30;
    private static final int CRAFT_BUTTON_SLOT = 27;
    private static final int[] OUTPUT_SLOTS = {
        36, 37, 38, 39, 40, 41, 42, 43, 44,
        45, 46, 47, 48, 49, 50, 51, 52, 53
    };
    private static final int[] TEMPLATE_SLOTS = {
        0, 1, 2,
        9, 10, 11,
        18, 19, 20
    };
    public static int THRESHOLD = 4096;
    private final Keybinds smartOutsideKeybinds = Keybinds.create(Keys.newKey("smart-outside-keybinds"), it -> {
            it.usableKeybinds(
                Keybind.leftClick,
                Keybind.rightClick,
                Keybind.shiftLeftClick,
                Keybind.shiftRightClick,
                Keybind.shiftClick
            );

            Action storeItem = Action.of(Keys.newKey("store-item"), (p, s, stack, a, menu) -> {
                NodeDefinition definition = NetworkStorage.getNode(menu.getLocation());
                if (definition == null || definition.getNode() == null) {
                    return ActionResult.of(MultiActionHandle.CONTINUE, false);
                }

                NetworkRoot root = definition.getNode().getRoot();
                label:
                {
                    if (stack == null || stack.getType() == Material.AIR || stack.getAmount() <= 0) break label;

                    // 1. try store back into networks
                    root.addItemStack(menu.getLocation(), stack);
                    if (stack.getAmount() == 0) break label;

                    // 2. try store into output slots
                    BlockMenuUtil.pushItem(menu, stack, OUTPUT_SLOTS);
                    if (stack.getAmount() == 0) break label;

                    // 3. try store into ingredients slots
                    BlockMenuUtil.pushItem(menu, stack, getIngredientSlots());
                }
                return ActionResult.of(MultiActionHandle.BREAK, false);
            });

            it.usableActions(
                storeItem,
                Keybind.gridActionGenerate(this, AmountHandleStrategy.ONE, true),
                Keybind.gridActionGenerate(this, AmountHandleStrategy.STACK, true),
                Keybind.gridActionGenerate(this, AmountHandleStrategy.CUSTOM, true),
                Keybind.gridActionGenerate(this, AmountHandleStrategy.ASK, true)
            );
            it.defaultKeybinds(
                Keybind.shiftLeftClick, storeItem
            );
            it.defaultActionResult(ActionResult.of(MultiActionHandle.CONTINUE, true));
        })
        .generate();

    public SmartNetworkCraftingGridNewStyle(
        ItemGroup itemGroup,
        SlimefunItemStack item,
        RecipeType recipeType,
        ItemStack[] recipe) {
        super(itemGroup, item, recipeType, recipe);
        for (int i : TEMPLATE_SLOTS) {
            getSlotsToDrop().add(i);
        }
        for (int i : OUTPUT_SLOTS) {
            getSlotsToDrop().add(i);
        }

        if (Networks.getSupportedPluginManager().isJustEnoughGuide()) {
            try {
                RecipeCompletableRegistry.registerRecipeCompletable(this, getIngredientSlots(), false);
            } catch (Exception e) {
                Debug.trace(e);
            }
        }
    }

    @Override
    public void menuNewInstance(BlockMenu menu, Block b) {
        menu.replaceExistingItem(getToggleModeSlot(), getModeStack(DisplayMode.DISPLAY));
        menu.addMenuClickHandler(getToggleModeSlot(), (p, slot, item, action) -> {
            if (!action.isRightClicked()) {
                GridCache gridCache = getCacheMap().get(menu.getLocation());
                gridCache.toggleDisplayMode();
                menu.replaceExistingItem(getToggleModeSlot(), getModeStack(gridCache));
                updateDisplay(Screen.of(menu));
            }
            return false;
        });

        menu.replaceExistingItem(CRAFT_BUTTON_SLOT, Icon.CRAFT);
        menu.addMenuClickHandler(CRAFT_BUTTON_SLOT, (p, slot, item, action) -> {
            tryCraft(menu, p, action);
            return false;
        });

        menu.addItem(RETURN_INGREDIENT_SLOT, Icon.RETURN_INGREDIENT);
        menu.addMenuClickHandler(RETURN_INGREDIENT_SLOT, (p, s, i, a) -> {
            NodeDefinition definition = NetworkStorage.getNode(menu.getLocation());
            if (definition == null || definition.getNode() == null) return false;
            NetworkRoot root = definition.getNode().getRoot();
            for (int slot : getIngredientSlots()) {
                ItemStack stack = menu.getItemInSlot(slot);
                label:
                {
                    if (stack == null || stack.getType() == Material.AIR || stack.getAmount() <= 0) break label;

                    // 1. try store back into networks
                    root.addItemStack(menu.getLocation(), stack);
                    if (stack.getAmount() == 0) break label;

                    // 2. try store into output slots
                    BlockMenuUtil.pushItem(menu, stack, OUTPUT_SLOTS);
                }
            }
            return false;
        });
        menu.addItem(RETURN_OUTPUT_SLOT, Icon.RETURN_OUTPUT);
        menu.addMenuClickHandler(RETURN_OUTPUT_SLOT, (p, s, i, a) -> {
            NodeDefinition definition = NetworkStorage.getNode(menu.getLocation());
            if (definition == null || definition.getNode() == null) return false;
            NetworkRoot root = definition.getNode().getRoot();
            for (int slot : OUTPUT_SLOTS) {
                ItemStack stack = menu.getItemInSlot(slot);
                if (stack == null || stack.getType() == Material.AIR || stack.getAmount() <= 0) continue;
                // 1. try store back into networks
                root.addItemStack(menu.getLocation(), stack);
            }

            return false;
        });

        menu.addPlayerInventoryClickHandler(smartOutsideKeybinds);
        addKeybindSettingsButton(menu, getKeybindButtonSlot());
    }

    @Override
    protected SlotLayout slotLayout() {
        return new SlotLayout(
            BACKGROUND_SLOTS, DISPLAY_SLOTS, -1,
            CHANGE_SORT, PAGE_PREVIOUS, PAGE_NEXT, FILTER);
    }

    @Override
    public int getKeybindButtonSlot() {
        return KEYBIND_BUTTON_SLOT;
    }

    public int getToggleModeSlot() {
        return TOGGLE_MODE_SLOT;
    }

    // All clicks run on Paper's server thread. synchronized alone permits a listener to re-enter.
    private boolean crafting;

    private synchronized void tryCraft(BlockMenu menu, Player player, ClickAction action) {
        if (crafting) return;
        if (player.getWorld().getNearbyEntities(player.getLocation(), 5, 5, 5).size() >= THRESHOLD) {
            sendFeedback(menu.getLocation(), FeedbackType.TOO_MANY_ENTITIES);
            return;
        }
        NetworkRoot root = NetworkStorage.getRoot(menu.getLocation());
        if (root == null || !canUse(player, false)) return;

        crafting = true;
        try {
            craft(menu, player, root, action.isRightClicked() ? 64 : 1);
        } finally {
            crafting = false;
        }
    }

    private void craft(BlockMenu menu, Player player, NetworkRoot root, int times) {
        // Templates are never consumed. Count duplicate slots together, but withdraw one
        // physical item at a time so a mixed stack cannot mask a different component set.
        ItemStack[] templates = new ItemStack[TEMPLATE_SLOTS.length];
        Map<ItemStack, Integer> costs = new LinkedHashMap<>();
        for (int i = 0; i < templates.length; i++) {
            ItemStack item = menu.getItemInSlot(TEMPLATE_SLOTS[i]);
            if (empty(item)) continue;
            if (StackUtils.isContentContainer(item)) return;
            templates[i] = item.asOne();
            costs.merge(templates[i], 1, Integer::sum);
        }
        if (costs.isEmpty()) return;

        ItemStack crafted = null;
        List<ItemStack> remainders = new ArrayList<>();
        for (var entry : SupportedCraftingTableRecipes.getRecipes().entrySet()) {
            ItemStack[] recipe = entry.getKey();
            if (recipe.length != templates.length || !SupportedCraftingTableRecipes.testRecipe(templates, recipe)) continue;
            // This grid supports only one item per occupied enhanced-table slot.
            for (int i = 0; i < recipe.length; i++) {
                if (empty(recipe[i])) {
                    if (templates[i] != null) return;
                } else if (recipe[i].getAmount() != 1 || !recipe[i].isSimilar(templates[i])) {
                    return;
                }
            }
            // Match the enhanced workbench's container returns without transferring
            // the consumed item's custom ID or data to an empty bucket or bottle.
            for (ItemStack item : templates) {
                if (item == null) continue;
                switch (item.getType()) {
                    case WATER_BUCKET, LAVA_BUCKET, MILK_BUCKET -> remainders.add(new ItemStack(Material.BUCKET));
                    case POTION, DRAGON_BREATH, HONEY_BOTTLE -> remainders.add(new ItemStack(Material.GLASS_BOTTLE));
                    default -> { }
                }
            }
            if (empty(entry.getValue())) return;
            crafted = entry.getValue().clone();
            break;
        }
        if (crafted == null) {
            for (ItemStack item : costs.keySet()) {
                SlimefunItem sf = SlimefunItem.getByItem(item);
                if (sf != null && !sf.isUseableInWorkbench()) return;
            }
            var result = Bukkit.craftItemResult(copyStacks(templates), player.getWorld(), player);
            crafted = result.getResult();
            for (ItemStack item : result.getResultingMatrix()) if (!empty(item)) remainders.add(item);
            remainders.addAll(result.getOverflowItems());
        }
        if (!allowed(crafted, player)) return;

        for (int k = 0; k < times; k++) {
            for (var cost : costs.entrySet()) {
                if (!root.contains(new ItemRequest(cost.getKey().clone(), cost.getValue()))) return;
            }
            NetworkCraftEvent event = new NetworkCraftEvent(player, this, copyTemplates(templates), crafted.clone());
            Bukkit.getPluginManager().callEvent(event);
            if (event.isCancelled() || !allowed(event.getOutput(), player)) return;

            synchronized (RootWriteLock.get()) {
                if (NetworkStorage.getRoot(menu.getLocation()) != root
                    || !canUse(player, false) || !matches(menu, templates)) return;
                ItemStack[] before = outputs(menu);
                ItemStack[] after = copyTemplates(before);
                if (!place(after, event.getOutput())) return;
                for (ItemStack item : remainders) if (!place(after, item)) return;
                if (!commit(menu, player, root, templates, before, after)) return;
            }
        }
    }

    private static boolean empty(@Nullable ItemStack item) {
        return item == null || item.getType().isAir() || item.getAmount() <= 0;
    }

    private static boolean allowed(@Nullable ItemStack item, Player player) {
        if (empty(item) || item.getAmount() > item.getMaxStackSize() || !item.getType().isItem()) return false;
        SlimefunItem sf = SlimefunItem.getByItem(item);
        if (sf == null) return true;
        if (sf.isDisabled() || sf.isDisabledIn(player.getWorld())) {
            player.sendMessage(Lang.getString("messages.unsupported-operation.encoder.disabled_output"));
            return false;
        }
        return SupportedCraftingTableRecipes.allowedRecipe(sf)
            && !"coreagestech:ancient_merge".equals(sf.getRecipeType().getKey().toString())
            && sf.canUse(player, false);
    }

    private static boolean matches(BlockMenu menu, ItemStack[] templates) {
        for (int i = 0; i < templates.length; i++) {
            ItemStack item = menu.getItemInSlot(TEMPLATE_SLOTS[i]);
            if (empty(item) ? templates[i] != null : !item.isSimilar(templates[i])) return false;
        }
        return true;
    }

    private static ItemStack[] copyTemplates(ItemStack[] items) {
        return Arrays.stream(items).map(item -> item == null ? null : item.clone()).toArray(ItemStack[]::new);
    }

    private static ItemStack[] outputs(BlockMenu menu) {
        ItemStack[] result = new ItemStack[OUTPUT_SLOTS.length];
        for (int i = 0; i < result.length; i++) {
            ItemStack item = menu.getItemInSlot(OUTPUT_SLOTS[i]);
            if (!empty(item)) result[i] = item.clone();
        }
        return result;
    }

    // Simulate the entire output, including buckets, before touching the network.
    private static boolean place(ItemStack[] slots, ItemStack product) {
        int left = product.getAmount();
        for (ItemStack slot : slots) {
            if (slot == null || !slot.isSimilar(product)) continue;
            int add = Math.min(left, Math.max(0, slot.getMaxStackSize() - slot.getAmount()));
            slot.setAmount(slot.getAmount() + add);
            left -= add;
            if (left == 0) return true;
        }
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] != null) continue;
            int add = Math.min(left, product.getMaxStackSize());
            slots[i] = product.asQuantity(add);
            left -= add;
            if (left == 0) return true;
        }
        return false;
    }

    private static boolean commit(BlockMenu menu, Player player, NetworkRoot root, ItemStack[] templates,
                                  ItemStack[] before, ItemStack[] after) {
        List<ItemStack> received = new ArrayList<>();
        boolean done = false;
        int written = 0;
        try {
            for (ItemStack template : templates) {
                if (template == null) continue;
                var request = new GridItemRequest(template.clone(), 1, player);
                ItemStack actual = root.getItemStack(menu.getLocation(), request);
                if (empty(actual)) return false;
                received.add(actual);
                if (request.getReceivedAmount() != 1 || actual.getAmount() != 1 || !template.isSimilar(actual)) return false;
            }
            if (!matches(menu, templates) || !Arrays.equals(before, outputs(menu))) return false;
            for (int i = 0; i < after.length; i++) {
                if (!Objects.equals(before[i], after[i])) {
                    written = i + 1;
                    menu.replaceExistingItem(OUTPUT_SLOTS[i], after[i]);
                }
            }
            menu.markDirty();
            done = true;
            return true;
        } finally {
            if (!done) {
                for (int i = 0; i < written; i++) {
                    if (!Objects.equals(before[i], after[i])) menu.replaceExistingItem(OUTPUT_SLOTS[i], before[i]);
                }
                refund(menu, player, root, received);
            }
        }
    }

    private static void refund(BlockMenu menu, Player player, NetworkRoot root, List<ItemStack> received) {
        VoidCellSupport.suspend();
        try {
            for (ItemStack item : received) {
                // A barrel may void excess on its next tick. Never route a refund into one.
                if (root.getInputAbleBarrels().isEmpty()) root.addItemStack(menu.getLocation(), item);
                if (empty(item)) continue;
                ItemStack[] slots = outputs(menu);
                if (place(slots, item)) {
                    for (int i = 0; i < slots.length; i++) {
                        if (!Objects.equals(slots[i], menu.getItemInSlot(OUTPUT_SLOTS[i]))) {
                            menu.replaceExistingItem(OUTPUT_SLOTS[i], slots[i]);
                        }
                    }
                    menu.markDirty();
                } else {
                    for (ItemStack left : player.getInventory().addItem(item).values()) {
                        player.getWorld().dropItem(player.getLocation(), left);
                    }
                }
            }
        } finally {
            VoidCellSupport.resume();
        }
    }

    public int[] getIngredientSlots() {
        return TEMPLATE_SLOTS;
    }

    @Override
    public List<Keybinds> keybinds() {
        return List.of(displayKeybinds(), smartOutsideKeybinds);
    }

    public ItemStack[] copyStacks(@Nullable ItemStack[] array) {
        return Arrays.stream(array).map(i -> i == null ? ItemStackUtil.AIR : i.clone()).toArray(ItemStack[]::new);
    }
}
