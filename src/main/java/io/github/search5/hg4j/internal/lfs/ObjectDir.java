/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.internal.lfs;

import org.jspecify.annotations.Nullable;
import java.util.List;
import java.util.ArrayList;
import io.github.search5.hg4j.internal.txn.CreateModes;
import io.github.search5.hg4j.internal.txn.Recovery;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One folder holding content-addressed objects (SHA-256 for LFS, SHA-1 for largefiles). An object is named by the hash of its
 * content and stored as is (no compression, no header).
 *
 * <p>A put streams the body into a temporary file inside the object folder, checks length and hash, and only then moves the
 * file into place. On failure the temporary file is removed and no file with an object name is created or changed. An existing
 * object is never modified in place, so other repositories that share it through hard links are not affected. Temporary names
 * do not have the shape of an object name, so no read treats one as an object.
 *
 * @apiNote A name is turned into a path only after its form has been validated; a malformed name raises
 *     {@link IllegalArgumentException}. Heap use per object does not depend on the object size (64 KiB buffer). Temporary files
 *     need disk space for one object while it is being written.
 * @implNote Subclasses define the name form, the digest algorithm and the file location of a name. Temporary files of dead
 *     processes are swept the first time this JVM writes into a folder, then at most every ten minutes, and by recovery; a
 *     live writer is protected because {@code Recovery.newScratch} keeps an OS file lock on a marker file ({@code *.live}) in
 *     the folder for as long as this JVM has temporary files there, and a sweep ({@code Recovery.removeAbandonedTemps}) deletes
 *     the files of a marker only after it obtains that lock; within this JVM the marker is also skipped.
 */
public abstract class ObjectDir {
    /**
     * Result of putting one object.
     *
     * @param created {@code false} if an existing name was replaced
     * @param length number of bytes written
     */
    public record PutResult(boolean created, long length) {}

    /**
     * Result of storing new content whose name is known only after reading it.
     *
     * @param name hash name of the content
     * @param size number of bytes
     * @param containsNul whether the content has a NUL byte; decides the {@code x-is-binary} entry of an LFS pointer
     * @param created {@code false} if a valid object of that name already existed or nothing was written
     */
    public record Stored(String name, long size, boolean containsNul, boolean created) {}

    /** How an object of another folder was taken over. */
    public enum Adopted {
        /** Hard-linked to the source file. */
        LINKED,
        /** Copied, because linking was not possible. */
        COPIED,
        /** A valid object of that name was already here; nothing was done. */
        ALREADY_PRESENT
    }

    private static final int BUFFER = 64 << 10;
    /** Minimum interval before the same folder is swept for abandoned temporary files again. */
    private static final long SWEEP_INTERVAL_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(10);

    private static final ConcurrentHashMap<Path, Long> SWEPT = new ConcurrentHashMap<>();

    private final Path root;

    /** Store folder whose permissions new files and folders follow; {@code null} means the umask decides. */
    private final @Nullable Path modeSource;

    ObjectDir(Path root) {
        this(root, null);
    }

    ObjectDir(Path root, @Nullable Path modeSource) {
        this.root = root;
        this.modeSource = modeSource;
    }

    /** Creates missing folders; for an object folder of the store, the newly created ones take their permissions from the store folder. */
    private void makeFolders(Path dir) throws IOException {
        List<Path> missing = new ArrayList<>();
        for (Path p = dir; modeSource != null && p != null && !p.equals(modeSource) && !Files.exists(p); p = p.getParent()) {
            missing.add(p);
        }
        Files.createDirectories(dir);
        CreateModes modes = modeSource == null || missing.isEmpty() ? null : CreateModes.of(modeSource);
        if (modes != null) {
            for (int i = missing.size() - 1; i >= 0; i--) {
                modes.applyDir(missing.get(i));
            }
        }
    }

    private void shareMode(Path file) {
        CreateModes modes = modeSource == null ? null : CreateModes.of(modeSource);
        if (modes != null) {
            modes.applyFile(file);
        }
    }

