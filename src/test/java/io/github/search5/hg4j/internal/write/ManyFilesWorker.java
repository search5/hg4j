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
package io.github.search5.hg4j.internal.write;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Executable for a separate JVM (not a test) that measures time, the number of simultaneously open files and the live heap for one transaction with many files.
 * Usage: {@code scene fileCount workDirectory}. Scenes: commit, split, splitpull, merge, graft, pull, manyrevs, hotfiles. Prints {@code RESULT ...} on the last line.
 * File descriptors are counted by sampling /proc/self/fd every 5 ms.
 */
public final class ManyFilesWorker {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static volatile int maxFd;
    private static volatile int fdBeforeOp;
    private static volatile long maxLive;
    private static volatile boolean measuring;
    private static volatile boolean stop;

    private ManyFilesWorker() {}

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private static String path(int i) {
        return String.format("d%03d/f%06d", i % 1000, i);
    }

    private static String text(int i, String first, String last) {
        return first + "\nm1\nm2\nm3\n" + last + "\nid " + i + "\n";
    }

    private static int fds() {
        try (Stream<Path> s = Files.list(Path.of("/proc/self/fd"))) {
            return (int) s.count();
        } catch (Exception e) {
            return -1;
        }
    }

    private static void sampler() {
        Thread t = new Thread(() -> {
            List<MemoryPoolMXBean> pools = ManagementFactory.getMemoryPoolMXBeans().stream()
                    .filter(p -> p.getType() == MemoryType.HEAP).toList();
            long lastGcLive = 0;
            int tick = 0;
            while (!stop) {
                if (measuring) {
                    maxFd = Math.max(maxFd, fds());
                    long live = 0;
                    for (MemoryPoolMXBean p : pools) {
                        var u = p.getCollectionUsage();
                        if (u != null) {
                            live += u.getUsed();
                        }
                    }
                    lastGcLive = live;
                    maxLive = Math.max(maxLive, lastGcLive);
                    if (System.getenv("HEAP_GC") != null && ++tick % 20 == 0) {
                        // Heap measurement only: the live heap after a forced GC (time is not measured in this run)
                        System.gc();
                        maxLive = Math.max(maxLive, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
                    }
                }
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static NodeId base(Hg hg, int files, int batch) throws Exception {
        NodeId b = null;
        for (int from = 0; from < files; from += batch) {
            var c = hg.commit().setParent(b == null ? new ParentSpec.Root() : new ParentSpec.Node(b)).setUser(USER)
                    .setMessage("base " + from).setDate(WHEN);
            for (int i = from; i < Math.min(files, from + batch); i++) {
                c.addChange(put(path(i), text(i, "first", "last")));
            }
            b = c.call().node();
        }
        return b;
    }

    private static NodeId touchAll(Hg hg, NodeId parent, int files, String first, String last, String msg)
            throws Exception {
        var c = hg.commit().setParent(new ParentSpec.Node(parent)).setUser(USER).setMessage(msg).setDate(WHEN);
        for (int i = 0; i < files; i++) {
            c.addChange(put(path(i), text(i, first, last)));
        }
        return c.call().node();
    }

    /** Bundles every revision of the source repository and receives it (the pull path: unbundling uses the same changegroup applier). */
    private static Path makeBundle(Path dir) throws Exception {
        Path bundle = dir.resolve("all.hg");
        try (Hg src = Hg.open(dir.resolve("src"), options())) {
            src.bundle().setOutput(bundle).setAll(true).call();
        }
        return bundle;
    }

    private static void receive(Path dir, Hg dst) throws Exception {
        dst.unbundle().setSource(dir.resolve("all.hg")).call();
    }

    public static void main(String[] a) throws Exception {
        String scenario = a[0];
        int n = Integer.parseInt(a[1]);
        Path dir = Path.of(a[2]);
        sampler();
        long t0;
        long ms;
        switch (scenario) {
            case "commit" -> {
                try (Hg hg = Hg.init().setDirectory(dir.resolve("r")).setOptions(options()).call()) {
                    var c = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("one").setDate(WHEN);
                    for (int i = 0; i < n; i++) {
                        c.addChange(put(path(i), text(i, "first", "last")));
                    }
                    fdBeforeOp = fds();
                    measuring = true;
                    t0 = System.nanoTime();
                    c.call();
                    ms = (System.nanoTime() - t0) / 1_000_000;
                }
            }
            case "split" -> {
                // A commit in which each file exceeds the inline limit (128 KiB) and so becomes split
                try (Hg hg = Hg.init().setDirectory(dir.resolve("r")).setOptions(options()).call()) {
                    var c = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("big").setDate(WHEN);
                    for (int i = 0; i < n; i++) {
                        byte[] bytes = new byte[150_000];
                        new java.util.Random(i).nextBytes(bytes);
                        c.addChange(new FileChange.Put(path(i), FileContent.of(bytes), null));
                    }
                    fdBeforeOp = fds();
                    measuring = true;
                    t0 = System.nanoTime();
                    c.call();
                    ms = (System.nanoTime() - t0) / 1_000_000;
                }
            }
            case "splitpull" -> {
                // A pull in which each file becomes split at its first revision and the second revision is appended
                try (Hg src = Hg.init().setDirectory(dir.resolve("src")).setOptions(options()).call()) {
                    NodeId p = null;
                    for (int round = 0; round < 2; round++) {
                        var c = src.commit().setParent(p == null ? new ParentSpec.Root() : new ParentSpec.Node(p)).setUser(USER)
                                .setMessage("big " + round).setDate(WHEN);
                        for (int i = 0; i < n; i++) {
                            byte[] bytes = new byte[150_000];
                            new java.util.Random(i * 2L + round).nextBytes(bytes);
                            c.addChange(new FileChange.Put(path(i), FileContent.of(bytes), null));
                        }
                        p = c.call().node();
                    }
                }
                makeBundle(dir);
                try (Hg dst = Hg.init().setDirectory(dir.resolve("r")).setOptions(options()).call()) {
                    fdBeforeOp = fds();
                    measuring = true;
                    t0 = System.nanoTime();
                    receive(dir, dst);
                    ms = (System.nanoTime() - t0) / 1_000_000;
                }
            }
            case "merge" -> {
                try (Hg hg = Hg.init().setDirectory(dir.resolve("r")).setOptions(options()).call()) {
                    NodeId b = base(hg, n, 10_000);
                    NodeId p1 = touchAll(hg, b, n, "ours", "last", "p1");
                    NodeId p2 = touchAll(hg, b, n, "first", "theirs", "p2");
                    fdBeforeOp = fds();
                    measuring = true;
                    t0 = System.nanoTime();
                    hg.merge().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(WHEN).call();
                    ms = (System.nanoTime() - t0) / 1_000_000;
                }
            }
            case "graft" -> {
                try (Hg hg = Hg.init().setDirectory(dir.resolve("r")).setOptions(options()).call()) {
                    NodeId b = base(hg, n, 10_000);
                    NodeId s = touchAll(hg, b, n, "side", "last", "side");
                    NodeId m = hg.commit().setParent(new ParentSpec.Node(b)).setUser(USER).setMessage("main").setDate(WHEN)
                            .addChange(put(path(0), text(0, "first", "main"))).call().node();
                    fdBeforeOp = fds();
                    measuring = true;
                    t0 = System.nanoTime();
                    hg.graft().setDestination(m).setSources(List.of(s)).setUser(USER).setDate(WHEN).call();
                    ms = (System.nanoTime() - t0) / 1_000_000;
                }
            }
            case "pull" -> {
                try (Hg src = Hg.init().setDirectory(dir.resolve("src")).setOptions(options()).call()) {
                    base(src, n, 10_000);
                }
                makeBundle(dir);
                try (Hg dst = Hg.init().setDirectory(dir.resolve("r")).setOptions(options()).call()) {
                    fdBeforeOp = fds();
                    measuring = true;
                    t0 = System.nanoTime();
                    receive(dir, dst);
                    ms = (System.nanoTime() - t0) / 1_000_000;
                }
            }
            case "manyrevs" -> {
                // Pull n revisions of a single file at once (checks that the cost of closing and reopening does not grow)
                try (Hg src = Hg.init().setDirectory(dir.resolve("src")).setOptions(options()).call()) {
                    NodeId p = null;
                    for (int i = 0; i < n; i++) {
                        p = src.commit().setParent(p == null ? new ParentSpec.Root() : new ParentSpec.Node(p)).setUser(USER)
                                .setMessage("r" + i).setDate(WHEN).addChange(put("one", text(i, "first " + i, "last"))).call().node();
                    }
                }
                makeBundle(dir);
                try (Hg dst = Hg.init().setDirectory(dir.resolve("r")).setOptions(options()).call()) {
                    fdBeforeOp = fds();
                    measuring = true;
                    t0 = System.nanoTime();
                    receive(dir, dst);
                    ms = (System.nanoTime() - t0) / 1_000_000;
                }
            }
            case "hotfiles" -> {
                // Pull a history where each of n commits changes all 40 files (input that alternately asks about more files than the limit)
                try (Hg src = Hg.init().setDirectory(dir.resolve("src")).setOptions(options()).call()) {
                    NodeId p = null;
                    for (int i = 0; i < n; i++) {
                        var c = src.commit().setParent(p == null ? new ParentSpec.Root() : new ParentSpec.Node(p)).setUser(USER)
                                .setMessage("r" + i).setDate(WHEN);
                        for (int f = 0; f < 40; f++) {
                            c.addChange(put("h/f" + f, text(i, "first " + i, "last " + f)));
                        }
                        p = c.call().node();
                    }
                }
                makeBundle(dir);
                try (Hg dst = Hg.init().setDirectory(dir.resolve("r")).setOptions(options()).call()) {
                    fdBeforeOp = fds();
                    measuring = true;
                    t0 = System.nanoTime();
                    receive(dir, dst);
                    ms = (System.nanoTime() - t0) / 1_000_000;
                }
            }
            default -> throw new IllegalArgumentException(scenario);
        }
        measuring = false;
        stop = true;
        System.out.println("RESULT scenario=" + scenario + " files=" + n + " ms=" + ms + " maxFd=" + maxFd
                + " baseFd=" + fdBeforeOp + " liveMiB=" + (maxLive >> 20));
    }
}
