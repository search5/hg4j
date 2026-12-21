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
 * 파일이 많은 한 트랜잭션의 시간, 동시에 열린 파일 수, 살아 있는 힙을 재는 별도 JVM 용 실행 파일(시험이 아님).
 * 사용: {@code 장면 파일수 작업폴더}. 장면은 commit, split, splitpull, merge, graft, pull, manyrevs, hotfiles. 마지막 줄에 {@code RESULT ...} 를 찍는다.
 * 파일 기술자는 /proc/self/fd 를 5 ms 마다 표본으로 센다.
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
                        // 힙 측정 전용: 강제 GC 뒤의 쓰는 힙(시간은 이 실행으로 재지 않는다)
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

    /** 원본 저장소의 모든 개정을 번들로 만들어 받는다(받기 길: 번들을 풀 때도 같은 changegroup 적용기를 쓴다). */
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
                // 파일마다 inline 한도(128 KiB)를 넘어 분리형으로 바뀌는 커밋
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
                // 파일마다 첫 개정에서 분리형이 되고 둘째 개정을 이어 쓰는 받기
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
                // 파일 하나에 개정 n 개를 한 번에 받는다(닫고 다시 여는 비용이 늘지 않는지)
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
                // 파일 40 개를 n 번의 커밋이 모두 바꾼 이력을 받는다(상한보다 많은 파일을 번갈아 묻는 입력)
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
