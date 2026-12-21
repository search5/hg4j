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
package io.github.search5.hg4j.internal.hooks;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Runs one shell hook.
 *
 * <p>The command is {@code /bin/sh -c <value>} ({@code cmd.exe} on Windows). The working directory is the real path of the
 * repository root, and the environment is that of the server process plus the {@code HG_*} variables. Standard input is at end of file
 * at once; standard output and standard error are merged into one stream and forwarded in the order written.
 *
 * @apiNote Cancellation, deadline, and thread interrupts end the hook and its child processes. The output is forwarded
 *     while it is produced and is never collected on the heap; if the receiver is gone, the output is still drained so that
 *     the hook runs to the end.
 * @implNote Output is read by a daemon thread {@code hg4j-hook-output} that hands 16 KiB chunks over a queue of four entries,
 *     so a slow receiver slows the hook (back pressure). The cancellation flag is polled every 50 ms. Descendant processes
 *     are recorded every 100 ms while the shell lives, because they cannot be found once the shell has ended. When a hook is
 *     killed, descendants get {@code destroy}, and after 500 ms {@code destroyForcibly}. As a backstop, every process whose
 *     environment carries the hook's random {@code HG4J_HOOK_ID} mark is killed too (found through {@code /proc}; skipped
 *     where {@code /proc} does not exist; a process started with a cleared environment cannot be found). A hook started inside
 *     a hook appends its mark to the outer one. {@code HG} is set to the configured executable, otherwise the first absolute,
 *     existing, executable {@code hg} on {@code PATH}, otherwise it is not set; empty and relative {@code PATH} entries are
 *     skipped because they could point into the repository the hook runs in. On Windows, {@code cmd.exe} runs with
 *     {@code /d /s /c} and the value in one pair of outer quotes (taken from {@code ComSpec} or {@code SystemRoot} when
 *     absolute), standard input is closed after start, and {@code NoDefaultCurrentDirectoryInExePath=1} keeps the interpreter
 *     from preferring executables of the repository root over {@code PATH}.
 */
final class ShellHooks {
    private static final int BUFFER = 16 * 1024;

    private ShellHooks() {}

    /** The hook could not be started (an environment value exceeds the operating system limit, a value contains NUL, or the shell failed to start). The text carries no internal details. */
    static final class StartFailure extends Exception {
        private static final long serialVersionUID = 1L;

        StartFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Interval at which cancellation is checked, in milliseconds. */
    private static final long TICK = 50;
    /** Interval at which the list of child processes is refreshed, in milliseconds. */
    private static final long SCAN = 100;
    /** Time in milliseconds that a hook that cannot reject (post-processing, post, query) is given after cancellation was seen. */
    static final long GRACE = 5000;
    /** Minimum run time in milliseconds that such a hook is given even if it starts after the grace period ended. */
    static final long MINIMUM = 1000;
    /** Time in milliseconds from the termination request to a forced kill. */
    private static final long KILL_AFTER = 500;
    private static final byte[] END = new byte[0];
    /** Mark by which processes born in this run are recognized even after they lost their parent. */
    private static final String MARK = "HG4J_HOOK_ID";
    private static final boolean WINDOWS = File.separatorChar == '\\';

    /** The hook was ended because of cancellation. */
    static final class Stopped extends Exception {
        private static final long serialVersionUID = 1L;
    }

    /**
     * Cancellation and deadline of one request. It remembers when cancellation was first seen, so that the grace period for
     * non-rejecting hooks is counted once per request. Used only from the thread that runs the hooks (a thread interrupt
     * counts as cancellation too).
     */
    static final class Cancel {
        private final @Nullable BooleanSupplier requested;
        private long seenAt;
        private boolean seen;

        Cancel(@Nullable BooleanSupplier requested) {
            this.requested = requested;
        }

        boolean tripped() {
            if (!seen && (Thread.currentThread().isInterrupted() || requested != null && requested.getAsBoolean())) {
                seen = true;
                seenAt = System.nanoTime();
            }
            return seen;
        }

        /** Tells whether the hook must end now. */
        boolean kills(boolean immediate, long startedAt) {
            if (!tripped()) {
                return false;
            }
            long now = System.nanoTime();
            return immediate || now - seenAt >= GRACE * 1_000_000 && now - startedAt >= MINIMUM * 1_000_000;
        }
    }

