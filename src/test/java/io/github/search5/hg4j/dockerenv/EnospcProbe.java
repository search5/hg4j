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
package io.github.search5.hg4j.dockerenv;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Test-only helper. On a small tmpfs in the container ({@code /small}), repeats one write while growing the free space one page (4
 * KiB) at a time, starting from zero. For each failed attempt it checks that the repository equals its state before the request (a
 * leftover journal counts after recover) and that a retry on the same handle works. Arguments: {@code <action> <seed repository> <p1>
 * <p2> <side repository or bundle>}.
 */
public final class EnospcProbe {
    private EnospcProbe() {}

    private static final HgUser USER = new HgUser("t <t@e>");
    private static final OffsetDateTime WHEN = OffsetDateTime.parse("2026-01-02T03:04:05Z");
    private static final Path SMALL = Path.of("/small");
    private static final Path REPO = SMALL.resolve("r");
    private static final Path FILLER = SMALL.resolve("filler");
    private static final Path INODES = SMALL.resolve("inodes");
    /** If the action name starts with {@code inode-}, the free inodes are increased one at a time instead of the data space. */
    private static boolean byInode;

    interface Op {
        String run(Hg hg) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        byInode = args[0].startsWith("inode-");
        String name = byInode ? args[0].substring("inode-".length()) : args[0];
        Path seed = Path.of(args[1]);
        NodeId p1 = NodeId.fromHex(args[2]);
        NodeId p2 = NodeId.fromHex(args[3]);
        Op op = switch (name) {
            case "commit" -> hg -> {
                var c = hg.commit().setParent(new ParentSpec.Node(p1)).setUser(USER).setMessage("c").setDate(WHEN).setBookmark("mark", new io.github.search5.hg4j.write.BookmarkExpectation.Absent());
                for (int i = 0; i < 4; i++) {
                    byte[] b = new byte[20_000];
                    new Random(i).nextBytes(b);
                    c.addChange(new FileChange.Put("new/d" + i + "/f", FileContent.of(b), null));
                }
                byte[] big = new byte[30_000];
                new Random(77).nextBytes(big);
                c.addChange(new FileChange.Put("near", FileContent.of(big), null));
                return c.call().node().toString();
            };
            case "merge" -> hg -> hg.merge().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(WHEN).call().toString();
            case "graft" -> hg -> hg.graft().setDestination(p1).setSources(List.of(p2)).setUser(USER).setDate(WHEN).call().toString();
            case "squash" -> hg -> hg.squash().setP1(p1).setP2(p2).setUser(USER).setMessage("s").setDate(WHEN).call().toString();
            case "pull" -> hg -> hg.pull().setSource(args[4]).call().newNodes().toString();
            case "unbundle" -> hg -> hg.unbundle().setSource(Path.of(args[4])).call().newNodes().toString();
            default -> throw new IllegalArgumentException(name);
        };
        reset(seed);
        String expected;
        try (Hg hg = open()) {
            expected = op.run(hg);
        }
        check(!expected.startsWith("Conflicted"), 0, "장면이 충돌함: " + expected);
        Map<String, String> after = snapshot();
        int failures = 0;
        int recovered = 0;
        int successes = 0;
        Map<String, Integer> kinds = new TreeMap<>();
        for (int pages = 0; pages < 3000 && successes < 3; pages++) {
            reset(seed);
            Map<String, String> before = snapshot();
            try (Hg hg = open()) {
                fill(pages);
                Throwable failed = null;
                String got = null;
                try {
                    got = op.run(hg);
                } catch (Exception | Error e) {
                    failed = e;
                }
                free();
                if (failed == null) {
                    successes++;
                    check(expected.equals(got), pages, "결과가 다름: " + got);
                    check(diff(after, snapshot()).isEmpty(), pages, "성공했는데 저장소가 다름: " + diff(after, snapshot()));
                    continue;
                }
                successes = 0;
                failures++;
                String kind = failed instanceof io.github.search5.hg4j.errors.HgException h ? h.kind().toString() : failed.getClass().getName();
                kinds.merge(kind, 1, Integer::sum);
                boolean journal = Files.exists(REPO.resolve(".hg/store/journal"));
                if (journal) {
                    recovered++;
                    hg.recover().call();
                }
                Map<String, String> now = snapshot();
                check(diff(before, now).isEmpty(), pages, "실패 뒤 저장소가 다름(journal=" + journal + ", " + failed + "): " + diff(before, now));
                check(hg.verify().call().ok(), pages, "verify 실패 " + failed);
                String again = op.run(hg);
                check(expected.equals(again), pages, "다시 한 결과가 다름: " + again);
                check(diff(after, snapshot()).isEmpty(), pages, "다시 한 뒤 저장소가 다름: " + diff(after, snapshot()));
            }
        }
        System.out.println("RESULT " + name + " failures=" + failures + " recovered=" + recovered + " kinds=" + kinds);
        if (failures == 0 || successes < 3) {
            throw new IllegalStateException("장면이 공간 부족을 만들지 못함");
        }
    }

