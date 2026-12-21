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
package io.github.search5.hg4j.internal.merge;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * Scale-measurement executable for merge, squash and graft (not a test). Building the repository and running the operation happen in different JVMs, so only the operation's heap is measured.
 *
 * <pre>
 * build-files directory fileCount changedPerSide [fileChars]   base of N files; p1 changes the first K, p2 the last K (no overlap, a clean merge)
 * build-big   directory MiB variant                          base with a large file big.bin; dest changes only small files, src changes big.bin (variant 2); variant 3 gives dest the same content, variant 4 different content, and variant 5 passes through different content and then reaches the same content. If the system property bench.lfs is true, an LFS repository is built
 * build-text  directory MiB lineLength                       base with a text file big.txt whose lines are all distinct (needs a line merge); dest changes the first line, src the last
 * op          directory operation                          tree, merge-dry, merge, graft-dry, graft, squash-dry, squash, merge-cancel, graft-cancel, squash-cancel
 * </pre>
 * The directory's {@code nodes.txt} holds the hex nodes of base, p1 (dest) and p2 (src). For operations that write, the caller copies the directory first.
 */
public final class MergeScaleBench {
    private MergeScaleBench() {}

    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private static ParentSpec at(NodeId n) {
        return new ParentSpec.Node(n);
    }

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "build-files" -> buildFiles(Path.of(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]), a.length > 4 ? Integer.parseInt(a[4]) : 0);
            case "build-big" -> buildBig(Path.of(a[1]), Long.parseLong(a[2]), Integer.parseInt(a[3]));
            case "build-text" -> buildText(Path.of(a[1]), Long.parseLong(a[2]), Integer.parseInt(a[3]));
            case "op" -> op(Path.of(a[1]), a[2]);
            default -> throw new IllegalArgumentException(a[0]);
        }
    }

    private static void buildFiles(Path dir, int files, int k, int pad) throws Exception {
        String filler = pad > 0 ? "x".repeat(pad) : "";
        try (Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call()) {
            int batch = 10_000;
            NodeId b = null;
            for (int from = 0; from < files; from += batch) {
                var c = hg.commit().setParent(b == null ? new ParentSpec.Root() : at(b)).setUser(USER).setMessage("base " + from).setDate(WHEN);
                for (int i = from; i < Math.min(files, from + batch); i++) {
                    c.addChange(put(String.format("d%03d/f%06d", i % 1000, i), "base " + i + "\n" + filler));
                }
                b = c.call().node();
            }
            NodeId p1 = side(hg, b, 0, k, "ours", filler);
            NodeId p2 = side(hg, b, files - k, files, "theirs", filler);
            Files.writeString(dir.resolve("nodes.txt"), b.toHex() + "\n" + p1.toHex() + "\n" + p2.toHex() + "\n");
            System.out.println("built files=" + files + " k=" + k);
        }
    }

    private static NodeId side(Hg hg, NodeId base, int from, int to, String what, String filler) throws Exception {
        var c = hg.commit().setParent(at(base)).setUser(USER).setMessage(what).setDate(WHEN);
        for (int i = from; i < to; i++) {
            c.addChange(put(String.format("d%03d/f%06d", i % 1000, i), what + " " + i + "\n" + filler));
        }
        return c.call().node();
    }

    private static void buildBig(Path dir, long mib, int variant) throws Exception {
        long size = mib << 20;
        Hg.init().setDirectory(dir).setOptions(options()).call().close();
        if (Boolean.getBoolean("bench.lfs")) {
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = **.bin\n");
        }
        try (Hg hg = Hg.open(dir, options())) {
            NodeId b = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                    .addChange(new FileChange.Put("big.bin", MergeBigBinaryHeavyTest.binary(size, 1), null))
                    .addChange(put("small.txt", "s\n")).call().node();
            NodeId destBase = b;
            if (variant == 5) {
                // 5: dest first passes through different content and then reaches the same content as the other side (equal content, different filelog history)
                destBase = hg.commit().setParent(at(b)).setUser(USER).setMessage("dest0").setDate(WHEN)
                        .addChange(new FileChange.Put("big.bin", MergeBigBinaryHeavyTest.binary(size, 7), null)).call().node();
            }
            var dc = hg.commit().setParent(at(destBase)).setUser(USER).setMessage("dest").setDate(WHEN);
            if (variant == 3 || variant == 4 || variant == 5) {
                // 3: same content as the other side (only the history differs), 4: different content from the other side (a binary conflict)
                dc.addChange(new FileChange.Put("big.bin", MergeBigBinaryHeavyTest.binary(size, variant == 4 ? 3 : 2), null));
            } else {
                dc.addChange(put("small.txt", "dest\n"));
            }
            NodeId p1 = dc.call().node();
            NodeId p2 = hg.commit().setParent(at(b)).setUser(USER).setMessage("src").setDate(WHEN)
                    .addChange(new FileChange.Put("big.bin", MergeBigBinaryHeavyTest.binary(size, 2), null)).call().node();
            Files.writeString(dir.resolve("nodes.txt"), b.toHex() + "\n" + p1.toHex() + "\n" + p2.toHex() + "\n");
            System.out.println("built big mib=" + mib + " variant=" + variant);
        }
    }

    private static volatile long bestTotal;
    private static volatile String bestHisto = "";

    /** Heap observer: every 100 ms takes {@code GC.class_histogram} (live objects after a full GC) and keeps the top 12 lines of the histogram with the largest total. */
    private static Thread startHisto() {
        Thread t = new Thread(() -> {
            try {
                var server = java.lang.management.ManagementFactory.getPlatformMBeanServer();
                var name = new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand");
                while (!Thread.currentThread().isInterrupted()) {
                    Thread.sleep(100);
                    String h = (String) server.invoke(name, "gcClassHistogram", new Object[] {new String[0]}, new String[] {String[].class.getName()});
                    String[] lines = h.split("\n");
                    long total = 0;
                    String last = lines[lines.length - 1].trim();
                    if (last.startsWith("Total")) {
                        total = Long.parseLong(last.split("\\s+")[2]);
                    }
                    if (total > bestTotal) {
                        bestTotal = total;
                        bestHisto = String.join("\n", java.util.Arrays.copyOfRange(lines, 0, Math.min(lines.length, 14)));
                    }
                }
            } catch (InterruptedException e) {
                // observer stopped
            } catch (Exception e) {
                bestHisto = "histo failed " + e;
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void buildText(Path dir, long mib, int lineLen) throws Exception {
        long size = mib << 20;
        try (Hg hg = Hg.init().setDirectory(dir).setOptions(options()).call()) {
            NodeId b = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                    .addChange(new FileChange.Put("big.txt", MergeBigChainHeavyTest.generated(size, lineLen, 0), null)).call().node();
            NodeId p1 = hg.commit().setParent(at(b)).setUser(USER).setMessage("dest").setDate(WHEN)
                    .addChange(new FileChange.Put("big.txt", MergeBigChainHeavyTest.generated(size, lineLen, 1), null)).call().node();
            NodeId p2 = hg.commit().setParent(at(b)).setUser(USER).setMessage("src").setDate(WHEN)
                    .addChange(new FileChange.Put("big.txt", MergeBigChainHeavyTest.generated(size, lineLen, 2), null)).call().node();
            Files.writeString(dir.resolve("nodes.txt"), b.toHex() + "\n" + p1.toHex() + "\n" + p2.toHex() + "\n");
            System.out.println("built text mib=" + mib + " line=" + lineLen);
        }
    }

    private static void op(Path dir, String op) throws Exception {
        List<String> n = Files.readAllLines(dir.resolve("nodes.txt"));
        NodeId p1 = NodeId.fromHex(n.get(1));
        NodeId p2 = NodeId.fromHex(n.get(2));
        long t0 = System.nanoTime();
        String result;
        Thread histo = Boolean.getBoolean("histo") ? startHisto() : null;
        try (Hg hg = Hg.open(dir, options())) {
            try {
                result = switch (op) {
                    case "tree" -> {
                        var t = hg.treeMerge().setOurs(p1).setTheirs(p2).call();
                        yield "tree conflicts=" + t.conflicts().size() + " additions=" + t.additions().size();
                    }
                    case "merge-dry" -> String.valueOf(hg.merge().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(WHEN).setDryRun(true).call());
                    case "merge" -> String.valueOf(hg.merge().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(WHEN).call());
                    case "graft-dry" -> String.valueOf(hg.graft().setDestination(p1).setSources(List.of(p2)).setUser(USER).setDate(WHEN).setDryRun(true).call());
                    case "graft" -> String.valueOf(hg.graft().setDestination(p1).setSources(List.of(p2)).setUser(USER).setDate(WHEN).call());
                    case "squash-dry" -> String.valueOf(hg.squash().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(WHEN).setDryRun(true).call());
                    case "squash" -> String.valueOf(hg.squash().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(WHEN).call());
                    case "merge-cancel", "graft-cancel", "squash-cancel" -> {
                        // cancel 0.3 seconds after the start: measures the time in ms from the cancel request until the operation ends (S13 X-12: within 5 seconds)
                        long start = System.nanoTime();
                        long[] at = {0};
                        io.github.search5.hg4j.HgProgressMonitor mon = () -> {
                            boolean now = (System.nanoTime() - start) / 1_000_000 > 300;
                            if (now && at[0] == 0) {
                                at[0] = System.nanoTime();
                            }
                            return now;
                        };
                        String r;
                        try {
                            if (op.startsWith("merge")) {
                                hg.merge().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(WHEN).setProgressMonitor(mon).call();
                            } else if (op.startsWith("graft")) {
                                hg.graft().setDestination(p1).setSources(List.of(p2)).setUser(USER).setDate(WHEN).setProgressMonitor(mon).call();
                            } else {
                                hg.squash().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(WHEN).setProgressMonitor(mon).call();
                            }
                            r = "FINISHED before cancel";
                        } catch (HgException e) {
                            r = e.kind() + " cancel_to_end_ms=" + (at[0] == 0 ? -1 : (System.nanoTime() - at[0]) / 1_000_000);
                        }
                        yield r;
                    }
                    default -> throw new IllegalArgumentException(op);
                };
            } catch (HgException e) {
                result = "EXC " + e.getClass().getSimpleName() + " " + e.kind() + " " + String.valueOf(e.getMessage()).replace('\n', ' ');
            }
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        if (histo != null) {
            histo.interrupt();
            histo.join();
            System.out.println("HISTO best total=" + bestTotal + "\n" + bestHisto);
        }
        String r = result.length() > 160 ? result.substring(0, 160) : result;
        System.out.println(op + " ms=" + ms + " " + r);
    }
}
