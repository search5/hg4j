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
package io.github.search5.hg4j.internal.common;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.internal.query.AncestryScaleWorker;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * State at a scale of one million revisions.
 * <ul>
 * <li>S08 R-113: state that grows with the revision count while receiving (common discovery, node sets) costs only tens of bytes per revision.
 * The receiver-side graph ({@code Graph}), the in-flight parent relation ({@code Dag}), the new-revision ledger ({@code NewRevs}), the node table
 * ({@code NodeTable}), the {@code newNodes} list handed to the caller (NodeId) and the undecided list of common discovery must each stay at or
 * below 99 bytes per revision at one million revisions (measured: 35 to 60), judged by the difference in used heap after GC.</li>
 * <li>S11 M-6: ancestor sets are bitset-sized, and 16 concurrent ancestor queries over one million revisions fit in the heap limit. A separate JVM
 * ({@link AncestryScaleWorker}, {@code -Xmx160m}) runs 16 query threads against a one-million-revision index (a file of about 64 MB). The test passes
 * if the run finishes with a 160m heap (measured: it also finishes at 72m; the open index of about 67 MB is the floor) and every set is correct.</li>
 * </ul>
 */
@Tag("heavy")
class S08R113S11M6ScaleHeavyTest {
    private static final int N = 1_000_000;
    private static final long MAX_PER_REV = 99;

    private static long usedAfterGc() {
        for (int i = 0; i < 4; i++) {
            System.gc();
        }
        Runtime r = Runtime.getRuntime();
        return r.totalMemory() - r.freeMemory();
    }

    /** Keeps the built object alive and returns the used-heap growth after GC divided by the revision count. */
    private static double bytesPerRev(Supplier<Object> build) {
        long before = usedAfterGc();
        Object held = build.get();
        long after = usedAfterGc();
        assertThat(held).isNotNull();
        return (after - before) / (double) N;
    }

    private static Revlog emptyRevlog(Path dir, String name) throws Exception {
        Files.createFile(dir.resolve(name + ".i"));
        return Revlog.open(dir.resolve(name + ".i"), dir.resolve(name + ".d"));
    }