    /**
     * Creates a new temporary file name directly under the object folder. While it is written, this JVM holds the folder's
     * marker lock, so a sweep by another process does not delete it. Files left by dead processes are removed on the first
     * write of this JVM into the folder, then at an interval, and by {@code recover}.
     */
    private Path newTemp() throws IOException {
        makeFolders(root);
        long now = System.nanoTime();
        Long last = SWEPT.get(root);
        if (last == null || now - last >= SWEEP_INTERVAL_NANOS) {
            SWEPT.put(root, now);
            Recovery.removeAbandonedTemps(root, Recovery.OBJECT_TEMP_PREFIX);
        }
        return Recovery.newScratch(root, Recovery.OBJECT_TEMP_PREFIX, "obj");
    }

    /** Tells whether the name (hash text) has the right form. */
    abstract boolean validName(String name);

    /** Returns the hash algorithm, as a {@link MessageDigest} name. */
    abstract String algorithm();

    /** Returns the file location of a name; callers pass only validated names. */
    abstract Path locate(String name);

    /**
     * Returns the folder.
     *
     * @return the root folder of the objects
     */
    public Path root() {
        return root;
    }

    /**
     * Returns the location of an object file; the file need not exist.
     *
     * @param name object name
     * @return the path
     * @throws IllegalArgumentException if the name has the wrong form
     */
    public Path path(String name) {
        if (!validName(name)) {
            throw new IllegalArgumentException("malformed object name");
        }
        return locate(name);
    }

