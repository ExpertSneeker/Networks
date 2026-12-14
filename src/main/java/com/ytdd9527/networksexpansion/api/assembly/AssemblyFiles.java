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

    Checkpoint load(Address address, String marker) throws IOException {
        if (!Files.notExists(file(address, "intent")) || !Files.notExists(file(address, "next"))
                || !Files.notExists(file(address, "review"))) {
            throw new IOException("ambiguous transfer");
        }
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
}
