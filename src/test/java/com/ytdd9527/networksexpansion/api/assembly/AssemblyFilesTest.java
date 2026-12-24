package com.ytdd9527.networksexpansion.api.assembly;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AssemblyFilesTest {
    @Test
    void aDisableOrEarlyProcessExitCannotSealTheSession() {
        var saving = new StackTraceElement("net.minecraft.server.MinecraftServer", "stopServer", null, -1);
        var exit = new StackTraceElement("java.lang.System", "exit", null, -1);
        var saved = new StackTraceElement("net.minecraft.server.dedicated.DedicatedServer", "onServerExit", null, -1);
        assertFalse(AssemblyFiles.postSaveExit(new StackTraceElement[0]));
        assertFalse(AssemblyFiles.postSaveExit(new StackTraceElement[] { saving }));
        assertFalse(AssemblyFiles.postSaveExit(new StackTraceElement[] { exit, saving }));
        assertFalse(AssemblyFiles.postSaveExit(new StackTraceElement[] { saved, exit }));
        assertTrue(AssemblyFiles.postSaveExit(new StackTraceElement[] { exit, saved, saving }));
    }

    @TempDir Path dir;

    @Test
    void interruptedTransferPreservesEvidenceButCanNeverActAsAReceipt() throws IOException {
        AssemblyFiles f = start();
        f.prepare(address, first);
        f.interrupted(address, first);
        var review = dir.resolve(address.key() + ".review");
        byte[] bytes = Files.readAllBytes(review);
        assertTrue(Files.readString(review).contains("\tINTERRUPTED\t"));
        assertThrows(IOException.class, () -> f.interrupted(address, next));
        assertArrayEquals(bytes, Files.readAllBytes(review));
        assertTrue(Files.isRegularFile(dir.resolve(address.key() + ".intent")));
        assertFalse(Files.exists(dir.resolve(address.key() + ".state")));
        f.seal();
        assertThrows(IOException.class, () -> start().load(address, first.marker()));
        Files.delete(dir.resolve(address.key() + ".intent"));
        assertThrows(IOException.class, () -> start().load(address, null));
    }
    final AssemblyFiles.Address address = new AssemblyFiles.Address(UUID.randomUUID(), -31, -16, 8000);
    final AssemblyFiles.Checkpoint first = new AssemblyFiles.Checkpoint(UUID.randomUUID(), 1, "END\t0\n");
    final AssemblyFiles.Checkpoint next = new AssemblyFiles.Checkpoint(first.id(), 2, "END\t0\nBREAK\n");

    AssemblyFiles start() {
        return new AssemblyFiles(dir, UUID.randomUUID());
    }

    @Test
    void priorInstanceIsRequiredEvenWhenTheSlotIsEmpty() throws IOException {
        AssemblyFiles f = start();
        assertNull(f.load(address, null));
        assertThrows(IOException.class, () -> f.load(address, first.marker()));
        f.prepare(address, first);
        f.commit(address, first, false);
        assertEquals(first, f.load(address, first.marker()));
        assertThrows(IOException.class, () -> f.load(address, null));
        assertThrows(IOException.class, () -> f.load(address, next.marker()));
        assertThrows(IOException.class, () -> f.load(address, new AssemblyFiles.Checkpoint(UUID.randomUUID(), 1, first.body()).marker()));
        assertThrows(IOException.class, () -> f.load(address, new AssemblyFiles.Checkpoint(first.id(), 1, "altered").marker()));
    }

    @Test
    void noAutomaticReplayBeforeSealOrWhileAnyIntentExists() throws IOException {
        AssemblyFiles f = start();
        f.prepare(address, first);
        f.commit(address, first, false);
        AssemblyFiles reopened = start();
        assertThrows(IOException.class, () -> reopened.load(address, first.marker()));
        f.seal();
        assertEquals(first, reopened.load(address, first.marker()));
        reopened.prepare(address, next);
        assertThrows(IOException.class, () -> reopened.load(address, first.marker()));
        assertThrows(IOException.class, () -> reopened.prepare(address, next));
        reopened.abortBeforeMutation(address, next);
        assertEquals(first, reopened.load(address, first.marker()));
    }

    @Test
    void retiredMarkerForbidsResurrectionButAllowsNewMachine() throws IOException {
        AssemblyFiles f = start();
        f.prepare(address, first);
        f.commit(address, first, true);
        assertNull(f.load(address, null));
        assertThrows(IOException.class, () -> f.load(address, first.marker()));
        assertThrows(IOException.class, () -> start().load(address, null));
        f.seal();
        assertNull(start().load(address, null));
    }

    @Test
    void crashAfterStateRenameAndBeforeIntentDeletionBlocksBothRevisions() throws IOException {
        AssemblyFiles f = start();
        f.prepare(address, first);
        f.commit(address, first, false);
        f.prepare(address, next);
        Path intent = dir.resolve(address.key() + ".intent");
        byte[] inFlight = Files.readAllBytes(intent);
        f.commit(address, next, false);
        Files.write(intent, inFlight);
        f.seal();
        assertThrows(IOException.class, () -> start().load(address, first.marker()));
        assertThrows(IOException.class, () -> start().load(address, next.marker()));
        assertArrayEquals(inFlight, Files.readAllBytes(intent));
    }

    @Test
    void unrecognizedCorruptionIsNeverSilentlyReplaced() throws IOException {
        AssemblyFiles f = start();
        f.prepare(address, first);
        f.commit(address, first, false);
        Path state = dir.resolve(address.key() + ".state");
        byte[] data = Files.readAllBytes(state);
        data[data.length - 4] ^= 8;
        Files.write(state, data);
        assertThrows(IOException.class, () -> f.load(address, first.marker()));
        assertArrayEquals(data, Files.readAllBytes(state));
        Files.writeString(state, "A55.9");
        assertThrows(IOException.class, () -> f.load(address, null));
        assertEquals("A55.9", Files.readString(state));
    }

    @Test
    void replacedPredecessorIsNotOverwrittenOnNextRound() throws IOException {
        AssemblyFiles f = start();
        assertThrows(IOException.class, () -> f.prepareChecked(address, next, null));
        f.prepareChecked(address, first, null);
        f.commit(address, first, false);
        assertThrows(IOException.class, () -> f.prepareChecked(address, next, next.marker()));
        var foreign = new AssemblyFiles.Checkpoint(UUID.randomUUID(), 2, next.body());
        assertThrows(IOException.class, () -> f.prepareChecked(address, foreign, first.marker()));
        Path state = dir.resolve(address.key() + ".state");
        Files.writeString(state, "not this transaction");
        assertThrows(IOException.class, () -> f.prepareChecked(address, next, first.marker()));
        assertFalse(Files.exists(dir.resolve(address.key() + ".intent")));
        assertEquals("not this transaction", Files.readString(state));
    }

    @Test
    void wrongRevisionOrWriterCannotClearPending() throws IOException {
        AssemblyFiles f = start();
        f.prepare(address, first);
        Path intent = dir.resolve(address.key() + ".intent");
        byte[] original = Files.readAllBytes(intent);
        assertThrows(IOException.class, () -> f.abortBeforeMutation(address, next));
        assertThrows(IOException.class, () -> start().abortBeforeMutation(address, first));
        assertThrows(IOException.class, () -> f.commit(address, next, false));
        assertArrayEquals(original, Files.readAllBytes(intent));
        assertFalse(Files.exists(dir.resolve(address.key() + ".state")));
        assertTrue(Files.exists(dir.resolve(address.key() + ".review")));
        assertThrows(IOException.class, () -> f.load(address, null));
    }

    @Test
    void collisionPreservesBothSidesAndForbidsReissueEvenAfterManualIntentRemoval() throws IOException {
        AssemblyFiles f = start();
        f.prepare(address, first);
        f.commit(address, first, false);
        f.prepare(address, next);
        Path stale = dir.resolve(address.key() + ".next");
        Files.writeString(stale, "never silently replace");
        assertThrows(IOException.class, () -> f.commit(address, next, false));
        assertEquals("never silently replace", Files.readString(stale));
        assertTrue(Files.readString(dir.resolve(address.key() + ".review")).endsWith(next.body()));
        Files.delete(stale);
        Files.delete(dir.resolve(address.key() + ".intent"));
        assertThrows(IOException.class, () -> f.load(address, first.marker()));
    }

    @Test
    void foreignWorldOrOversizeFailsBeforeMutation() throws IOException {
        AssemblyFiles f = start();
        var oversized = new AssemblyFiles.Checkpoint(first.id(), 1, "X".repeat(AssemblyFiles.MAX_BYTES));
        assertThrows(IOException.class, () -> f.prepare(address, oversized));
        assertNull(f.load(address, null));
        f.prepare(address, first);
        f.commit(address, first, false);
        var other = new AssemblyFiles.Address(UUID.randomUUID(), address.x(), address.y(), address.z());
        Files.copy(dir.resolve(address.key() + ".state"), dir.resolve(other.key() + ".state"));
        assertThrows(IOException.class, () -> f.load(other, first.marker()));
    }

    private Path stateFile() {
        return dir.resolve(address.key() + ".state");
    }

    private AssemblyFiles unsealed() throws IOException {
        AssemblyFiles old = start();
        old.prepare(address, first);
        old.commit(address, first, false);
        return old;
    }

    @Test
    void reviewAdoptsOnlyTheExactUnsealedLedgerAndKeepsTheOriginal() throws IOException {
        dir = dir.resolve("assembly-v1");
        unsealed();
        byte[] original = Files.readAllBytes(stateFile());
        AssemblyFiles now = start();
        assertThrows(IOException.class, () -> now.load(address, first.marker()));
        var review = now.inspect(address, first.marker());
        assertEquals(first, review.state());
        assertArrayEquals(original, Files.readAllBytes(stateFile()));
        assertThrows(IOException.class, () -> now.release(address, first.marker(), "000000000000"));
        assertArrayEquals(original, Files.readAllBytes(stateFile()));
        now.release(address, first.marker(), review.token());
        assertEquals(first, now.load(address, first.marker()));
        try (var kept = Files.list(dir.resolveSibling("assembly-v1-released"))) {
            Path[] files = kept.toArray(Path[]::new);
            assertEquals(1, files.length);
            assertArrayEquals(original, Files.readAllBytes(files[0]));
        }
        assertThrows(IOException.class, () -> now.release(address, first.marker(), review.token()));
        now.prepareChecked(address, next, first.marker());
        now.commit(address, next, false);
        assertThrows(IOException.class, () -> start().load(address, next.marker()));
        now.seal();
        assertEquals(next, start().load(address, next.marker()));
    }

    @Test
    void reviewRefusesEveryOtherFault() throws IOException {
        dir = dir.resolve("assembly-v1");
        AssemblyFiles old = unsealed();
        AssemblyFiles now = start();
        assertThrows(IOException.class, () -> old.inspect(address, first.marker()));
        assertThrows(IOException.class, () -> now.inspect(address, null));
        assertThrows(IOException.class, () -> now.inspect(address, next.marker()));
        for (String suffix : new String[] {"intent", "next", "review"}) {
            Path fence = dir.resolve(address.key() + "." + suffix);
            Files.writeString(fence, "unresolved");
            assertThrows(IOException.class, () -> now.inspect(address, first.marker()));
            assertEquals("unresolved", Files.readString(fence));
            Files.delete(fence);
        }
        byte[] good = Files.readAllBytes(stateFile());
        byte[] bad = good.clone();
        bad[bad.length - 2] ^= 1;
        Files.write(stateFile(), bad);
        assertThrows(IOException.class, () -> now.inspect(address, first.marker()));
        Files.delete(stateFile());
        assertThrows(IOException.class, () -> now.inspect(address, first.marker()));
        Files.write(stateFile(), good);
        assertNotNull(now.inspect(address, first.marker()));
        old.seal();
        assertThrows(IOException.class, () -> now.inspect(address, first.marker()));
    }

    @Test
    void reviewRefusesRetiredLedgerAndConflictingArchive() throws IOException {
        dir = dir.resolve("assembly-v1");
        unsealed();
        AssemblyFiles now = start();
        var review = now.inspect(address, first.marker());
        Path archive = dir.resolveSibling("assembly-v1-released");
        Files.createDirectories(archive);
        Path copy = archive.resolve(address.key() + "." + review.epoch() + ".1.state");
        Files.writeString(copy, "someone else");
        byte[] before = Files.readAllBytes(stateFile());
        assertThrows(IOException.class, () -> now.release(address, first.marker(), review.token()));
        assertArrayEquals(before, Files.readAllBytes(stateFile()));
        assertEquals("someone else", Files.readString(copy));
        Files.delete(stateFile());
        AssemblyFiles other = start();
        other.prepare(address, first);
        other.commit(address, first, true);
        assertThrows(IOException.class, () -> now.inspect(address, first.marker()));
    }
}
