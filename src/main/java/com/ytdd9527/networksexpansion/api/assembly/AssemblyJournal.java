package com.ytdd9527.networksexpansion.api.assembly;

import com.balugaq.netex.utils.Debug;
import com.balugaq.netex.utils.Lang;
import com.balugaq.netex.utils.Scheduling;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.ytdd9527.networksexpansion.api.assembly.AssemblyFiles.Address;
import com.ytdd9527.networksexpansion.api.assembly.AssemblyFiles.Checkpoint;
import com.ytdd9527.networksexpansion.api.cell.CellnetText;
import io.github.sefiraat.networks.Networks;
import org.bukkit.Bukkit;
import org.bukkit.Location;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** The server thread owns the state machine. Only immutable byte/file work is delegated. */
public final class AssemblyJournal {
    private static final String MARKER = "assembly_ledger_v1";
    private static final int MAX_WRITES = 256;
    private static final Set<AssemblyJournal> BUSY = new HashSet<>();
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Networks-Assembly-IO");
        t.setDaemon(true);
        return t;
    });
    private static AssemblyFiles store;
    private static boolean stopping;
    private final Address address;
    private final SlimefunBlockData data;
    private final MachineState state;
    private UUID id = UUID.randomUUID();
    private long revision;
    private CompletableFuture<Void> write;
    private boolean preparing;
    private boolean mutating;
    private boolean retired;
    private String marker;
    private String priorLots;
    private Checkpoint prepared;
    private BooleanSupplier valid;
    private Runnable action;

    AssemblyJournal(SlimefunBlockData data, MachineState state) {
        this.data = data;
        this.state = state;
        Location l = data.getLocation();
        this.address = new Address(l.getWorld().getUID(), l.getBlockX(), l.getBlockY(), l.getBlockZ());
        try {
            if (store == null) {
                Path folder = Networks.getInstance().getDataFolder().toPath().resolve("assembly-v1");
                store = new AssemblyFiles(folder, UUID.randomUUID());
            }
            marker = data.getData(MARKER);
            Checkpoint saved = store.load(address, marker);
            if (saved != null) {
                id = saved.id();
                revision = saved.revision();
                state.buffer = AssemblyBuffer.decode(saved.body());
            }
            for (int i = 0; i < state.recipeInstance.length; i++) {
                String previous = data.getData(slotKey(i));
                state.recipeInstance[i] = previous == null ? id.toString() : UUID.fromString(previous).toString();
            }
            state.ready = true;
        } catch (IOException | RuntimeException e) {
            quarantine(e);
        }
    }

    private static String slotKey(int index) {
        return "assembly_card_slot_" + index;
    }

    void rotate(int index) {
        String value = UUID.randomUUID().toString();
        data.setData(slotKey(index), value);
        state.recipeInstance[index] = value;
    }

    boolean matches(SlimefunBlockData block) {
        return owns(block) && !block.isPendingRemove();
    }

    private boolean owns(SlimefunBlockData block) {
        return !retired && block == data && block.isDataLoaded()
            && java.util.Objects.equals(marker, block.getData(MARKER));
    }

    private void quarantine(Throwable cause) {
        state.quarantined = true;
        state.lastStatusEnabled = null;
        if (cause instanceof InterruptedException) Thread.currentThread().interrupt();
        Networks.getInstance().getLogger().severe(Lang.getString(CellnetText.ASSEMBLY_AUDIT_LOG, address.key()));
        Debug.trace(cause, "assembly " + address.key());
    }

    private interface FileOperation {
        void execute() throws IOException;
    }

    private static CompletableFuture<Void> async(FileOperation job) {
        return CompletableFuture.runAsync(() -> {
            try {
                job.execute();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, WRITER);
    }

    private Checkpoint intent(String previous, String text) {
        if (!matches(data) || state.quarantined || stopping) throw new IllegalStateException("invalid owner");
        priorLots = previous;
        return new Checkpoint(id, Math.incrementExact(revision), priorLots + text);
    }

    static boolean inFlight(Location l) {
        if (BUSY.isEmpty()) return false;
        var key = new Address(l.getWorld().getUID(), l.getBlockX(), l.getBlockY(), l.getBlockZ());
        for (var journal : BUSY) if (journal.address.equals(key)) return true;
        return false;
    }

    /** Quarantined while loading. A machine that failed during a transfer of this session never qualifies. */
    boolean heldSinceLoad() {
        return state.quarantined && !state.ready && !stopping && !retired && !busy() && matches(data);
    }

    CompletableFuture<AssemblyFiles.Unsealed> inspect() {
        String expected = marker;
        return CompletableFuture.supplyAsync(() -> {
            try {
                return store.inspect(address, expected);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, WRITER);
    }

    CompletableFuture<Void> release(String token) {
        String expected = marker;
        return async(() -> store.release(address, expected, token));
    }

    String key() {
        return address.key();
    }

    boolean busy() {
        return write != null || mutating;
    }

    /** Must recheck the live owner, menu, card, controller and enabled state after prepare. */
    void submit(String previous, String text, BooleanSupplier valid, Runnable action) {
        if (busy() || stopping || state.quarantined || BUSY.size() >= MAX_WRITES) return;
        try {
            Checkpoint before = intent(previous, text);
            String expected = marker;
            prepared = before;
            this.valid = valid;
            this.action = action;
            preparing = true;
            BUSY.add(this);
            write = async(() -> store.prepareChecked(address, before, expected));
            Scheduling.runLater(this::poll, 1L);
        } catch (RuntimeException e) {
            quarantine(e);
        }
    }

    private void poll() {
        if (write == null || stopping) return;
        if (!write.isDone()) {
            // A zero-delay runTask submitted from a scheduler heartbeat can run in that heartbeat.
            // Never spin on the server thread while the private writer forces an intent.
            Scheduling.runLater(this::poll, 1L);
            return;
        }
        try {
            write.join();
            if (!preparing) {
                clear();
                return;
            }
            preparing = false;
            if (!state.available() || !matches(data) || !valid.getAsBoolean()) {
                Checkpoint expected = prepared;
                write = async(() -> store.abortBeforeMutation(address, expected));
            } else {
                mutating = true;
                action.run();
                if (!matches(data)) throw new IllegalStateException("owner changed during transfer");
                Checkpoint after = new Checkpoint(id, ++revision,
                    state.buffer.encode() + state.receipt + "BEFORE\n" + priorLots);
                marker = after.marker();
                data.setData(MARKER, marker);
                write = async(() -> store.commit(address, after, false));
                mutating = false;
            }
            action = null;
            valid = null;
            Scheduling.runLater(this::poll, 1L);
        } catch (RuntimeException e) {
            // Never erase an intent once a transfer may have started.
            if (mutating) preserveInterruption(prepared, priorLots, e);
            clear();
            quarantine(e);
        }
    }

    private void preserveInterruption(Checkpoint transaction, String before, RuntimeException failure) {
        try {
            // Some native calls may have completed even if a subsequent call failed.
            // Keep the observations for an operator. They must never be replayed or treated as totals.
            String observed;
            try {
                observed = state.buffer.encode();
            } catch (RuntimeException error) {
                failure.addSuppressed(error);
                observed = "UNAVAILABLE\n";
            }
            Checkpoint partial = new Checkpoint(transaction.id(), transaction.revision(),
                observed + state.receipt + "BEFORE\n" + before);
            var logger = Networks.getInstance().getLogger();
            async(() -> store.interrupted(address, partial)).whenComplete((ignored, error) -> {
                if (error != null) logger.log(java.util.logging.Level.SEVERE, "assembly review " + address.key(), error);
            });
        } catch (RuntimeException error) {
            failure.addSuppressed(error);
        }
    }

    private void clear() {
        BUSY.remove(this);
        write = null;
        valid = null;
        action = null;
        prepared = null;
        priorLots = null;
        preparing = false;
        mutating = false;
    }

    /** Only graceful shutdown drains the writer synchronously. */
    private boolean finish(long deadline) {
        if (mutating || state.quarantined) return false;
        try {
            if (write != null) {
                write.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (preparing) store.abortBeforeMutation(address, prepared);
                clear();
            }
            return true;
        } catch (Exception e) {
            clear();
            quarantine(e);
            return false;
        }
    }

    boolean retire(SlimefunBlockData block, Runnable drop) {
        // Slimefun sets pendingRemove before the owner's break handler. No ordinary tick accepts it.
        if (stopping || busy() || !state.available() || !owns(block) || !block.isPendingRemove()) return false;
        try {
            if (revision == 0 && state.buffer.empty()) {
                retired = true;
                return true;
            }
            String before = state.buffer.encode();
            Checkpoint intent = new Checkpoint(id, Math.incrementExact(revision), before + "BREAK\n");
            store.prepareChecked(address, intent, marker);
            mutating = true;
            state.receipt.setLength(0);
            try {
                drop.run();
                if (!state.buffer.empty()) throw new IllegalStateException("unsettled drops");
            } catch (RuntimeException e) {
                preserveInterruption(intent, before, e);
                throw e;
            }
            store.commit(address, new Checkpoint(id, ++revision,
                state.buffer.encode() + "BREAK\n" + state.receipt + "BEFORE\n" + before), true);
            retired = true;
            return true;
        } catch (IOException | RuntimeException e) {
            quarantine(e);
            return false;
        } finally {
            mutating = false;
        }
    }

    public static void close() {
        stopping = true;
        try {
            boolean clean = true;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (AssemblyJournal journal : Set.copyOf(BUSY)) clean &= journal.finish(deadline);
            WRITER.shutdown();
            if (WRITER.awaitTermination(5, TimeUnit.SECONDS) && store != null && clean && Bukkit.isStopping()) {
                // Slimefun, player and world saves run AFTER this plugin's onDisable. A hard stop
                // in that window must not bless this session. No Bukkit calls from the hook.
                Thread owner = Thread.currentThread();
                AssemblyFiles files = store;
                var logger = Networks.getInstance().getLogger();
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try {
                        if (AssemblyFiles.postSaveExit(owner.getStackTrace())) files.seal();
                    } catch (IOException | RuntimeException failure) {
                        logger.log(java.util.logging.Level.SEVERE, "assembly shutdown seal", failure);
                    }
                }, "Networks-Assembly-Seal"));
            }
        } catch (RuntimeException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            Debug.trace(e, "assembly shutdown");
        }
    }
}