    private static Object invoke(Class<?> c, String name, Object target, Class<?>[] types, Object... args) {
        try {
            Method m = c.getDeclaredMethod(name, types);
            m.setAccessible(true);
            return m.invoke(target, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object construct(String cls, Class<?>[] types, Object... args) {
        try {
            Constructor<?> c = Class.forName(cls).getDeclaredConstructor(types);
            c.setAccessible(true);
            return c.newInstance(args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void R113_개정_100만에서_개정_수에_비례하는_상태는_각각_개정마다_수십_바이트다() throws Exception {
        Path dir = SafeFiles.newTempDir("r113");
        try {
            Revlog empty = emptyRevlog(dir, "00changelog");
            String pkgWrite = "io.github.search5.hg4j.internal.write.NewRevs";
            String pkgDag = "io.github.search5.hg4j.internal.exchange.apply.Dag";
            String pkgGraph = "io.github.search5.hg4j.internal.remote.Graph";

            double nodeTable = bytesPerRev(() -> {
                NodeTable t = new NodeTable();
                Random r = new Random(1);
                byte[] b = new byte[20];
                for (int i = 0; i < N; i++) {
                    r.nextBytes(b);
                    t.add(b.clone());
                }
                return t;
            });
            double newRevs = bytesPerRev(() -> {
                Object x = construct(pkgWrite, new Class<?>[0]);
                Random r = new Random(2);
                byte[] b = new byte[20];
                Class<?>[] t = {byte[].class, int.class, int.class, int.class, int.class, long.class};
                for (int i = 0; i < N; i++) {
                    r.nextBytes(b);
                    invoke(x.getClass(), "add", x, t, b.clone(), 100, 5000, i - 1, 3, 300L);
                }
                return x;
            });
            double dag = bytesPerRev(() -> {
                Object x = construct(pkgDag, new Class<?>[] {Revlog.class}, empty);
                Random r = new Random(3);
                byte[] b = new byte[20];
                Class<?>[] t = {byte[].class, int.class, int.class};
                for (int i = 0; i < N; i++) {
                    r.nextBytes(b);
                    invoke(x.getClass(), "add", x, t, b.clone(), i - 1, -1);
                }
                return x;
            });
            Object[] graphHolder = new Object[1];
            double graph = bytesPerRev(() -> {
                Object x = construct(pkgGraph, new Class<?>[] {Revlog.class}, empty);
                Random r = new Random(4);
                byte[] prev = new byte[20];
                byte[] b = new byte[20];
                Class<?>[] t = {byte[].class, byte[].class, byte[].class};
                for (int i = 0; i < N; i++) {
                    r.nextBytes(b);
                    invoke(x.getClass(), "add", x, t, b.clone(), i == 0 ? new byte[20] : prev, new byte[20]);
                    prev = b.clone();
                }
                graphHolder[0] = x;
                return x;
            });
            // the newNodes list handed to the caller (the API converts a list of byte[] into a list of NodeId)
            NodeTable nodes = new NodeTable();
            Random r5 = new Random(5);
            byte[] b5 = new byte[20];
            for (int i = 0; i < N; i++) {
                r5.nextBytes(b5);
                nodes.add(b5.clone());
            }
            double idList = bytesPerRev(() -> {
                List<NodeId> out = new ArrayList<>(N);
                for (byte[] n : nodes.asList()) {
                    out.add(NodeId.fromBytes(n));
                }
                return out;
            });
            // the undecided list built in the worst case of common discovery (everything undecided), one million entries
            Class<?> graphClass = Class.forName(pkgGraph);
            Class<?> discovery = Class.forName("io.github.search5.hg4j.internal.remote.Discovery");
            Object[] undecidedHolder = new Object[1];
            double undecided = bytesPerRev(() -> {
                Object u = invoke(discovery, "undecided", null, new Class<?>[] {graphClass, BitSet.class, BitSet.class}, graphHolder[0],
                        new BitSet(N), new BitSet(N));
                undecidedHolder[0] = u;
                return u;
            });
            assertThat(((List<?>) undecidedHolder[0]).size()).isEqualTo(N);
            System.out.printf("R-113 개정당 바이트(개정 %d): NodeTable %.1f, NewRevs %.1f, Dag %.1f, Graph %.1f, NodeId 목록 %.1f, 미정 목록 %.1f%n", N,
                    nodeTable, newRevs, dag, graph, idList, undecided);
            assertThat(nodeTable).as("NodeTable").isLessThan(MAX_PER_REV);
            assertThat(newRevs).as("NewRevs").isLessThan(MAX_PER_REV);
            assertThat(dag).as("Dag").isLessThan(MAX_PER_REV);
            assertThat(graph).as("Graph").isLessThan(MAX_PER_REV);
            assertThat(idList).as("newNodes(NodeId 목록)").isLessThan(MAX_PER_REV);
            assertThat(undecided).as("공통 판정의 미정 목록").isLessThan(MAX_PER_REV);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void M6_개정_100만에서_조상_질의_열여섯_개가_동시에_작은_힙_안에서_맞게_끝난다() throws Exception {
        Path dir = SafeFiles.newTempDir("m6");
        try {
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx160m",
                    "-XX:+ExitOnOutOfMemoryError", "-XX:-UsePerfData", "-Djava.io.tmpdir=" + dir, "-cp", System.getProperty("java.class.path"),
                    AncestryScaleWorker.class.getName(), dir.toString(), String.valueOf(N), "16", "100"));
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(dir.resolve("out.txt").toFile()).start();
            boolean done = p.waitFor(180, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
            }
            String out = Files.readString(dir.resolve("out.txt"));
            assertThat(done).as(out).isTrue();
            assertThat(p.exitValue()).as(out).isZero();
            assertThat(out).contains("RESULT revs=1000000 queries=1600 wrong=0");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