    /**
     * Runs the hook and waits for it.
     *
     * @param hook the hook
     * @param hgEnv {@code HG_*} variables of the operation
     * @param rt environment of the runtime
     * @param out receiver of the hook output
     * @param cancel cancellation of the request
     * @param immediate true for a hook that can reject: it ends as soon as cancellation is seen, and it does not start if cancellation was already requested
     * @return the exit status
     * @throws StartFailure if the hook could not be started
     * @throws Stopped if the hook (and its child processes) was ended because of cancellation
     */
    static int run(HookDefinition hook, Map<String, String> hgEnv, HookRuntime rt, OutputStream out, Cancel cancel, boolean immediate)
            throws StartFailure, Stopped {
        if (immediate && cancel.tripped()) {
            throw new Stopped();
        }
        Map<String, String> env = environment(hook, hgEnv, rt);
        String id = UUID.randomUUID().toString();
        env.merge(MARK, id, (outer, own) -> outer + " " + own); // a hook inside a hook keeps the outer mark too
        for (Map.Entry<String, String> e : env.entrySet()) {
            if (e.getKey().indexOf('\0') >= 0 || e.getValue().indexOf('\0') >= 0) {
                throw new StartFailure("environment value contains NUL", null);
            }
        }
        ProcessBuilder pb = new ProcessBuilder(command(hook.value(), WINDOWS, env));
        pb.directory(Path.of(HookValues.pending(rt.repoRoot())).toFile());
        pb.environment().clear();
        pb.environment().putAll(env);
        pb.redirectErrorStream(true);
        if (!WINDOWS) {
            pb.redirectInput(new File("/dev/null"));
        }
        Process p;
        try {
            p = pb.start();
            if (WINDOWS) {
                p.getOutputStream().close(); // standard input ends at once
            }
        } catch (IOException e) {
            throw new StartFailure("cannot start hook", e);
        }
        BlockingQueue<byte[]> chunks = new ArrayBlockingQueue<>(4);
        AtomicBoolean abandoned = new AtomicBoolean();
        Thread reader = new Thread(() -> read(p.getInputStream(), chunks, abandoned), "hg4j-hook-output");
        reader.setDaemon(true);
        Set<ProcessHandle> children = new LinkedHashSet<>();
        long started = System.nanoTime();
        long scanned = started;
        boolean interrupted = false;
        boolean finished = false;
        try {
            reader.start();
            boolean broken = false;
            boolean open = true;
            while (open || p.isAlive()) {
                byte[] chunk = null;
                try {
                    if (open) {
                        chunk = chunks.poll(TICK, TimeUnit.MILLISECONDS);
                    } else {
                        p.waitFor(TICK, TimeUnit.MILLISECONDS);
                    }
                } catch (InterruptedException e) {
                    interrupted = true;
                    Thread.currentThread().interrupt();
                    cancel.tripped();
                    Thread.interrupted(); // clear the flag for a while so the grace period can be waited out (restored at the end)
                }
                if (chunk == END) {
                    open = false;
                } else if (chunk != null && !broken) {
                    try {
                        out.write(chunk);
                        out.flush();
                    } catch (IOException clientGone) {
                        broken = true; // the client may have gone: keep draining instead of killing the hook
                    }
                }
                if (System.nanoTime() - scanned >= SCAN * 1_000_000) {
                    // once the shell has ended its children cannot be found any more, so note them while it lives
                    p.descendants().forEach(children::add);
                    scanned = System.nanoTime();
                }
                if (cancel.kills(immediate, started)) {
                    throw new Stopped();
                }
            }
            finished = true;
            return p.exitValue();
        } finally {
            if (!finished) {
                abandoned.set(true);
                interrupted |= kill(p, children);
                killMarked(id);
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Ends the shell and all known children; returns true if the thread was interrupted while waiting. */
    private static boolean kill(Process p, Set<ProcessHandle> children) {
        p.descendants().forEach(children::add);
        children.forEach(ProcessHandle::destroy);
        p.destroy();
        boolean interrupted = Thread.interrupted();
        long until = System.nanoTime() + KILL_AFTER * 1_000_000;
        while (System.nanoTime() < until && (p.isAlive() || children.stream().anyMatch(ProcessHandle::isAlive))) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                interrupted = true;
                break;
            }
        }
        p.descendants().forEach(children::add);
        for (ProcessHandle h : List.copyOf(children)) {
            h.descendants().forEach(children::add);
        }
        children.forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
        return interrupted;
    }

    /**
     * Ends processes that inherited the mark but were missed in the child list (an intermediate shell ended first). Does
     * nothing on operating systems without {@code /proc}. Scans up to three times to catch processes born while killing. A
     * process started with a cleared environment is not found.
     */
    private static void killMarked(String id) {
        if (!Files.isDirectory(Path.of("/proc/self"))) {
            return;
        }
        for (int round = 0; round < 3; round++) {
            List<ProcessHandle> found = ProcessHandle.allProcesses().filter(h -> marked(h.pid(), id)).toList();
            if (found.isEmpty()) {
                return;
            }
            found.forEach(ProcessHandle::destroyForcibly);
        }
    }

    private static boolean marked(long pid, String id) {
        try {
            String env = new String(Files.readAllBytes(Path.of("/proc", Long.toString(pid), "environ")), StandardCharsets.ISO_8859_1);
            for (String entry : env.split("\0")) {
                if (entry.startsWith(MARK + "=") && entry.contains(id)) {
                    return true;
                }
            }
        } catch (IOException | SecurityException e) {
            // already ended, or a process of another user
        }
        return false;
    }

    /** Reads the pipe and hands the data on; discards it if the receiver gave up. */
    private static void read(InputStream in, BlockingQueue<byte[]> chunks, AtomicBoolean abandoned) {
        byte[] buf = new byte[BUFFER];
        try (in) {
            int n;
            while ((n = in.read(buf)) >= 0 && hand(chunks, Arrays.copyOf(buf, n), abandoned)) {
                // read only as much as was handed on (nothing accumulates on the heap)
            }
        } catch (IOException ignored) {
            // the process side of the pipe closed
        }
        hand(chunks, END, abandoned);
    }

    private static boolean hand(BlockingQueue<byte[]> chunks, byte[] chunk, AtomicBoolean abandoned) {
        try {
            while (!abandoned.get()) {
                if (chunks.offer(chunk, TICK, TimeUnit.MILLISECONDS)) {
                    return true;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    private static Map<String, String> environment(HookDefinition hook, Map<String, String> hgEnv, HookRuntime rt) {
        Map<String, String> env = new HashMap<>(rt.baseEnv());
        env.putAll(hgEnv);
        env.put("HG_HOOKTYPE", hook.type());
        env.put("HG_HOOKNAME", hook.name());
        switch (hook.plain()) {
            case YES -> env.put("HGPLAIN", "1");
            case NO -> env.put("HGPLAIN", "");
            case AUTO -> env.put("HGPLAIN", plainMode(rt.baseEnv()) ? "1" : "");
        }
        if (WINDOWS) {
            // keep the interpreter from running an executable in the working directory (the repository root) before PATH
            env.put("NoDefaultCurrentDirectoryInExePath", "1");
        }
        String hg = hgPath(rt);
        if (hg != null) {
            env.put("HG", hg);
        }
        return env;
    }

    /**
     * Tells whether the server process runs in plain mode, as Mercurial 7.2 decides it: {@code HGPLAIN} or {@code HGPLAINEXCEPT}
     * is present in the environment, even with an empty value.
     */
    private static boolean plainMode(Map<String, String> env) {
        return variable(env, "HGPLAIN", WINDOWS) != null || variable(env, "HGPLAINEXCEPT", WINDOWS) != null;
    }

    /** Value of {@code HG}: the configured path, otherwise {@code hg} found on {@code PATH}, otherwise no variable. */
    private static String hgPath(HookRuntime rt) {
        if (rt.hgExecutable() != null) {
            return rt.hgExecutable().toString();
        }
        return findHg(rt.baseEnv(), WINDOWS);
    }

    /** Finds {@code hg} on {@code PATH}; {@code null} if there is none. */
    static @Nullable String findHg(Map<String, String> env, boolean windows) {
        String path = variable(env, "PATH", windows);
        if (path == null) {
            return null;
        }
        List<String> names = windows ? List.of("hg.exe", "hg.com", "hg.bat", "hg.cmd") : List.of("hg");
        // empty and relative entries could point to an executable inside the repository the hook runs in, so skip them
        for (String dir : path.split(windows ? ";" : ":")) {
            for (String name : names) {
                Path c = Path.of(dir, name);
                if (c.isAbsolute() && !dir.isEmpty() && Files.isRegularFile(c) && Files.isExecutable(c)) {
                    return c.toString();
                }
            }
        }
        return null;
    }

    /** Command line of a shell hook. */
    static List<String> command(String value, boolean windows, Map<String, String> env) {
        if (!windows) {
            return List.of("/bin/sh", "-c", value);
        }
        // /s: only one pair of outer quotes is removed and the inside is interpreted as written
        return List.of(commandInterpreter(env), "/d", "/s", "/c", "\"" + value + "\"");
    }

    private static String commandInterpreter(Map<String, String> env) {
        String comSpec = variable(env, "ComSpec", true);
        if (comSpec != null && absoluteWindowsPath(comSpec)) {
            return comSpec;
        }
        String root = variable(env, "SystemRoot", true);
        return root != null && absoluteWindowsPath(root) ? root + "\\System32\\cmd.exe" : "cmd.exe";
    }

    private static boolean absoluteWindowsPath(String path) {
        return path.startsWith("\\\\") || path.length() > 2 && path.charAt(1) == ':' && (path.charAt(2) == '\\' || path.charAt(2) == '/');
    }

    /** Environment variable names are case-insensitive on Windows. */
    private static @Nullable String variable(Map<String, String> env, String name, boolean windows) {
        String value = env.get(name);
        if (value != null || !windows) {
            return value;
        }
        return env.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name)).map(Map.Entry::getValue).findFirst().orElse(null);
    }
}