    private static Hg open() throws Exception {
        var policy = io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build();
        var env = io.github.search5.hg4j.HgEnvironment.builder().addressPolicy(policy).build();
        return Hg.open(REPO, io.github.search5.hg4j.OpenOptions.defaults().environment(env));
    }

    private static void check(boolean ok, int pages, String message) {
        if (!ok) {
            throw new IllegalStateException("남은 " + pages + "쪽: " + message);
        }
    }

    private static void free() throws IOException {
        Files.deleteIfExists(FILLER);
        if (Files.exists(INODES)) {
            try (var files = Files.list(INODES)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    Files.delete(f);
                }
            }
            Files.delete(INODES);
        }
    }

    private static void fill(int pages) throws IOException {
        if (byInode) {
            Files.createDirectory(INODES);
            int made = 0;
            try {
                while (true) {
                    Files.createFile(INODES.resolve("i" + made));
                    made++;
                }
            } catch (IOException full) {
                // inodes are exhausted
            }
            for (int i = 0; i < pages && i < made; i++) {
                Files.delete(INODES.resolve("i" + i));
            }
            return;
        }
        long left = Files.getFileStore(SMALL).getUsableSpace() - pages * 4096L;
        byte[] block = new byte[4096];
        try (OutputStream out = Files.newOutputStream(FILLER)) {
            for (long n = 0; n < left; n += block.length) {
                out.write(block);
            }
        }
    }

    private static void reset(Path seed) throws IOException {
        free();
        if (Files.exists(REPO)) {
            Files.walkFileTree(REPO, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                    Files.delete(f);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                    Files.delete(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        Files.walkFileTree(seed, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
                Files.createDirectories(REPO.resolve(seed.relativize(d).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                Files.copy(f, REPO.resolve(seed.relativize(f).toString()), StandardCopyOption.COPY_ATTRIBUTES);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** File contents of the repository (including a previous {@code undo}, A-41). */
    private static Map<String, String> snapshot() throws IOException {
        Map<String, String> m = new TreeMap<>();
        Files.walkFileTree(REPO, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                String n = d.getFileName().toString();
                return n.equals("cache") || n.equals("wcache") ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                String n = f.getFileName().toString();
                // A-41, A-79: journal.desc may remain. A-76: an empty bookmarks file is the same as none
                if (!n.equals("journal.desc") && !(n.equals("bookmarks") && a.size() == 0)) {
                    try {
                        m.put(REPO.relativize(f).toString(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(f))));
                    } catch (java.security.NoSuchAlgorithmException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return m;
    }

    private static String diff(Map<String, String> a, Map<String, String> b) {
        var names = new java.util.TreeSet<>(a.keySet());
        names.addAll(b.keySet());
        StringBuilder s = new StringBuilder();
        for (String n : names) {
            if (!java.util.Objects.equals(a.get(n), b.get(n))) {
                s.append(n).append(a.get(n) == null ? "(+)" : b.get(n) == null ? "(-)" : "(*)").append(' ');
            }
        }
        return s.toString();
    }
}
