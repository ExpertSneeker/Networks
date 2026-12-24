package com.ytdd9527.networksexpansion.api.assembly;

import com.balugaq.netex.utils.Lang;
import com.balugaq.netex.utils.Scheduling;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import com.ytdd9527.networksexpansion.api.assembly.AssemblyFiles.Unsealed;
import com.ytdd9527.networksexpansion.api.cell.CellnetText;
import com.ytdd9527.networksexpansion.implementation.machines.assembly.AssemblyDrive;
import io.github.sefiraat.networks.Networks;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Operator review of drives held because an earlier session never sealed. One machine at a time.
 * The recorded balance is adopted as is: nothing is granted, taken or replayed here.
 */
public final class AssemblyReview {
    private static final Set<Location> PENDING = new HashSet<>();

    private AssemblyReview() {
    }

    private record Held(Location location, BlockMenu menu, MachineState state, AssemblyJournal journal) {
        boolean current() {
            DriveRuntimeState runtime = AssemblyRound.RUNTIME_STATES.get(location);
            return runtime != null && runtime.machineState == state && state.journal == journal
                && AssemblyRound.current(menu, state) && journal.heldSinceLoad();
        }
    }

    public static void command(@NotNull CommandSender sender, @NotNull String[] args) {
        String action = args.length < 2 ? "" : args[1].toLowerCase(Locale.ROOT);
        if (action.equals("list") && args.length == 2) {
            list(sender);
            return;
        }
        boolean release = action.equals("release") && args.length == 7;
        if (!release && !(action.equals("inspect") && args.length == 6)) {
            sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_USAGE));
            return;
        }
        Location location;
        try {
            World world = Bukkit.getWorld(args[2]);
            location = world == null ? null : new Location(world, Integer.parseInt(args[3]),
                Integer.parseInt(args[4]), Integer.parseInt(args[5]));
        } catch (NumberFormatException e) {
            sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_USAGE));
            return;
        }
        Held held = find(sender, location);
        if (held == null) return;
        if (!PENDING.add(location)) {
            sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_BUSY));
            return;
        }
        inspect(sender, held, ledger -> {
            if (!release) {
                describe(sender, held, ledger);
                PENDING.remove(location);
            } else if (!ledger.token().equals(args[6])) {
                sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_STALE));
                PENDING.remove(location);
            } else {
                release(sender, held, ledger);
            }
        });
    }

    private static void list(CommandSender sender) {
        boolean any = false;
        for (var entry : AssemblyRound.RUNTIME_STATES.entrySet()) {
            MachineState state = entry.getValue().machineState;
            Location l = entry.getKey();
            if (state == null || !state.quarantined || l.getWorld() == null) continue;
            any = true;
            sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_HELD, l.getWorld().getName(),
                String.valueOf(l.getBlockX()), String.valueOf(l.getBlockY()), String.valueOf(l.getBlockZ())));
        }
        if (!any) sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_NONE));
    }

    /** Never loads a chunk. */
    private static Held find(CommandSender sender, Location location) {
        if (location == null || !location.isChunkLoaded()) {
            sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_NOT_LOADED));
            return null;
        }
        DriveRuntimeState runtime = AssemblyRound.RUNTIME_STATES.get(location);
        BlockMenu menu = StorageCacheUtils.getMenu(location);
        if (runtime == null || runtime.machineState == null || menu == null) {
            sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_NOT_LOADED));
            return null;
        }
        MachineState state = runtime.machineState;
        Held held = state.journal == null ? null : new Held(location, menu, state, state.journal);
        if (held == null || !held.current()) {
            sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_NOT_HELD));
            return null;
        }
        return held;
    }

    private static void inspect(CommandSender sender, Held held, Consumer<Unsealed> next) {
        held.journal().inspect().whenComplete((ledger, error) -> Scheduling.runAt(held.location(), () -> {
            try {
                if (error != null) throw new IllegalStateException(reason(error), error);
                if (!held.current()) throw new IllegalStateException("machine changed");
                // Every template must decode on this server before the balance can be adopted.
                AssemblyBuffer.decode(ledger.state().body());
                next.accept(ledger);
            } catch (RuntimeException e) {
                refuse(sender, held, e);
            }
        }));
    }

    private static void describe(CommandSender sender, Held held, Unsealed ledger) {
        Location l = held.location();
        sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_HEADER, held.journal().key(),
            String.valueOf(ledger.state().revision()), ledger.epoch().toString().substring(0, 8)));
        AssemblyBuffer balance = AssemblyBuffer.decode(ledger.state().body());
        for (AssemblyBuffer.Lot lot : balance.lots()) {
            sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_LOT,
                String.valueOf(lot.origin().slot() + 1), lot.kind().name(),
                name(lot.key().getItemStack()), String.valueOf(balance.amount(lot))));
        }
        if (balance.empty()) sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_BALANCE_EMPTY));
        sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_CONFIRM, l.getWorld().getName(),
            String.valueOf(l.getBlockX()), String.valueOf(l.getBlockY()), String.valueOf(l.getBlockZ()), ledger.token()));
    }

    private static String name(ItemStack item) {
        SlimefunItem known = SlimefunItem.getByItem(item);
        return known == null ? item.getType().getKey().toString() : known.getId();
    }

    private static void release(CommandSender sender, Held held, Unsealed ledger) {
        // Paused first, so a reload at any later point cannot start production unattended.
        AssemblyDrive.setEnabled(held.location(), false);
        held.state().enabled = false;
        String key = held.journal().key();
        String operator = sender.getName();
        held.journal().release(ledger.token()).whenComplete((ignored, error) -> Scheduling.runAt(held.location(), () -> {
            if (error != null) {
                refuse(sender, held, new IllegalStateException(reason(error), error));
                return;
            }
            PENDING.remove(held.location());
            Networks.getInstance().getLogger().warning("assembly review: " + operator + " released " + key
                + " revision " + ledger.state().revision() + " epoch " + ledger.epoch());
            if (!held.current()) {
                sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_RELEASED_UNLOADED, key));
                return;
            }
            MachineState state = held.state();
            state.journal = null;
            state.quarantined = false;
            state.receipt.setLength(0);
            state.lastStatusEnabled = null;
            state.lastToggleEnabled = null;
            state.changes++;
            // Loads through the ordinary path. Any new fault quarantines the machine again.
            boolean ready = AssemblyRound.attach(held.menu(), state);
            sender.sendMessage(ready ? Lang.getString(CellnetText.ASSEMBLY_REVIEW_RELEASED, key)
                : Lang.getString(CellnetText.ASSEMBLY_REVIEW_REFUSED, "reload failed"));
        }));
    }

    private static String reason(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof java.io.UncheckedIOException)
                && cause.getCause() != null) cause = cause.getCause();
        return String.valueOf(cause.getMessage());
    }

    private static void refuse(CommandSender sender, Held held, RuntimeException error) {
        PENDING.remove(held.location());
        Networks.getInstance().getLogger().log(Level.WARNING, "assembly review refused " + held.journal().key(), error);
        sender.sendMessage(Lang.getString(CellnetText.ASSEMBLY_REVIEW_REFUSED, String.valueOf(error.getMessage())));
    }
}
