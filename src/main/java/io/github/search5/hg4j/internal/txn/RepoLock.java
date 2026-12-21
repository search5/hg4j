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
package io.github.search5.hg4j.internal.txn;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.FileIdentity;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * One repository lock file, compatible with the lock files of Mercurial.
 *
 * <p>The lock is a symbolic link whose target string is the owner, {@code <host>/<pid-namespace>:<pid>}. It is acquired by an
 * atomic create that fails if the link exists, and released by deleting the link. The same thread may acquire the same lock again
 * (re-entry, counted); a different thread of the same JVM is treated as a foreign owner even though the process id is equal.
 *
 * @apiNote Must be closed. Waiting is by polling every 20 ms; a lock whose owner process is gone (same host and pid namespace
 *     only) is broken automatically, and {@link #brokeStale()} tells the caller. Errors: {@code LOCKED} on timeout,
 *     {@code CANCELLED} on cancellation or interrupt, {@code IO} when the lock cannot be created.
 * @implNote A file system without symbolic links gets a regular file holding the owner text, created only when absent. A
 *     lock that this process released but could not delete (I/O failure, low memory) is remembered in {@code ORPHANED} and
 *     deleted by the next acquisition by exactly one thread. Locks are identified by the identity of the lock directory plus
 *     the file name, so two spellings of the same directory share one lock.
 */
public final class RepoLock implements AutoCloseable {
    private static final String SELF = computeSelfOwner();
    private static final String SELF_PREFIX = SELF.substring(0, SELF.lastIndexOf(':'));
    private static final ConcurrentMap<Object, Holder> HOLDERS = new ConcurrentHashMap<>();

    /** Locks that this process released without being able to delete the file (I/O failure, low memory); the next acquisition deletes it. */
    private static final java.util.Set<Object> ORPHANED = ConcurrentHashMap.newKeySet();

    /** The thread that holds a lock inside this JVM and the re-entry count. */
    private static final class Holder {
        final Thread thread;
        int count = 1;

        Holder(Thread thread) {
            this.thread = thread;
        }
    }

    private final Path file;
    private final boolean broke;
    private boolean closed;

    private RepoLock(Path file, boolean broke) {
        this.file = file;
        this.broke = broke;
    }

    /** A way to ask the platform for the local host name. */
    interface HostSource {
        String get() throws java.net.UnknownHostException;
    }

    /**
     * Returns the host name as {@code gethostname} would: the kernel file {@code proc}, else the JDK, else the environment
     * ({@code HOSTNAME}, {@code COMPUTERNAME}), else {@code localhost}.
     *
     * @implNote When the JDK knows the name but cannot resolve its address, the exception message starts with that name, which
     *     is then used. This keeps the owner string equal to what Mercurial writes on the same host.
     */
    static String hostName(Path proc, HostSource system, java.util.Map<String, String> env) {
        try {
            return Files.readString(proc, StandardCharsets.ISO_8859_1).strip();
        } catch (IOException e) {
            // an operating system without /proc (macOS, Windows)
        }
        try {
            return system.get();
        } catch (java.net.UnknownHostException e) {
            // the name was obtained but its address could not be resolved: the message starts with the name
            String message = e.getMessage();
            int colon = message == null ? -1 : message.indexOf(':');
            if (colon > 0) {
                return message.substring(0, colon);
            }
        }
        String h = env.get("HOSTNAME") != null ? env.get("HOSTNAME") : env.get("COMPUTERNAME");
        return h != null ? h : "localhost";
    }

    private static String computeSelfOwner() {
        String host = hostName(Path.of("/proc/sys/kernel/hostname"),
                () -> java.net.InetAddress.getLocalHost().getHostName(), System.getenv());
        long pid = ProcessHandle.current().pid();
        try {
            String ns = Files.readSymbolicLink(Path.of("/proc/self/ns/pid")).toString();
            int a = ns.indexOf('[');
            int b = ns.indexOf(']');
            if (a >= 0 && b > a) {
                return host + "/" + Long.toHexString(Long.parseLong(ns.substring(a + 1, b))) + ":" + pid;
            }
        } catch (IOException | NumberFormatException e) {
            // without a namespace id, use the form without it
        }
        return host + ":" + pid;
    }

    /**
     * Returns the owner string of this process: {@code <host>/<pid-namespace>:<pid>}, or {@code <host>:<pid>} when the namespace is unknown.
     *
     * @return the owner string
     */
    public static String selfOwner() {
        return SELF;
    }

    /**
     * Tells whether the lock named by an owner string is stale: only when {@code <host>/<namespace>} equals this process's and no
     * process with that pid exists.
     *
     * @param owner an owner string read from a lock file
     * @return {@code true} if the lock may be broken
     * @implNote The pid field is read with Python integer rules by {@link PyInt#parse}. Zero and negative values name process
     *     groups, and values above the 32-bit range make Mercurial 7.2 fail with an exception; in all those cases, and for an
     *     unreadable field, the lock is treated as held and is not broken. Mercurial breaks a lock whose owner is a negative
     *     number when no process group of that number exists (observed: {@code -5} is broken, {@code -1} is held);
     *     that is a side effect of how {@code kill} treats negative numbers, a real owner is never negative, and breaking a lock
     *     that cannot be proven dead could damage the store, so it is not followed.
     */
    public static boolean isStale(String owner) {
        int c = owner.lastIndexOf(':');
        if (c < 0 || !owner.substring(0, c).equals(SELF_PREFIX)) {
            return false;
        }
        // see the implementation note: only a positive pid within the 32-bit range can name a dead process
        java.math.BigInteger pid = PyInt.parse(owner.substring(c + 1));
        if (pid == null || pid.signum() <= 0 || pid.compareTo(java.math.BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
            return false;
        }
        return ProcessHandle.of(pid.longValueExact()).isEmpty();
    }

    /**
     * Returns the owner string of a lock file (a link target or the content of a regular file); empty when the file does not exist, and an empty string when it cannot be read.
     *
     * @param lockFile the lock file
     * @return the owner string, or empty when the file does not exist
     */
    public static Optional<String> ownerOf(Path lockFile) {
        try {
            if (Files.isSymbolicLink(lockFile)) {
                return Optional.of(Files.readSymbolicLink(lockFile).toString());
            }
            return Optional.of(new String(Files.readAllBytes(lockFile), StandardCharsets.ISO_8859_1));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            return Optional.of("");
        }
    }

    /**
     * Tries to create the lock as a symbolic link to {@code owner}.
     *
     * @return {@code true} if created, {@code false} if it already exists
     * @throws TxnException of kind {@code IO} on a permission error; any other I/O failure falls back to a regular file
     */
    private static boolean tryCreate(Path p, String owner) throws TxnException {
        try {
            Files.createSymbolicLink(p, Path.of(owner));
            return true;
        } catch (FileAlreadyExistsException e) {
            return false;
        } catch (AccessDeniedException e) {
            throw new TxnException(HgErrorKind.IO, "could not lock: Permission denied", null, e);
        } catch (IOException | UnsupportedOperationException e) {
            return tryCreateRegular(p, owner);
        }
    }

    /** Fallback for file systems without symbolic links (for example Windows without the privilege): creates a regular file holding the owner text, only if none exists. */
    private static boolean tryCreateRegular(Path p, String owner) throws TxnException {
        try {
            Files.write(p, owner.getBytes(StandardCharsets.ISO_8859_1), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return true;
        } catch (FileAlreadyExistsException e) {
            return false;
        } catch (IOException e) {
            throw new TxnException(HgErrorKind.IO, "could not lock: " + e.getClass().getSimpleName(), null, e);
        }
    }

    /**
     * Breaks a stale lock.
     *
     * <p>First the helper lock {@code <lock>.break} is taken, so two breakers cannot both succeed; then the lock is re-read and
     * deleted only if it still names the same stale owner; finally the helper is removed.
     *
     * @return {@code true} if the lock was deleted by this call
     * @implNote A helper lock held by a live owner makes the attempt give up. A stale helper is deleted and the attempt is
     *     repeated, at most three times.
     */
    private static boolean tryBreak(Path lockFile, String staleOwner) throws TxnException {
        Path brk = lockFile.resolveSibling(lockFile.getFileName() + ".break");
        for (int attempt = 0; attempt < 3; attempt++) {
            if (!tryCreate(brk, SELF)) {
                Optional<String> bo = ownerOf(brk);
                if (bo.isPresent() && !isStale(bo.get())) {
                    return false;
                }
                deleteQuietly(brk);
                continue;
            }
            try {
                Optional<String> now = ownerOf(lockFile);
                if (now.isPresent() && now.get().equals(staleOwner) && isStale(now.get())) {
                    Files.deleteIfExists(lockFile);
                    return true;
                }
                return false;
            } catch (IOException e) {
                throw new TxnException(HgErrorKind.IO, "could not break lock", null, e);
            } finally {
                if (ownerOf(brk).filter(SELF::equals).isPresent()) {
                    deleteQuietly(brk);
                }
            }
        }
        return false;
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            // a leftover is cleaned up by a later attempt as stale
        }
    }

    /**
     * Receives the notices about a long lock wait (the {@code ui.timeout.warn} setting). It is not told the owner, host or
     * process number.
     */
    public interface WaitObserver {
        /**
         * Called once when the wait has lasted the warn time without getting the lock.
         *
         * @param warnMillis the configured warn time in milliseconds
         */
        void waiting(long warnMillis);

        /**
         * Called when the lock is obtained after {@link #waiting} was called; never called otherwise.
         *
         * @param waitedMillis the total time waited in milliseconds
         */
        void acquired(long waitedMillis);
    }

    /** Key that identifies one lock: the identity of the lock directory and the lock name, so another spelling of the directory gives the same key; the path itself when the directory is missing. */
    private static Object holderKey(Path lockFile) {
        Path abs = lockFile.toAbsolutePath().normalize();
        Path dir = abs.getParent();
        if (dir == null) {
            return abs;
        }
        try {
            return java.util.List.of(FileIdentity.of(dir), String.valueOf(abs.getFileName()));
        } catch (IOException e) {
            return abs;
        }
    }

    /**
     * Acquires a lock, waiting up to {@code waitMillis}.
     *
     * @param lockFile the lock file
     * @param waitMillis the longest wait in milliseconds; negative waits without limit, zero does not wait
     * @return the held lock
     * @throws TxnException of kind {@code LOCKED} on timeout, {@code CANCELLED} when interrupted, {@code IO} on errors
     */
    public static RepoLock acquire(Path lockFile, long waitMillis) throws TxnException {
        return acquire(lockFile, waitMillis, -1, null);
    }

    /**
     * Same as above; when the wait lasts {@code warnMillis} (zero or more) the {@code observer} is told once, and told once more
     * if the lock is obtained afterwards. A negative {@code warnMillis} or a {@code null} observer disables the notices.
     *
     * @param lockFile the lock file
     * @param waitMillis the longest wait in milliseconds; negative waits without limit, zero does not wait
     * @param warnMillis the wait after which the observer is told, or negative for never
     * @param observer receives the notices, or {@code null}
     * @return the held lock
     * @throws TxnException as for {@link #acquire(Path, long)}
     */
    public static RepoLock acquire(Path lockFile, long waitMillis, long warnMillis, @Nullable WaitObserver observer) throws TxnException {
        return acquire(lockFile, waitMillis, warnMillis, observer, null);
    }

    /**
     * Same as above; when {@code cancelled} becomes true while waiting, the wait stops with {@code CANCELLED}.
     *
     * @param lockFile the lock file
     * @param waitMillis the longest wait in milliseconds; negative waits without limit, zero does not wait
     * @param warnMillis the wait after which the observer is told, or negative for never
     * @param observer receives the notices, or {@code null}
     * @param cancelled polled while waiting, or {@code null} for none
     * @return the held lock
     * @throws TxnException of kind {@code LOCKED} on timeout, {@code CANCELLED} on cancellation or interrupt, {@code IO} on errors
     * @implNote The flag is not looked at once the lock is obtained. The cancellation check comes before the warn notice, so a
     *     wait that is already cancelled gives no notice. A thread that already holds the lock re-enters without any check.
     *     Each round of the loop first tries to create the lock, then reads the owner; a lock that vanished in between is
     *     simply retried. A stale lock is broken before the deadline is looked at. The lock of this very process that was left
     *     behind by a failed release is deleted by whichever thread removes the key from {@code ORPHANED}. An interrupt
     *     restores the interrupt flag and ends with {@code CANCELLED}.
     */
    public static RepoLock acquire(Path lockFile, long waitMillis, long warnMillis, @Nullable WaitObserver observer,
            @Nullable BooleanSupplier cancelled) throws TxnException {
        Object key = holderKey(lockFile);
        Thread me = Thread.currentThread();
        Holder mine = HOLDERS.get(key);
        if (mine != null && mine.thread == me) {
            synchronized (mine) {
                mine.count++;
            }
            return new RepoLock(lockFile, false);
        }
        long deadline = waitMillis < 0 ? Long.MAX_VALUE : System.nanoTime() + waitMillis * 1_000_000L;
        boolean broke = false;
        String lastOwner = "";
        long started = System.nanoTime();
        boolean warned = false;
        while (true) {
            if (tryCreate(lockFile, SELF)) {
                HOLDERS.put(key, new Holder(me));
                if (warned && observer != null) {
                    observer.acquired((System.nanoTime() - started) / 1_000_000L);
                }
                return new RepoLock(lockFile, broke);
            }
            Optional<String> owner = ownerOf(lockFile);
            if (owner.isEmpty()) {
                continue; // released in the meantime
            }
            lastOwner = owner.get();
            // an own lock that could not be deleted earlier: only the thread that removes the key deletes it (nobody can create a new lock while it exists)
            if (lastOwner.equals(SELF) && ORPHANED.remove(key)) {
                deleteQuietly(lockFile);
                if (!Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                ORPHANED.add(key);
            }
            if (isStale(lastOwner) && tryBreak(lockFile, lastOwner)) {
                broke = true;
                continue;
            }
            if (cancelled != null && cancelled.getAsBoolean()) {
                throw new TxnException(HgErrorKind.CANCELLED, "cancelled while waiting for lock", lastOwner, null);
            }
            if (!warned && observer != null && warnMillis >= 0 && (System.nanoTime() - started) / 1_000_000L >= warnMillis) {
                warned = true;
                observer.waiting(warnMillis);
            }
            if (waitMillis >= 0 && System.nanoTime() - deadline >= 0) {
                Path nm = lockFile.getFileName();
                throw new TxnException(HgErrorKind.LOCKED, "timed out waiting for lock", lastOwner, nm == null ? null : nm.toString(), null);
            }
            try {
                Thread.sleep(waitMillis == 0 ? 0 : 20);
            } catch (InterruptedException e) {
                me.interrupt();
                throw new TxnException(HgErrorKind.CANCELLED, "interrupted while waiting for lock", lastOwner, e);
            }
        }
    }

    /**
     * Tells whether the current thread already holds this lock; the lock hooks are not run for a re-entry.
     *
     * @param lockFile the lock file
     * @return {@code true} if the current thread holds it
     */
    public static boolean heldByCurrentThread(Path lockFile) {
        Holder h = HOLDERS.get(holderKey(lockFile));
        return h != null && h.thread == Thread.currentThread();
    }

    /**
     * Tells whether acquiring this lock broke a stale lock; used to decide whether an interrupted rollback must be looked for.
     *
     * @return {@code true} if a stale lock was broken
     */
    public boolean brokeStale() {
        return broke;
    }

    /**
     * Releases one level of the lock; the file is deleted when the outermost level is released, and only if it still names this
     * process. Closing twice has no effect.
     *
     * @implNote A lock owned by someone else is left alone. A lock whose owner could not be read, or that could not be
     *     deleted, is recorded in {@code ORPHANED} so that the next acquisition checks and removes it.
     */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        Object key = holderKey(file);
        Holder h = HOLDERS.get(key);
        if (h != null) {
            synchronized (h) {
                if (--h.count > 0) {
                    return;
                }
            }
            HOLDERS.remove(key, h);
        }
        boolean released = false;
        try {
            // delete only our own lock
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                released = true;
                return;
            }
            @Nullable String o = ownerOf(file).orElse(null);
            if (SELF.equals(o)) {
                deleteQuietly(file);
                released = !Files.exists(file, LinkOption.NOFOLLOW_LINKS);
            } else {
                // leave a foreign lock; an unreadable one (empty text) may be ours, so the next acquisition looks again
                released = o == null || !o.isEmpty();
            }
        } finally {
            if (!released) {
                ORPHANED.add(key);
            }
        }
    }
}
