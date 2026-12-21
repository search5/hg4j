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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** Stream clone reference checks: the wire {@code stream_out} response (repositories of section 8) and STREAM2 files (S04 section 10, 12.3). */
class StreamCloneVectorTest {
    private static Path repos;
    private static Path work;

    @BeforeAll
    static void setUp() throws IOException {
        repos = Vectors.bundle("S04", "repos.tar.xz").freshCopy("plain", "main", "lfs", "large", "censor", "nm", "empty");
        work = SafeFiles.newTempDir("s04-stream");
    }

    private static Map<String, String> snapshot(Path repo) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> s = Files.walk(repo.resolve(".hg"))) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = repo.relativize(p).toString();
                if (rel.contains("/cache") || rel.contains("/wcache") || !Files.isRegularFile(p)) {
                    continue;
                }
                out.put(rel, Files.size(p) + ":" + Files.getLastModifiedTime(p).toMillis());
            }
        }
        return out;
    }

    private static String sha1(byte[] b, int off, int len) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        md.update(b, off, len);
        return Hex.encode(md.digest());
    }

    /** Port of {@code s4dec.stream_out}: the status line, the entry and byte counts, and the entries. */
    private static List<String> parseStreamOut(byte[] data) throws Exception {
        int[] pos = {0};
        String status = line(data, pos);
        assertThat(status).isEqualTo("0");
        String[] head = line(data, pos).split(" ");
        List<String> out = new ArrayList<>();
        out.add("stream_out " + head[0] + " " + head[1]);
        long total = 0;
        for (int i = 0; i < Integer.parseInt(head[0]); i++) {
            String l = line(data, pos);
            int nul = l.indexOf('\0');
            String name = l.substring(0, nul);
            int size = Integer.parseInt(l.substring(nul + 1));
            out.add("entry s " + Hex.encode(name.getBytes(StandardCharsets.ISO_8859_1)) + " " + size + " "
                    + sha1(data, pos[0], size));
            pos[0] += size;
            total += size;
        }
        assertThat(pos[0]).isEqualTo(data.length);
        assertThat(total).isEqualTo(Long.parseLong(head[1]));
        return out;
    }

    private static String line(byte[] d, int[] pos) {
        int s = pos[0];
        while (d[pos[0]] != '\n') {
            pos[0]++;
        }
        String r = new String(d, s, pos[0] - s, StandardCharsets.ISO_8859_1);
        pos[0]++;
        return r;
    }

    @Test
    void streamOutMatchesVectorsAndWritesNothing() throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, Object> e : new TreeMap<>(S04Vectors.map("streamout")).entrySet()) {
            String repoName = e.getKey();
            if (S04Vectors.held(repoName)) {
                continue;
            }
            total++;
            Path repo = repos.resolve(repoName);
            Map<String, String> before = snapshot(repo);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            StreamClone.streamOut(RepoLayout.open(repo), bo, 0);
            List<String> got = parseStreamOut(bo.toByteArray());
            String[] want = ((String) e.getValue()).split("\n");
            List<String> wantEntries = new ArrayList<>(List.of(want).subList(1, want.length));
            List<String> gotEntries = new ArrayList<>(got.subList(1, got.size()));
            Collections.sort(wantEntries);
            Collections.sort(gotEntries);
            if (!got.get(0).equals(want[0]) || !wantEntries.equals(gotEntries)) {
                failures.add(repoName + " want " + e.getValue() + " got " + got);
            }
            if (!snapshot(repo).equals(before)) {
                failures.add(repoName + " wrote into the repository");
            }
        }
        System.out.println("S04 streamout: " + (total - failures.size()) + " / " + total);
        failures.forEach(System.out::println);
        assertThat(failures).isEmpty();
        assertThat(total).isEqualTo(7);
    }

    private static Map<String, String> entryMap(List<String> lines) {
        Map<String, String> m = new TreeMap<>();
        for (String l : lines) {
            String[] t = l.trim().split(" ");
            if (t[0].equals("entry") && t[1].equals("s")) {
                m.put(t[2], t[3] + " " + t[4]);
            }
        }
        return m;
    }

    @Test
    void streamV2FilesMatchVectorsAndRealHgApplies() throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : S04Vectors.list("stream")) {
            Map<String, Object> c = Json.map(o);
            String repoName = Json.str(c.get("repo"));
            String kind = Json.str(c.get("kind"));
            String file = Json.str(c.get("file"));
            if (S04Vectors.held(repoName + " " + kind) || S04Vectors.held(file) || !kind.equals("v2")) {
                continue;
            }
            total++;
            Path repo = repos.resolve(repoName);
            Map<String, String> before = snapshot(repo);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            StreamClone.writeBundle(RepoLayout.open(repo), Compression.NONE, bo, 0);
            if (!snapshot(repo).equals(before)) {
                failures.add(file + " wrote into the repository");
            }
            List<String> got;
            try (InputStream in = new ByteArrayInputStream(bo.toByteArray())) {
                got = BundleDumper.dump(in);
            }
            List<String> want = List.of(((String) S04Vectors.map("dump").get(file)).split("\n"));
            if (!entryMap(got).equals(entryMap(want))) {
                failures.add(file + " entries: want " + entryMap(want) + " got " + entryMap(got));
            }
            long entries = got.stream().filter(l -> l.trim().startsWith("entry")).count();
            long bytes = got.stream().filter(l -> l.trim().startsWith("entry")).mapToLong(l -> Long.parseLong(l.trim().split(" ")[3])).sum();
            Map<String, String> params = new TreeMap<>();
            Map<String, String> wparams = new TreeMap<>();
            for (String l : got) {
                if (l.trim().startsWith("param")) {
                    String[] t = l.trim().split(" ");
                    params.put(new String(Hex.decode(t[2])), new String(Hex.decode(t[3])));
                }
            }
            for (String l : want) {
                if (l.trim().startsWith("param")) {
                    String[] t = l.trim().split(" ");
                    wparams.put(new String(Hex.decode(t[2])), new String(Hex.decode(t[3])));
                }
            }
            if (!params.get("requirements").equals(wparams.get("requirements"))
                    || !params.get("filecount").equals(Long.toString(entries))
                    || !params.get("bytecount").equals(Long.toString(bytes))
                    || !got.get(1).startsWith("part " + Hex.encode("STREAM2".getBytes()))) {
                failures.add(file + " header " + params + " vs " + wparams);
            }
            if (TestHg.available() && !repoName.equals("nm")) {
                Path out = work.resolve("stream-" + repoName + ".hg");
                Files.write(out, bo.toByteArray());
                Path dst = Files.createTempDirectory(work, "dst-");
                String[] ext = {"--config", "extensions.lfs=", "--config", "lfs.url=null://", "--config",
                        "lfs.usercache=" + work.resolve("uc"), "--config", "extensions.largefiles="};
                TestHg.run(dst, "init", dst.toString());
                List<String> a = new ArrayList<>(List.of("-R", dst.toString()));
                a.addAll(List.of(ext));
                a.addAll(List.of("unbundle", out.toString()));
                TestHg.Out r = TestHg.run(dst, a.toArray(String[]::new));
                TestHg.Out h1 = TestHg.run(dst, "-R", dst.toString(), "log", "--hidden", "-T", "{node}\n");
                TestHg.Out h2 = TestHg.run(repo, "-R", repo.toString(), "log", "--hidden", "-T", "{node}\n");
                if (r.rc() != 0 || !h1.out().equals(h2.out())) {
                    failures.add(file + " hg unbundle: " + r.out());
                }
            }
        }
        System.out.println("S04 stream: " + (total - failures.size()) + " / " + total);
        failures.forEach(System.out::println);
        assertThat(failures).isEmpty();
        assertThat(total).isEqualTo(5);
    }

    @Test
    void requirementsKeepOnlyFormatRequirements() throws Exception {
        assertThat(StreamClone.requirements(RepoLayout.open(repos.resolve("plain")))).isEqualTo("revlogv1");
        assertThat(StreamClone.requirements(RepoLayout.open(repos.resolve("lfs"))))
                .isEqualTo("generaldelta,lfs,revlog-compression-zstd,revlogv1,sparserevlog");
        assertThat(StreamClone.requirements(RepoLayout.open(repos.resolve("large"))))
                .isEqualTo("generaldelta,largefiles,revlog-compression-zstd,revlogv1,sparserevlog");
    }

    /**
     * Observed with hg 7.2: the stream of a repository with {@code format.bookmarks-in-store} (the {@code streamreqs} capability and the STREAM2 {@code requirements}) lists
     * {@code bookmarksinstore}. If it were missing, the receiver would not read the bookmarks file from the store and the bookmarks would be lost.
     */
    @Test
    void bookmarksInStoreIsAFormatRequirement() throws Exception {
        Path copy = Vectors.bundle("S04", "repos.tar.xz").freshCopy("plain").resolve("plain");
        Files.writeString(copy.resolve(".hg/requires"), "bookmarksinstore\ndotencode\nfncache\nrevlogv1\nstore\n");
        assertThat(StreamClone.requirements(RepoLayout.open(copy))).isEqualTo("bookmarksinstore,revlogv1");
        assertThat(StreamClone.isFormatRequirement("bookmarksinstore")).isTrue();
        // the wire advertisement ({@code streamreqs=}) agrees: the {@code capabilities} of a real hg include bookmarksinstore in streamreqs
        io.github.search5.hg4j.internal.config.ConfigSet c = io.github.search5.hg4j.internal.config.ConfigLoader
                .load(Map.of("HGRCPATH", ""), copy).config();
        io.github.search5.hg4j.internal.config.RepoFacts facts = new io.github.search5.hg4j.internal.config.RepoFacts(
                java.util.Set.of("bookmarksinstore", "revlogv1", "store"), false, false, false, false);
        assertThat(io.github.search5.hg4j.internal.config.ServerCapabilities.words(c, facts,
                io.github.search5.hg4j.internal.config.ServerCapabilities.Transport.HTTP))
                .contains("streamreqs=bookmarksinstore,revlogv1");
    }

    @Test
    void snapshotKeepsListingTimeContentAgainstLaterWrites() throws Exception {
        Path copy = Vectors.bundle("S04", "repos.tar.xz").freshCopy("plain").resolve("plain");
        RepoLayout layout = RepoLayout.open(copy);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        StreamClone.streamOut(layout, expected, 0);
        try (StreamClone.Snapshot s = StreamClone.snapshot(layout, false, 0)) {
            // After the file list is fixed, other writes change the files. Repository writes never modify a hard-linked file in place;
            // they replace it with a new file (S01 F-98). Simulate that by rewriting with different content of the same size and swapping the file in by rename.
            Path idx = copy.resolve(".hg/store/data/p.i");
            Path t1 = copy.resolve(".hg/store/data/p.i.new");
            Files.write(t1, new byte[(int) Files.size(idx)]);
            Files.move(t1, idx, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Path cl = copy.resolve(".hg/store/00changelog.i");
            Path t2 = copy.resolve(".hg/store/00changelog.i.new");
            Files.write(t2, new byte[7]);
            Files.move(t2, cl, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            ByteArrayOutputStream during = new ByteArrayOutputStream();
            s.writeV1(during);
            assertThat(during.toByteArray()).isEqualTo(expected.toByteArray());
        }
        // closing the snapshot leaves no temporary links behind
        try (Stream<Path> st = Files.list(copy.resolve(".hg/store"))) {
            assertThat(st.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("hg4j-"))).isEmpty();
        }
    }

    @Test
    void obsstoreMakesBundleStreamRefuseButStreamOutGoesWithoutMarkers() throws Exception {
        Path main = repos.resolve("main");
        assertThat(Files.size(main.resolve(".hg/store/obsstore"))).isPositive();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> StreamClone.writeBundle(RepoLayout.open(main), Compression.NONE, new ByteArrayOutputStream(), 0))
                .isInstanceOf(BundleSpecException.class);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        StreamClone.streamOut(RepoLayout.open(main), bo, 0);
        assertThat(new String(bo.toByteArray(), StandardCharsets.ISO_8859_1)).doesNotContain("obsstore");
    }

    /**
     * A file system that cannot create hard links (V08): no such file system is available here, so the link function is replaced to simulate it.
     * The operation must end with a clean {@code IOException} and no fallback path (and no unclassified runtime exception), leave no snapshot folder in the repository, and release the lock.
     */
    /** S04 E-61c (3). */
    @Test
    void filesystemWithoutHardLinksFailsCleanlyAndLeavesNothing() throws Exception {
        Path copy = Vectors.bundle("S04", "repos.tar.xz").freshCopy("plain").resolve("plain");
        RepoLayout layout = RepoLayout.open(copy);
        Map<String, String> before = snapshot(copy);
        StreamClone.Linker saved = StreamClone.linker;
        try {
            for (StreamClone.Linker bad : new StreamClone.Linker[] {
                (l, e) -> {
                    throw new UnsupportedOperationException("no links");
                },
                (l, e) -> {
                    throw new java.nio.file.FileSystemException(e.toString(), l.toString(), "Operation not permitted");
                },
            }) {
                StreamClone.linker = bad;
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> StreamClone.snapshot(layout, false, 0))
                        .isInstanceOf(IOException.class).hasMessageContaining("hard link");
                org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> StreamClone.streamOut(layout, new ByteArrayOutputStream(), 0)).isInstanceOf(IOException.class);
                assertThat(snapshot(copy)).as("스냅샷 폴더가 남지 않는다").isEqualTo(before);
            }
        } finally {
            StreamClone.linker = saved;
        }
        // the lock was released, so a snapshot with working links succeeds again
        try (StreamClone.Snapshot s = StreamClone.snapshot(layout, false, 0)) {
            assertThat(s.entries()).isNotEmpty();
        }
    }
}