    /**
     * Checks an object file by streaming it through the hash, without loading it into the heap.
     *
     * @param name object name
     * @return {@code ABSENT} if there is no file, {@code CORRUPT} if it is not a regular file or its hash differs, otherwise
     *     {@code OK}
     * @throws IOException if reading fails
     */
    public ObjectState check(String name) throws IOException {
        Path file = path(name);
        if (!Files.exists(file)) {
            return ObjectState.ABSENT;
        }
        if (!Files.isRegularFile(file)) {
            return ObjectState.CORRUPT;
        }
        MessageDigest md = digest();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[BUFFER];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        } catch (NoSuchFileException e) {
            return ObjectState.ABSENT;
        }
        return HexFormat.of().formatHex(md.digest()).equals(name) ? ObjectState.OK : ObjectState.CORRUPT;
    }

    /**
     * Returns the length of an object file without reading it.
     *
     * @param name object name
     * @return the size in bytes, or -1 if there is no regular file
     * @throws IOException if the size cannot be read
     */
    public long length(String name) throws IOException {
        Path file = path(name);
        return Files.isRegularFile(file) ? Files.size(file) : -1;
    }

    /**
     * Streams a body into a temporary file, checks length and hash, and moves it into place.
     *
     * @param name expected object name (the hash of the body)
     * @param body object content
     * @param expectedLength declared body length, or -1 if unknown; if not negative, exactly that many bytes are read and a
     *     shorter body is rejected
     * @param maxBytes optional size limit, or -1 for none; a declared length above it is rejected without reading the body, and
     *     reading stops as soon as the amount read exceeds it
     * @return how the object was placed
     * @throws ObjectStoreException if the content differs from the name or length, or exceeds the limit; nothing is placed and an
     *     existing object stays unchanged
     * @throws IOException if writing fails
     * @apiNote A folder created for this object (the two-digit prefix) is removed again if it is still empty when the call ends.
     */
    public PutResult put(String name, InputStream body, long expectedLength, long maxBytes) throws IOException {
        Path dest = path(name);
        if (maxBytes >= 0 && expectedLength > maxBytes) {
            throw new ObjectStoreException(ObjectStoreException.Reason.TOO_LARGE, "object exceeds the size limit");
        }
        boolean hadFolder = hasFolder(dest);
        Path tmp = newTemp();
        try {
            long written = writeVerified(body, tmp, expectedLength, maxBytes, name);
            return new PutResult(place(tmp, dest), written);
        } finally {
            Recovery.discardScratch(tmp);
            if (!hadFolder) {
                dropEmptyFolder(dest);
            }
        }
    }

    /**
     * Stores new content whose name is not known yet (the LFS revision a commit creates, the new content of a large file). The
     * content is read once into a temporary file in the folder while length, hash and presence of NUL are counted, and is then
     * placed under its hash name.
     *
     * @param content the content; read once
     * @param maxBytes optional size limit, or -1 for none
     * @return name, size, NUL flag, and whether a new object was created
     * @throws ObjectStoreException if the content exceeds the limit
     * @throws IOException if reading or writing fails
     * @apiNote A valid object of that name that already exists is left as it is (never modified in place) and the temporary file
     *     is removed. On failure nothing is placed.
     */
    public Stored store(InputStream content, long maxBytes) throws IOException {
        Path tmp = newTemp();
        try {
            MessageDigest md = digest();
            long total = 0;
            boolean nul = false;
            try (OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                byte[] buf = new byte[BUFFER];
                int n;
                while ((n = content.read(buf)) >= 0) {
                    total += n;
                    if (maxBytes >= 0 && total > maxBytes) {
                        throw new ObjectStoreException(ObjectStoreException.Reason.TOO_LARGE, "object exceeds the size limit");
                    }
                    for (int i = 0; i < n && !nul; i++) {
                        nul = buf[i] == 0;
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            shareMode(tmp);
            String name = HexFormat.of().formatHex(md.digest());
            Path dest = locate(name);
            if (Files.exists(dest) && check(name) == ObjectState.OK) {
                return new Stored(name, total, nul, false);
            }
            return new Stored(name, total, nul, place(tmp, dest));
        } finally {
            Recovery.discardScratch(tmp);
        }
    }

    /**
     * Computes name, length and NUL presence of new content without writing anything (for dry runs and previews: no object,
     * temporary file or cache entry is written).
     *
     * @param content the content; read once
     * @return the measurement, with {@code created} always {@code false}
     * @throws IOException if reading fails
     */
    public Stored measure(InputStream content) throws IOException {
        MessageDigest md = digest();
        long total = 0;
        boolean nul = false;
        byte[] buf = new byte[BUFFER];
        int n;
        while ((n = content.read(buf)) >= 0) {
            total += n;
            for (int i = 0; i < n && !nul; i++) {
                nul = buf[i] == 0;
            }
            md.update(buf, 0, n);
        }
        return new Stored(HexFormat.of().formatHex(md.digest()), total, nul, false);
    }

    /**
     * Takes over an object file of another folder (another repository or the cache). The source is verified by streaming it,
     * then hard-linked, or copied if linking is not possible; a copy is also written to a temporary file and renamed.
     *
     * @param source source object file
     * @param name object name
     * @param expectedLength size recorded in the pointer, or -1 if unknown
     * @return how the object was taken over
     * @throws NoSuchFileException if the source file does not exist
     * @throws ObjectStoreException if the source differs from the name or length; nothing is placed
     * @throws IOException if linking, copying or moving fails
     * @apiNote Nothing is done when a valid object of that name is already present; an existing wrong one is replaced.
     * @implNote The final move is retried (up to eight times) when it fails with a missing file while the temporary file still
     *     exists, which happens when a concurrent put removes the empty prefix folder between creation and move.
     */
    public Adopted adopt(Path source, String name, long expectedLength) throws IOException {
        Path dest = path(name);
        if (check(name) == ObjectState.OK) {
            return Adopted.ALREADY_PRESENT;
        }
        Path real = source.toRealPath();
        verify(real, name, expectedLength);
        boolean hadFolder = hasFolder(dest);
        Path tmp = newTemp();
        try {
            Adopted how;
            try {
                Files.createLink(tmp, real);
                how = Adopted.LINKED;
            } catch (IOException | UnsupportedOperationException | SecurityException e) {
                try (InputStream in = Files.newInputStream(real)) {
                    writeVerified(in, tmp, expectedLength, -1, name);
                }
                how = Adopted.COPIED;
            }
            for (int attempt = 0;; attempt++) {
                makeFolders(dest.getParent());
                try {
                    move(tmp, dest);
                    return how;
                } catch (NoSuchFileException e) {
                    if (!Files.exists(tmp) || attempt >= RETRIES) { // raced with removal of an empty folder
                        throw e;
                    }
                }
            }
        } finally {
            Recovery.discardScratch(tmp);
            if (!hadFolder) {
                dropEmptyFolder(dest);
            }
        }
    }

    private void verify(Path file, String name, long expectedLength) throws IOException {
        MessageDigest md = digest();
        long n = 0;
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[BUFFER];
            int r;
            while ((r = in.read(buf)) > 0) {
                md.update(buf, 0, r);
                n += r;
            }
        }
        if (expectedLength >= 0 && n != expectedLength || !HexFormat.of().formatHex(md.digest()).equals(name)) {
            throw new ObjectStoreException(ObjectStoreException.Reason.MISMATCH, "object content does not match its name");
        }
    }

    private long writeVerified(InputStream body, Path tmp, long expectedLength, long maxBytes, String name)
            throws IOException {
        MessageDigest md = digest();
        long total = 0;
        try (OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            byte[] buf = new byte[BUFFER];
            while (expectedLength < 0 || total < expectedLength) {
                int want = expectedLength < 0 ? buf.length : (int) Math.min(buf.length, expectedLength - total);
                int n = body.read(buf, 0, want);
                if (n < 0) {
                    break;
                }
                total += n;
                if (maxBytes >= 0 && total > maxBytes) {
                    throw new ObjectStoreException(ObjectStoreException.Reason.TOO_LARGE, "object exceeds the size limit");
                }
                md.update(buf, 0, n);
                out.write(buf, 0, n);
            }
        }
        if (expectedLength >= 0 && total != expectedLength) {
            throw new ObjectStoreException(ObjectStoreException.Reason.TRUNCATED, "the body is shorter than its declared length");
        }
        if (!HexFormat.of().formatHex(md.digest()).equals(name)) {
            throw new ObjectStoreException(ObjectStoreException.Reason.MISMATCH, "object content does not match its name");
        }
        shareMode(tmp);
        return total;
    }


    private static final int RETRIES = 8;

    /**
     * Places the temporary file under the object name.
     *
     * @return {@code true} if a new object was created, {@code false} if an existing one (even a corrupt one) was replaced
     * @implNote When the name is free, the file is placed with a hard link so that exactly one of several concurrent requests
     *     reports a creation; a plain rename would silently overwrite and make every request look like the creator. An
     *     existing name is replaced by an atomic rename. On file systems without hard links it falls back to check-then-rename.
     *     The whole step is retried a few times when a folder disappears underneath it.
     */
    private boolean place(Path tmp, Path dest) throws IOException {
        for (int attempt = 0;; attempt++) {
            try {
                makeFolders(dest.getParent());
                if (!Files.exists(dest)) {
                    try {
                        Files.createLink(dest, tmp);
                        return true;
                    } catch (FileAlreadyExistsException e) {
                        if (!Files.exists(dest)) {
                            // a dangling link (for example one pointing at itself) is not an object, so this placement counts as new
                            move(tmp, dest);
                            return true;
                        }
                        // another request placed it meanwhile: replace it below
                    } catch (UnsupportedOperationException | SecurityException e) {
                        boolean existed = Files.exists(dest);
                        move(tmp, dest);
                        return !existed;
                    } catch (NoSuchFileException e) {
                        throw e;
                    } catch (IOException e) {
                        boolean existed = Files.exists(dest);
                        move(tmp, dest);
                        return !existed;
                    }
                }
                move(tmp, dest);
                return false;
            } catch (NoSuchFileException e) {
                if (!Files.exists(tmp) || attempt >= RETRIES) {
                    throw e;
                }
            }
        }
    }

    private static boolean hasFolder(Path dest) {
        Path parent = dest.getParent();
        return parent != null && Files.exists(parent, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    /** Removes the two-digit prefix folder that did not exist when the request started, if it is empty after the request (success or failure). A non-empty folder is left alone. */
    private void dropEmptyFolder(Path dest) {
        Path parent = dest.getParent();
        if (parent == null || parent.equals(root)) {
            return;
        }
        try {
            Files.delete(parent);
        } catch (IOException | RuntimeException e) {
            // not empty, or already gone
        }
    }

    private static void move(Path tmp, Path dest) throws IOException {
        try {
            Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private MessageDigest digest() {
        try {
            return MessageDigest.getInstance(algorithm());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
