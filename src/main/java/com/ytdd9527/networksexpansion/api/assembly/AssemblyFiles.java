package com.ytdd9527.networksexpansion.api.assembly;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Files contain only immutable UTF-8 and exact, single-unit item blobs. Never access Bukkit in the writer.
 * An intent is a fence, NOT a redo log. External inventories cannot join this transaction.
 */
final class AssemblyFiles {
    static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final String FORMAT = "A54.1";
    private final Path dir;
    private final UUID session;

    AssemblyFiles(Path dir, UUID session) {
        this.dir = dir;
        this.session = session;
    }

    record Address(UUID world, int x, int y, int z) {
        String key() { return world + "_" + x + "_" + y + "_" + z; }
    }

    record Checkpoint(UUID id, long revision, String body) {
        String marker() { return id + ":" + revision + ":" + digest(body.getBytes(StandardCharsets.UTF_8)); }
    }

    private Path file(Address address, String suffix) {
        return dir.resolve(address.key() + "." + suffix);
    }

    private Path seal(UUID epoch) {
        return dir.resolve(epoch + ".closed");
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] framed(String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES - 65) throw new IOException("ledger size");
        return (digest(bytes) + "\n" + body).getBytes(StandardCharsets.UTF_8);
    }

    private static String read(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_BYTES) {
            throw new IOException("ledger file");
        }
        String record = Files.readString(file);
        if (record.length() < 65 || record.charAt(64) != '\n'
                || !digest(record.substring(65).getBytes(StandardCharsets.UTF_8)).equals(record.substring(0, 64))) {
            throw new IOException("ledger checksum");
        }
        return record.substring(65);
    }

    private void create(Path file, String body) throws IOException {
        byte[] data = framed(body);
        Files.createDirectories(dir);
        try (FileChannel out = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) out.write(buffer);
            out.force(true);
        }
    }

    private String encode(String type, Address address, Checkpoint state) {
        return String.join("\t", FORMAT, type, session.toString(), address.key(), state.id().toString(),
                Long.toString(state.revision())) + "\n" + state.body();
    }

    void prepare(Address address, Checkpoint intent) throws IOException {
        create(file(address, "intent"), encode("PREPARE", address, intent));
    }

    void prepareChecked(Address address, Checkpoint intent, String previousMarker) throws IOException {
        Checkpoint previous = load(address, previousMarker);
        if (previous == null ? intent.revision() != 1
                : !previous.id().equals(intent.id()) || previous.revision() != intent.revision() - 1) {
            throw new IOException("wrong predecessor");
        }
        prepare(address, intent);
    }

    private void verifyIntent(Address address, Checkpoint state) throws IOException {
        String expected = encode("PREPARE", address, new Checkpoint(state.id(), state.revision(), ""));
        if (!read(file(address, "intent")).startsWith(expected)) throw new IOException("foreign intent");
    }

    void abortBeforeMutation(Address address, Checkpoint before) throws IOException {
        verifyIntent(address, before);
        Files.delete(file(address, "intent"));
    }

    void interrupted(Address address, Checkpoint partial) throws IOException {
        // Diagnostic observations only. Leave the prior state and the write fence untouched.
        create(file(address, "review"), encode("INTERRUPTED", address, partial));
    }

    void commit(Address address, Checkpoint state, boolean retired) throws IOException {
        try {
            verifyIntent(address, state);
            Path next = file(address, "next");
            create(next, encode(retired ? "RETIRED" : "COMMIT", address, state));
            Files.move(next, file(address, "state"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            Files.delete(file(address, "intent"));
        } catch (IOException | RuntimeException failure) {
            // External transfers have already returned. Preserve the actual postimage if the disk allows.
            // A .review is evidence, never an alternative state file.
            try {
                create(file(address, "review"), encode(retired ? "BREAK_REVIEW" : "REVIEW", address, state));
            } catch (IOException | RuntimeException secondary) {
                failure.addSuppressed(secondary);
            }
            throw failure;
        }
    }

    void seal() throws IOException {
        create(seal(session), FORMAT + "\tCLOSED\t" + session);
    }

    /** On the supported Paper host this is the post-save exit, not just plugin disable.
     * Unknown wrappers, reloads, signals and early shutdown are deliberately unsealed. */
    static boolean postSaveExit(StackTraceElement[] trace) {
        boolean exit = false;
        for (StackTraceElement frame : trace) {
            if (frame.getClassName().equals("java.lang.System") && frame.getMethodName().equals("exit")) {
                exit = true;
            } else if (exit && frame.getClassName().equals("net.minecraft.server.dedicated.DedicatedServer")
                    && frame.getMethodName().equals("onServerExit")) {
                return true;
            }
        }
        return false;
    }

    record Unsealed(Checkpoint state, UUID epoch) {
        String token() {
            return digest((state.marker() + ":" + epoch).getBytes(StandardCharsets.UTF_8)).substring(0, 12);
        }
    }

    private void requireSettled(Address address) throws IOException {
        if (!Files.notExists(file(address, "intent")) || !Files.notExists(file(address, "next"))
                || !Files.notExists(file(address, "review"))) {
            throw new IOException("ambiguous transfer");
        }
    }

    Checkpoint load(Address address, String marker) throws IOException {
        requireSettled(address);
        Path file = file(address, "state");
        boolean blank = marker == null || marker.isEmpty();
        if (Files.notExists(file)) {
            if (!blank) throw new IOException("missing ledger");
            return null;
        }
        String[] parts = read(file).split("\n", 2);
        String[] header = parts[0].split("\t", -1);
        if (parts.length != 2 || header.length != 6 || !header[0].equals(FORMAT)
                || !header[3].equals(address.key())) throw new IOException("foreign ledger");
        UUID epoch = UUID.fromString(header[2]);
        if (!epoch.equals(session) && !read(seal(epoch)).equals(FORMAT + "\tCLOSED\t" + epoch)) {
            throw new IOException("unsealed session");
        }
        Checkpoint result = new Checkpoint(UUID.fromString(header[4]), Long.parseLong(header[5]), parts[1]);
        if (result.revision() <= 0) throw new IOException("ledger revision");
        if (blank && header[1].equals("RETIRED") && result.body().startsWith("END\t0\n")) return null;
        if (!header[1].equals("COMMIT") || !result.marker().equals(marker)) {
            throw new IOException("foreign instance or stale revision");
        }
        return result;
    }

    /**
     * Accepts exactly one fault: an intact, committed ledger of this very block whose session never sealed.
     * Anything ambiguous, damaged, foreign, retired or stale stays quarantined.
     */
    Unsealed inspect(Address address, String marker) throws IOException {
        requireSettled(address);
        if (marker == null || marker.isEmpty()) throw new IOException("missing marker");
        String[] parts = read(file(address, "state")).split("\n", 2);
        String[] header = parts[0].split("\t", -1);
        if (parts.length != 2 || header.length != 6 || !header[0].equals(FORMAT)
                || !header[1].equals("COMMIT") || !header[3].equals(address.key())) throw new IOException("foreign ledger");
        UUID epoch = UUID.fromString(header[2]);
        if (epoch.equals(session) || !Files.notExists(seal(epoch))) throw new IOException("not an unsealed session");
        Checkpoint state = new Checkpoint(UUID.fromString(header[4]), Long.parseLong(header[5]), parts[1]);
        if (state.revision() <= 0 || !state.marker().equals(marker)) {
            throw new IOException("foreign instance or stale revision");
        }
        return new Unsealed(state, epoch);
    }

    /**
     * Moves one reviewed ledger into the current session. Balance, revision and marker do not change.
     * The original bytes are kept outside the ledger directory first. A crash midway leaves .next,
     * which keeps the machine quarantined.
     */
    void release(Address address, String marker, String token) throws IOException {
        Unsealed reviewed = inspect(address, marker);
        if (!reviewed.token().equals(token)) throw new IOException("review is out of date");
        byte[] original = Files.readAllBytes(file(address, "state"));
        Path archive = dir.resolveSibling(dir.getFileName() + "-released");
        Files.createDirectories(archive);
        Path copy = archive.resolve(address.key() + "." + reviewed.epoch() + "." + reviewed.state().revision() + ".state");
        if (Files.notExists(copy)) {
            try (FileChannel out = FileChannel.open(copy, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(original);
                while (buffer.hasRemaining()) out.write(buffer);
                out.force(true);
            }
        }
        if (!java.util.Arrays.equals(original, Files.readAllBytes(copy))) throw new IOException("archive differs");
        if (!inspect(address, marker).equals(reviewed)) throw new IOException("ledger changed");
        Path next = file(address, "next");
        create(next, encode("COMMIT", address, reviewed.state()));
        Files.move(next, file(address, "state"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
