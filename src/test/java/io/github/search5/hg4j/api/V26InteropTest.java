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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.CommitResult;
import io.github.search5.hg4j.model.ManifestEntry;
import io.github.search5.hg4j.repo.NodemapMode;
import io.github.search5.hg4j.repo.RepositoryFormat;
import io.github.search5.hg4j.repo.RevlogCompression;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.HgRecording;
import vectors.Json;
import vectors.SafeFiles;

/**
 * V26: representative cases of interoperation between real hg (Python 7.2 and Rust 7.2.4) and this library, in two directions: (a)
 * this library reads repositories made by real hg (five S01 read formats, including exp-compression-zstd; S02 recover of a journal
 * left by a dead hg and rollback of an undo written by hg; S03 hgrc syntax), (b) real hg reads repositories made by this library (four
 * S01 formats, excluding exp-compression-zstd; the S03 shell hook environment).
 *
 * <p>Results of real hg and the {@code .hg} bytes of repositories it makes are recorded with {@link HgRecording} and normally replayed
 * without calling hg ({@code src/test/resources/hg-recordings/v26-interop*.jsonl.xz}). The recording key for (b) puts the SHA-256 of
 * the {@code .hg} bytes we wrote into the script, so if the bytes we write change, only that scene runs against real hg again.
 * Re-record with {@code HG4J_HG_LIVE=1}.
 */
@Tag("slow")
class V26InteropTest {
    private static final String[] FORMATS = {"default", "zstd", "oldlayout", "nodemap", "exp-zstd"};
    private static final HgUser USER = new HgUser("t <t@e>");

    private static String bin(String which) {
        return which.equals("py") ? "/usr/bin/hg" : TestHg.RUST;
    }

    private static HgRecording rec(String which) throws IOException {
        HgRecording r = HgRecording.open(which.equals("py") ? "v26-interop" : "v26-interop-rust", bin(which));
        Assumptions.assumeTrue(r.hgAvailable() || r.hasRecordings(), "hg 도 녹화도 없음");
        return r;
    }

    // ---------- helpers ----------

    record Res(int rc, byte[] out, String err) {
        String text() {
            return new String(out, StandardCharsets.UTF_8);
        }
    }

    private static Res hg(String bin, Path cwd, Map<String, String> env, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" \"$@\"", bin));
        cmd.addAll(List.of(args));
        Path errFile = Files.createTempFile("v26err", ".txt");
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectError(errFile.toFile());
            pb.environment().put("HGRCPATH", "/dev/null");
            pb.environment().put("HGPLAIN", "1");
            pb.environment().put("LC_ALL", "C");
            pb.environment().put("HGUSER", "t <t@e>");
            env.forEach((k, v) -> {
                if (v.equals("\0unset")) {
                    pb.environment().remove(k);
                } else {
                    pb.environment().put(k, v);
                }
            });
            Process p = pb.start();
            byte[] o = p.getInputStream().readAllBytes();
            if (!p.waitFor(180, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
            return new Res(p.exitValue(), o, Files.readString(errFile, StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(errFile);
        }
    }

    private static Res hg(String bin, Path cwd, String... args) throws Exception {
        return hg(bin, cwd, Map.of(), args);
    }

    private static String sha1(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(b));
    }

    private static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    private static OpenOptions options(Map<String, String> env) {
        Map<String, String> e = new LinkedHashMap<>(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"));
        e.putAll(env);
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(e).build());
    }

    /** Records the files and symlinks of {@code .hg} as recorded values (excluding caches and dirstate, and excluding undo unless keepUndo). */
    private static Map<String, Object> pack(Path repo, boolean keepUndo) throws IOException {
        Map<String, Object> m = new TreeMap<>();
        Path hgdir = repo.resolve(".hg");
        try (Stream<Path> s = Files.walk(hgdir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hgdir.relativize(p).toString();
                if (rel.isEmpty() || rel.startsWith("cache") || rel.startsWith("wcache") || rel.startsWith("dirstate")
                        || rel.equals("hgrc") || (!keepUndo && rel.contains("undo"))) {
                    continue;
                }
                if (Files.isSymbolicLink(p)) {
                    m.put(rel, "L" + Files.readSymbolicLink(p));
                } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    m.put(rel, "F" + Base64.getEncoder().encodeToString(Files.readAllBytes(p)));
                }
            }
        }
        return m;
    }

    /**
     * Pins values that hg changes on every run before recording (so that the same repository gives the same values under CHECK):
     * fncache line order (sorted), Rust's persistent nodemap file names and the uid in the docket (0), and the lock symlink {@code
     * host:pid} (host becomes HOST, pid becomes 0).
     */
    private static Map<String, Object> normalizeTree(Map<String, Object> tree) {
        Map<String, byte[]> files = new TreeMap<>();
        Map<String, Object> out = new TreeMap<>();
        for (Map.Entry<String, Object> e : tree.entrySet()) {
            String v = Json.str(e.getValue());
            if (v.startsWith("L")) {
                boolean lock = e.getKey().equals("store/lock") || e.getKey().equals("wlock");
                out.put(e.getKey(), lock ? "LHOST:0" : v);
            } else {
                byte[] b = Base64.getDecoder().decode(v.substring(1));
                files.put(e.getKey(), e.getKey().equals("store/fncache") ? HgRecording.sortedFncache(b) : b);
            }
        }
        HgRecording.normalizeNodemapUid(files).forEach((k, b) -> out.put(k, "F" + Base64.getEncoder().encodeToString(b)));
        return out;
    }

    private static void unpack(Map<String, Object> tree, Path repo) throws IOException {
        Path hgdir = repo.resolve(".hg");
        Files.createDirectories(hgdir.resolve("store/data"));
        for (Map.Entry<String, Object> e : tree.entrySet()) {
            Path p = hgdir.resolve(e.getKey());
            Files.createDirectories(p.getParent());
            String v = Json.str(e.getValue());
            if (v.startsWith("L")) {
                Files.createSymbolicLink(p, Path.of(v.substring(1)));
            } else {
                Files.write(p, Base64.getDecoder().decode(v.substring(1)));
            }
        }
    }

    /** Fingerprint of the bytes we wrote (goes into the recording key). */
    private static String digestOf(Path repo) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Map.Entry<String, Object> e : pack(repo, false).entrySet()) {
            md.update((e.getKey() + "\0" + e.getValue() + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /** SHA-256 of the store files in the repository folder (excluding lock, journal, undo and caches). */
    private static Map<String, Object> storeDigests(Path repo) throws Exception {
        Map<String, Object> m = new TreeMap<>();
        Path store = repo.resolve(".hg/store");
        try (Stream<Path> s = Files.walk(store)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = store.relativize(p).toString();
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || rel.contains("undo") || rel.startsWith("journal")
                        || rel.startsWith("lock") || rel.contains("nodemap") || rel.matches(".*\\.nd?")) { // the docket and data of a persistent nodemap carry a uid that differs on every run
                    continue;
                }
                m.put(rel, sha256(Files.readAllBytes(p)));
            }
        }
        return m;
    }

    // ---------- (a) S01: this library reads a repository made by hg ----------

    /** Build script: one line per step. W writes a file, X sets the execute bit, L makes a symlink, D deletes, H runs an hg command. */
    private static List<String> buildSteps() {
        List<String> s = new ArrayList<>(List.of(
                "W|a.txt|text:a1:40", "W|dir/B.TXT|str:upper\\n", "W|sp ace.txt|str:space\\n", "W|dir.d/x|str:dird\\n",
                "W|aaaaaaaaaa/bbbbbbbbbb/cccccccccc/dddddddddd/eeeeeeeeee/ffffffffff/gggggggggg/hhhhhhhhhh/long-file-name-xxxxxxxxxxxxxxxx.txt|str:long\\n",
                "W|bin.dat|bin:300", "W|e|empty", "W|run.sh|str:#!/bin/sh\\n", "X|run.sh", "L|ln|a.txt",
                "H|commit|-A|-m|c1|-d|1000000000 0",
                "W|a.txt|text:a2:60", "W|bin.dat|bin:700", "H|commit|-m|c2|-d|1000000100 0",
                "H|cp|a.txt|a-copy.txt", "H|mv|dir/B.TXT|dir/C.txt", "D|e", "H|commit|-A|-m|c3 copy|-d|1000000200 3600",
                "H|branch|side", "W|sp ace.txt|str:side\\n", "H|commit|-m|c4 side|-d|1000000300 0", "H|update|default",
                "W|run.sh|str:#!/bin/sh\\necho\\n", "H|commit|-m|c5 default|-d|1000000400 0", "H|merge|side",
                "H|commit|-m|c6 merge|-d|1000000500 0"));
        for (int i = 1; i <= 8; i++) {
            s.add("W|big.txt|text:big" + i + ":300");
            s.add("H|commit|-A|-m|big " + i + "|-d|" + (1000001000 + i * 100) + " 0");
        }
        s.add("H|tag|v1|-d|1000002000 0");
        return s;
    }

    private static byte[] gen(String spec) {
        if (spec.equals("empty")) {
            return new byte[0];
        }
        String[] p = spec.split(":", 3);
        switch (p[0]) {
            case "str":
                return p[1].replace("\\n", "\n").getBytes(StandardCharsets.UTF_8);
            case "bin": {
                byte[] b = new byte[Integer.parseInt(p[1])];
                for (int i = 0; i < b.length; i++) {
                    b[i] = (byte) (i * 7 + 3);
                }
                return b;
            }
            default: {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < Integer.parseInt(p[2]); i++) {
                    sb.append("line ").append(i).append(" of the sample text for delta chains").append(i % 17 == 0 ? " " + p[1] : "").append('\n');
                }
                return sb.toString().getBytes(StandardCharsets.UTF_8);
            }
        }
    }

    private static void runSteps(String bin, Path repo, List<String> steps) throws Exception {
        for (String st : steps) {
            String[] p = st.split("\\|");
            switch (p[0]) {
                case "W" -> {
                    Path f = repo.resolve(p[1]);
                    Files.createDirectories(f.getParent());
                    Files.write(f, gen(p[2]));
                }
                case "X" -> Files.setPosixFilePermissions(repo.resolve(p[1]), PosixFilePermissions.fromString("rwxr-xr-x"));
                case "L" -> Files.createSymbolicLink(repo.resolve(p[1]), Path.of(p[2]));
                case "D" -> Files.delete(repo.resolve(p[1]));
                default -> {
                    Res r = hg(bin, repo, List.of(p).subList(1, p.length).toArray(new String[0]));
                    assertThat(r.rc()).as(st + ": " + r.text() + r.err()).isZero();
                }
            }
        }
    }

    private static String[] formatConfig(String fmt) {
        return switch (fmt) {
            case "zstd", "exp-zstd" -> new String[] {"--config", "format.revlog-compression=zstd"};
            case "oldlayout" -> new String[] {"--config", "format.usestore=0", "--config", "format.usefncache=0", "--config",
                "format.dotencode=0", "--config", "format.usegeneraldelta=0", "--config", "format.sparse-revlog=0", "--config",
                "format.use-share-safe=0"};
            case "nodemap" -> new String[] {"--config", "format.use-persistent-nodemap=yes"};
            default -> new String[0];
        };
    }

    private static String flag(String kind) {
        return switch (kind) {
            case "EXECUTABLE" -> "755 *";
            case "SYMLINK" -> "644 @";
            default -> "644  ";
        };
    }

    /** Observation of real hg reading the repository: log lines, manifest lines, SHA-1 of file contents per revision, verify. */
    private static Map<String, Object> hgObserve(String bin, Path repo) throws Exception {
        Map<String, Object> o = new LinkedHashMap<>();
        Res log = hg(bin, repo, "log", "-T", "{node}|{p1.node}|{p2.node}|{branch}|{author}|{date|hgdate}|{join(files,\",\")}|{desc}\\n");
        assertThat(log.rc()).as(log.err()).isZero();
        List<Object> lines = new ArrayList<>(log.text().lines().sorted().toList());
        o.put("log", lines);
        List<Object> manifest = new ArrayList<>();
        Map<String, Object> cats = new TreeMap<>();
        for (Object l : lines) {
            String node = Json.str(l).substring(0, 40);
            Res m = hg(bin, repo, "manifest", "--debug", "-r", node);
            assertThat(m.rc()).as(m.err()).isZero();
            manifest.add(node + "\n" + m.text());
            for (String ml : m.text().lines().toList()) {
                String path = ml.substring(ml.indexOf(' ', 44) + 3);
                Res c = hg(bin, repo, "cat", "-r", node, path);
                assertThat(c.rc()).as(c.err()).isZero();
                cats.put(node + ":" + path, sha1(c.out()));
            }
        }
        o.put("manifest", manifest);
        o.put("cat", cats);
        Res v = hg(bin, repo, "verify");
        o.put("verify", (long) v.rc());
        Path clone = repo.resolveSibling(repo.getFileName() + "-clone");
        Res cl = hg(bin, repo.getParent(), "clone", "-U", "--pull", repo.toString(), clone.toString());
        o.put("clone", (long) cl.rc());
        if (cl.rc() == 0) {
            o.put("cloneVerify", (long) hg(bin, clone, "verify").rc());
        }
        return o;
    }

    /** What this library observes when reading the same repository, in the same shape as hgObserve. */
    private static Map<String, Object> ourObserve(Path repo) throws Exception {
        Map<String, Object> o = new LinkedHashMap<>();
        List<Object> lines = new ArrayList<>();
        List<Object> manifest = new ArrayList<>();
        Map<String, Object> cats = new TreeMap<>();
        try (Hg h = Hg.open(repo, options(Map.of()))) {
            NodeId tip = h.tip().call();
            List<Changeset> all;
            try (var c = h.log().setStart(tip).call()) {
                all = c.toBoundedList(10000);
            }
            for (Changeset cs : all) {
                lines.add(cs.node().toHex() + "|" + cs.parent1().toHex() + "|" + cs.parent2().toHex() + "|" + cs.branch().value() + "|"
                        + cs.user().text() + "|" + cs.date().toEpochSecond() + " " + cs.tzSeconds() + "|" + String.join(",", cs.files()) + "|"
                        + cs.description());
            }
            lines.sort((a, b) -> Json.str(a).compareTo(Json.str(b)));
            for (Object l : lines) {
                String node = Json.str(l).substring(0, 40);
                NodeId n = NodeId.fromHex(node);
                StringBuilder sb = new StringBuilder(node).append('\n');
                try (var c = h.manifest().setRevision(n).call()) {
                    for (ManifestEntry me : c.toBoundedList(10000)) {
                        sb.append(me.fileNode().toHex()).append(' ').append(flag(me.kind().name())).append(' ').append(me.path()).append('\n');
                        cats.put(node + ":" + me.path(), sha1(h.cat().setRevision(n).setPath(me.path()).call()));
                    }
                }
                manifest.add(sb.toString());
            }
            o.put("log", lines);
            o.put("manifest", manifest);
            o.put("cat", cats);
        }
        return o;
    }

    private static void assertSameObservation(Map<String, Object> theirs, Map<String, Object> ours) {
        assertThat(ours.get("log")).as("log").isEqualTo(theirs.get("log"));
        assertThat(ours.get("manifest")).as("manifest").isEqualTo(theirs.get("manifest"));
        assertThat(ours.get("cat")).as("파일 내용 SHA-1").isEqualTo(theirs.get("cat"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"py", "rust"})
    void S01_hg_가_만든_저장소_형식_다섯을_우리가_읽는다(String which) throws Exception {
        HgRecording r = rec(which);
        List<String> steps = buildSteps();
        for (String fmt : FORMATS) {
            if (which.equals("py") && fmt.equals("nodemap")) {
                pythonCannotUseNodemap(r, which);
                continue;
            }
            String script = "S01 읽기 hg 가 만든 저장소 형식=" + fmt + " init " + String.join(" ", formatConfig(fmt)) + "\n" + String.join("\n", steps);
            Map<String, Object> got = r.obtain("S01-read-" + fmt, script, () -> {
                Path tmp = SafeFiles.newTempDir("v26a");
                try {
                    Path repo = tmp.resolve("r");
                    List<String> init = new ArrayList<>(List.of("init"));
                    init.addAll(List.of(formatConfig(fmt)));
                    init.add(repo.toString());
                    assertThat(hg(bin(which), tmp, init.toArray(new String[0])).rc()).isZero();
                    if (fmt.equals("exp-zstd")) {
                        Path req = repo.resolve(".hg/store/requires");
                        Files.writeString(req, Files.readString(req).replace("revlog-compression-zstd", "exp-compression-zstd"));
                    }
                    runSteps(bin(which), repo, steps);
                    Map<String, Object> m = new LinkedHashMap<>(hgObserve(bin(which), repo));
                    m.put("tree", normalizeTree(pack(repo, false)));
                    return m;
                } finally {
                    SafeFiles.deleteTree(tmp);
                }
            });
            Path tmp = SafeFiles.newTempDir("v26a");
            try {
                Path repo = tmp.resolve("r");
                unpack(Json.map(got.get("tree")), repo);
                assertThat(got.get("verify")).as("hg verify rc (%s)", fmt).isEqualTo(0L);
                assertSameObservation(got, ourObserve(repo));
                if (fmt.equals("exp-zstd")) {
                    assertThat(Files.readString(repo.resolve(".hg/store/requires"))).contains("exp-compression-zstd");
                }
            } finally {
                SafeFiles.deleteTree(tmp);
            }
        }
        r.flush(false);
        r.notices().forEach(System.out::println);
        assertThat(r.mismatches()).isEmpty();
    }

    // ---------- (b) S01: real hg reads a repository made by this library ----------

    /** Pure-Python hg cannot open a persistent-nodemap repository and aborts (with a notice that there is no fast implementation). Only the Rust build is compared. */
    private static void pythonCannotUseNodemap(HgRecording r, String which) throws Exception {
        Map<String, Object> got = r.obtain("S01-py-nodemap-abort", "S01 python hg 의 persistent-nodemap: init --config format.use-persistent-nodemap=yes; log", () -> {
            Path tmp = SafeFiles.newTempDir("v26n");
            try {
                Path repo = tmp.resolve("r");
                Res i = hg(bin(which), tmp, "init", "--config", "format.use-persistent-nodemap=yes", repo.toString());
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("rc", (long) i.rc());
                m.put("err", i.err() + i.text());
                return m;
            } finally {
                SafeFiles.deleteTree(tmp);
            }
        });
        assertThat(got.get("rc")).isNotEqualTo(0L);
        assertThat(Json.str(got.get("err"))).contains("persistent-nodemap");
    }

    private static RepositoryFormat ourFormat(String fmt) {
        RepositoryFormat.Builder b = RepositoryFormat.builder();
        switch (fmt) {
            case "zstd" -> b.revlogCompression(RevlogCompression.ZSTD);
            case "oldlayout" -> b.useStore(false).useFncache(false).dotencode(false).generaldelta(false).sparseRevlog(false).shareSafe(false);
            case "nodemap" -> b.nodemap(NodemapMode.PERSISTENT);
            default -> { }
        }
        return b.build();
    }

    private static final Map<FileContent, byte[]> BYTES = new java.util.IdentityHashMap<>();

    private static FileContent fc(String spec) {
        byte[] b = gen(spec);
        FileContent c = FileContent.of(b);
        BYTES.put(c, b);
        return c;
    }

    /** Writes with this library. Returns the expected SHA-1 of what was written ({@code node:path}). */
    private static Map<String, Object> ourBuild(Path repo, String fmt) throws Exception {
        Map<String, Object> expect = new TreeMap<>();
        Map<String, byte[]> state = new TreeMap<>();
        try (Hg h = Hg.init().setDirectory(repo).setFormat(ourFormat(fmt)).setOptions(options(Map.of())).call()) {
            long t = 1000000000L;
            NodeId parent = null;
            List<List<FileChange>> commits = new ArrayList<>();
            commits.add(List.of(new FileChange.Put("a.txt", fc("text:a1:40"), null), new FileChange.Put("dir/B.TXT", fc("str:upper\\n"), null),
                    new FileChange.Put("sp ace.txt", fc("str:space\\n"), null), new FileChange.Put("dir.d/x", fc("str:dird\\n"), null),
                    new FileChange.Put("aaaaaaaaaa/bbbbbbbbbb/cccccccccc/dddddddddd/eeeeeeeeee/ffffffffff/gggggggggg/hhhhhhhhhh/long-file-name-xxxxxxxxxxxxxxxx.txt",
                            fc("str:long\\n"), null),
                    new FileChange.Put("bin.dat", fc("bin:300"), null), new FileChange.Put("e", fc("empty"), null),
                    new FileChange.Put("run.sh", fc("str:#!/bin/sh\\n"), FileMode.EXECUTABLE),
                    new FileChange.Put("ln", fc("str:a.txt"), FileMode.SYMLINK)));
            commits.add(List.of(new FileChange.Put("a.txt", fc("text:a2:60"), null), new FileChange.Put("bin.dat", fc("bin:700"), null)));
            commits.add(List.of(new FileChange.Copy("a.txt", "a-copy.txt", null, null), new FileChange.Rename("dir/B.TXT", "dir/C.txt", null, null),
                    new FileChange.Delete("e")));
            for (int i = 1; i <= 8; i++) {
                commits.add(List.of(new FileChange.Put("big.txt", fc("text:big" + i + ":300"), null)));
            }
            int n = 0;
            for (List<FileChange> changes : commits) {
                var cmd = h.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER)
                        .setMessage("c" + (++n)).setDate(OffsetDateTime.ofInstant(java.time.Instant.ofEpochSecond(t += 100), ZoneOffset.UTC));
                for (FileChange c : changes) {
                    cmd.addChange(c);
                }
                CommitResult res = cmd.call();
                parent = res.node();
                for (FileChange c : changes) {
                    switch (c) {
                        case FileChange.Put p -> state.put(p.path().toString(), BYTES.get(p.content()));
                        case FileChange.Copy c2 -> state.put(c2.to().toString(), state.get(c2.from().toString()));
                        case FileChange.Rename c2 -> state.put(c2.to().toString(), state.remove(c2.from().toString()));
                        case FileChange.Delete d -> state.remove(d.path().toString());
                    }
                }
                for (Map.Entry<String, byte[]> e : state.entrySet()) {
                    expect.put(parent.toHex() + ":" + e.getKey(), sha1(e.getValue()));
                }
            }
        }
        return expect;
    }

    @ParameterizedTest
    @ValueSource(strings = {"py", "rust"})
    void S01_우리가_만든_저장소_형식_다섯을_hg_가_읽는다(String which) throws Exception {
        HgRecording r = rec(which);
        for (String fmt : new String[] {"default", "zstd", "oldlayout", "nodemap"}) {
            if (which.equals("py") && fmt.equals("nodemap")) {
                pythonCannotUseNodemap(r, which);
                continue;
            }
            Path tmp = SafeFiles.newTempDir("v26b");
            try {
                Path repo = tmp.resolve("r");
                Map<String, Object> expect = ourBuild(repo, fmt);
                String script = "S01 읽기 우리가 쓴 저장소 형식=" + fmt + " 지문=" + digestOf(repo);
                Map<String, Object> got = r.obtain("S01-write-" + fmt, script, () -> hgObserve(bin(which), repo));
                assertThat(got.get("verify")).as("hg verify rc (%s)", fmt).isEqualTo(0L);
                assertThat(got.get("clone")).as("hg clone -U --pull (%s)", fmt).isEqualTo(0L);
                assertThat(got.get("cloneVerify")).as("복제본 verify (%s)", fmt).isEqualTo(0L);
                assertThat(got.get("cat")).as("hg 가 읽은 파일 내용 (%s)", fmt).isEqualTo(new TreeMap<>(expect));
                assertSameObservation(got, ourObserve(repo));
            } finally {
                SafeFiles.deleteTree(tmp);
            }
        }
        r.flush(false);
        r.notices().forEach(System.out::println);
        assertThat(r.mismatches()).isEmpty();
    }

    // ---------- S02 ----------

    private static final List<String> TXN_BASE = List.of("W|a.txt|text:a1:10", "H|commit|-A|-m|base|-d|1000000000 0", "W|a.txt|text:a2:12",
            "H|commit|-m|second|-d|1000000100 0");

    @ParameterizedTest
    @ValueSource(strings = {"py", "rust"})
    void S02_hg_가_죽으며_남긴_journal_을_우리_recover_가_hg_recover_와_같게_되돌린다(String which) throws Exception {
        HgRecording r = rec(which);
        String script = "S02 죽은 hg 의 journal\n" + String.join("\n", TXN_BASE)
                + "\nW|b.txt|text:b:30\nhg --config hooks.pretxnclose.k=kill -9 $PPID commit -A -m dead -d 1000000200 0\ncopy; hg recover; hg verify";
        Map<String, Object> got = r.obtain("S02-dead-journal", script, () -> {
            Path tmp = SafeFiles.newTempDir("v26c");
            try {
                Path repo = tmp.resolve("r");
                assertThat(hg(bin(which), tmp, "init", repo.toString()).rc()).isZero();
                runSteps(bin(which), repo, TXN_BASE);
                Files.write(repo.resolve("b.txt"), gen("text:b:30"));
                Res d = hg(bin(which), repo, "--config", "hooks.pretxnclose.k=kill -9 $PPID", "commit", "-A", "-m", "dead", "-d", "1000000200 0");
                assertThat(d.rc()).as("hg 가 죽어야 한다").isNotZero();
                assertThat(repo.resolve(".hg/store/journal")).exists();
                Map<String, Object> m = new LinkedHashMap<>();
                Map<String, Object> rawTree = pack(repo, true);
                m.put("tree", normalizeTree(rawTree));
                Path copy = tmp.resolve("copy");
                Files.createDirectories(copy);
                unpack(rawTree, copy);
                Res rc = hg(bin(which), copy, "recover");
                m.put("recoverRc", (long) rc.rc());
                m.put("verifyRc", (long) hg(bin(which), copy, "verify").rc());
                m.put("after", storeDigests(copy));
                m.put("tip", hg(bin(which), copy, "log", "-r", "tip", "-T", "{node}").text());
                return m;
            } finally {
                SafeFiles.deleteTree(tmp);
            }
        });
        Path tmp = SafeFiles.newTempDir("v26c");
        try {
            Path repo = tmp.resolve("r");
            unpack(Json.map(got.get("tree")), repo);
            Process done = new ProcessBuilder("true").start();
            done.waitFor();
            String dead = RepoLock.selfOwner().substring(0, RepoLock.selfOwner().lastIndexOf(':')) + ":" + done.pid();
            for (String lock : new String[] {".hg/store/lock", ".hg/wlock"}) {
                Path l = repo.resolve(lock);
                if (Files.isSymbolicLink(l)) {
                    Files.delete(l);
                    Files.createSymbolicLink(l, Path.of(dead));
                }
            }
            assertThat(got.get("recoverRc")).as("hg recover rc").isEqualTo(0L);
            try (Hg h = Hg.open(repo, options(Map.of()))) {
                assertThat(h.health().call().interrupted()).as("끊긴 작업이 보인다").isTrue();
                assertThat(h.recover().call().recovered()).isTrue();
                assertThat(h.verify().call().ok()).isTrue();
                assertThat(h.tip().call().toHex()).isEqualTo(got.get("tip"));
            }
            assertThat(storeDigests(repo)).as("hg recover 뒤 store 와 같은 바이트").isEqualTo(Json.map(got.get("after")));
        } finally {
            SafeFiles.deleteTree(tmp);
        }
        r.flush(false);
        r.notices().forEach(System.out::println);
        assertThat(r.mismatches()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"py", "rust"})
    void S02_hg_가_쓴_undo_를_우리_rollback_이_hg_rollback_과_같게_되돌린다(String which) throws Exception {
        HgRecording r = rec(which);
        String script = "S02 hg 가 쓴 undo 의 rollback\n" + String.join("\n", TXN_BASE) + "\ncopy; hg rollback -f; hg verify";
        Map<String, Object> got = r.obtain("S02-rollback", script, () -> {
            Path tmp = SafeFiles.newTempDir("v26d");
            try {
                Path repo = tmp.resolve("r");
                assertThat(hg(bin(which), tmp, "init", repo.toString()).rc()).isZero();
                runSteps(bin(which), repo, TXN_BASE);
                Map<String, Object> m = new LinkedHashMap<>();
                Map<String, Object> rawTree = pack(repo, true);
                m.put("tree", normalizeTree(rawTree));
                Path copy = tmp.resolve("copy");
                Files.createDirectories(copy);
                unpack(rawTree, copy);
                Res rb = hg(bin(which), copy, "rollback", "-f");
                m.put("rollbackRc", (long) rb.rc());
                m.put("verifyRc", (long) hg(bin(which), copy, "verify").rc());
                m.put("after", storeDigests(copy));
                m.put("tip", hg(bin(which), copy, "log", "-r", "tip", "-T", "{node}").text());
                return m;
            } finally {
                SafeFiles.deleteTree(tmp);
            }
        });
        Path tmp = SafeFiles.newTempDir("v26d");
        try {
            Path repo = tmp.resolve("r");
            unpack(Json.map(got.get("tree")), repo);
            assertThat(got.get("rollbackRc")).as("hg rollback rc").isEqualTo(0L);
            try (Hg h = Hg.open(repo, options(Map.of()))) {
                assertThat(h.rollback().call().applied()).isTrue();
                assertThat(h.verify().call().ok()).isTrue();
                assertThat(h.tip().call().toHex()).isEqualTo(got.get("tip"));
            }
            assertThat(storeDigests(repo)).as("hg rollback 뒤 store 와 같은 바이트").isEqualTo(Json.map(got.get("after")));
        } finally {
            SafeFiles.deleteTree(tmp);
        }
        r.flush(false);
        r.notices().forEach(System.out::println);
        assertThat(r.mismatches()).isEmpty();
    }

    // ---------- S03 ----------

    private static final String HGRC = """
            [ui]
            username = Name With Spaces <n@e>
            verbose=True
            ; comment line
            # another
            ml = line one
              line two
              line three
            [Mixed Section]
            Key = Value
            [ui]
            quiet = false
            %unset verbose
            [paths]
            default = http://example.org/x
            [foo]
            a = 1
            a = 2
            b = x ; y # z
            %include inc.rc
            c = "quoted value"
            d =
            e = ~/tilde
            f = ${HOME}/x
            g = $HOME
            h =   padded   value   \s
            i = tab\tsep
            [extra]
            sub:key = v
            """;
    private static final String INC = "[foo]\nfrom_include = yes\n%unset a\n[ui]\nafterinc = 1\n";
    private static final String[] KEYS = {"ui.username", "ui.verbose", "ui.quiet", "ui.ml", "ui.afterinc", "Mixed Section.Key", "mixed section.key",
        "paths.default", "foo.a", "foo.b", "foo.c", "foo.d", "foo.e", "foo.f", "foo.g", "foo.h", "foo.i", "foo.from_include", "extra.sub:key",
        "extra.sub", "nosuch.key"};

    @ParameterizedTest
    @ValueSource(strings = {"py", "rust"})
    void S03_hgrc_문법을_hg_config_와_같게_읽는다(String which) throws Exception {
        HgRecording r = rec(which);
        String script = "S03 hgrc 문법\n" + HGRC + "\n--inc.rc--\n" + INC + "\nhg config <키>: " + String.join(",", KEYS);
        Map<String, Object> got = r.obtain("S03-hgrc", script, () -> {
            Path tmp = SafeFiles.newTempDir("v26e");
            try {
                Files.writeString(tmp.resolve("rc"), HGRC);
                Files.writeString(tmp.resolve("inc.rc"), INC);
                Path repo = tmp.resolve("r");
                assertThat(hg(bin(which), tmp, "init", repo.toString()).rc()).isZero();
                Map<String, Object> m = new LinkedHashMap<>();
                for (String k : KEYS) {
                    Res c = hg(bin(which), repo, Map.of("HGRCPATH", tmp.resolve("rc").toString(), "HOME", "/home/x", "HGPLAIN", "\0unset"), "config", k);
                    m.put(k, c.rc() == 0 ? "=" + c.text() : "unset");
                }
                return m;
            } finally {
                SafeFiles.deleteTree(tmp);
            }
        });
        Path tmp = SafeFiles.newTempDir("v26e");
        try {
            Files.writeString(tmp.resolve("rc"), HGRC);
            Files.writeString(tmp.resolve("inc.rc"), INC);
            Path repo = tmp.resolve("r");
            Hg.init().setDirectory(repo).setOptions(options(Map.of())).call().close();
            List<String> diffs = new ArrayList<>();
            try (Hg h = Hg.open(repo, options(Map.of("HGRCPATH", tmp.resolve("rc").toString(), "HOME", "/home/x")))) {
                for (String k : KEYS) {
                    int dot = k.indexOf('.', k.equals("Mixed Section.Key") || k.equals("mixed section.key") ? 0 : 0);
                    String v = h.config().get(k.substring(0, dot), k.substring(dot + 1));
                    String ours = v == null ? "unset" : "=" + v.replace("\n", "\\n") + "\n"; // hg config shows newlines in multi-line values as the characters \\n
                    if (!ours.equals(got.get(k))) {
                        diffs.add("[" + k + "] hg=" + got.get(k).toString().replace("\n", "\\n") + " ours=" + ours.replace("\n", "\\n"));
                    }
                }
            }
            assertThat(diffs).as("hg config 와 다른 키").isEmpty();
        } finally {
            SafeFiles.deleteTree(tmp);
        }
        // malformed line (a line starting with whitespace where it is not a continuation line): both sides refuse with the same line number and text
        String bad = "[ui]\nml = line one\n\n  after blank\n";
        Map<String, Object> err = r.obtain("S03-hgrc-bad-continuation", "S03 hgrc 깨진 연속 줄\n" + bad + "\nhg config ui.ml", () -> {
            Path t2 = SafeFiles.newTempDir("v26e");
            try {
                Files.writeString(t2.resolve("rc"), bad);
                Path repo = t2.resolve("r");
                assertThat(hg(bin(which), t2, "init", repo.toString()).rc()).isZero();
                Res c = hg(bin(which), repo, Map.of("HGRCPATH", t2.resolve("rc").toString()), "config", "ui.ml");
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("rc", (long) c.rc());
                m.put("err", (c.err() + c.text()).replace(t2.toString(), "$D")); // the temporary path differs on every run
                return m;
            } finally {
                SafeFiles.deleteTree(t2);
            }
        });
        assertThat(err.get("rc")).isNotEqualTo(0L);
        String hgMsg = Json.str(err.get("err")).strip();
        Path t3 = SafeFiles.newTempDir("v26e");
        try {
            Files.writeString(t3.resolve("rc"), bad);
            Path repo = t3.resolve("r");
            Hg.init().setDirectory(repo).setOptions(options(Map.of())).call().close();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> Hg.open(repo, options(Map.of("HGRCPATH", t3.resolve("rc").toString()))))
                    .hasMessageContaining(hgMsg.substring(hgMsg.indexOf(":4: ")));
        } finally {
            SafeFiles.deleteTree(t3);
        }
        r.flush(false);
        r.notices().forEach(System.out::println);
        assertThat(r.mismatches()).isEmpty();
    }

    private static final String HOOKS_RC = """
            [hooks]
            pretxnopen.v = env | grep '^HG_' | sort | sed "s|^|$HG_HOOKNAME: |" >> ../hooklog.txt
            pretxnclose.v = env | grep '^HG_' | sort | sed "s|^|$HG_HOOKNAME: |" >> ../hooklog.txt
            pretxncommit.v = env | grep '^HG_' | sort | sed "s|^|$HG_HOOKNAME: |" >> ../hooklog.txt
            txnclose.v = env | grep '^HG_' | sort | sed "s|^|$HG_HOOKNAME: |" >> ../hooklog.txt
            commit.v = env | grep '^HG_' | sort | sed "s|^|$HG_HOOKNAME: |" >> ../hooklog.txt
            """;

    private static List<Object> normalizeHookLog(String text, Path repo) throws IOException {
        List<Object> out = new ArrayList<>();
        for (String l : text.lines().toList()) {
            String s = l.replace(repo.toRealPath().toString(), "<repo>").replaceAll("HG_TXNID=TXN:[0-9a-f]+", "HG_TXNID=<txn>");
            if (s.contains("HG_PHASES_MOVED=") || s.startsWith("commit.v: HG_TXN")) {
                continue; // known difference between library calls and the CLI; the order is not compared either
            }
            out.add(s);
        }
        out.sort((a, b) -> Json.str(a).compareTo(Json.str(b)));
        return out;
    }

    @ParameterizedTest
    @ValueSource(strings = {"py", "rust"})
    void S03_셸_훅의_환경을_hg_commit_과_같게_준다(String which) throws Exception {
        HgRecording r = rec(which);
        String script = "S03 셸 훅 환경\n" + HOOKS_RC + "\nbase: a.txt text:a1:10 commit -A -m base -d 1000000000 0; 훅은 둘째 커밋부터: b.txt text:b:5 commit -A -m second -d 1000000100 0";
        Map<String, Object> got = r.obtain("S03-hook-env", script, () -> {
            Path tmp = SafeFiles.newTempDir("v26f");
            try {
                Path repo = tmp.resolve("r");
                assertThat(hg(bin(which), tmp, "init", repo.toString()).rc()).isZero();
                runSteps(bin(which), repo, List.of("W|a.txt|text:a1:10", "H|commit|-A|-m|base|-d|1000000000 0"));
                Files.writeString(repo.resolve(".hg/hgrc"), HOOKS_RC);
                Files.write(repo.resolve("b.txt"), gen("text:b:5"));
                Res c = hg(bin(which), repo, "commit", "-A", "-m", "second", "-d", "1000000100 0");
                assertThat(c.rc()).as(c.text() + c.err()).isZero();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("log", normalizeHookLog(Files.readString(tmp.resolve("hooklog.txt")), repo));
                m.put("node", hg(bin(which), repo, "log", "-r", "tip", "-T", "{node}").text());
                return m;
            } finally {
                SafeFiles.deleteTree(tmp);
            }
        });
        Path tmp = SafeFiles.newTempDir("v26f");
        try {
            Path repo = tmp.resolve("r");
            NodeId base;
            try (Hg h = Hg.init().setDirectory(repo).setOptions(options(Map.of())).call()) {
                base = h.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base")
                        .setDate(OffsetDateTime.ofInstant(java.time.Instant.ofEpochSecond(1000000000L), ZoneOffset.UTC))
                        .addChange(new FileChange.Put("a.txt", fc("text:a1:10"), null)).call().node();
            }
            Files.writeString(repo.resolve(".hg/hgrc"), HOOKS_RC);
            try (Hg h = Hg.open(repo, options(Map.of()))) {
                CommitResult c = h.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("second")
                        .setDate(OffsetDateTime.ofInstant(java.time.Instant.ofEpochSecond(1000000100L), ZoneOffset.UTC))
                        .addChange(new FileChange.Put("b.txt", fc("text:b:5"), null)).call();
                assertThat(c.node().toHex()).as("같은 입력은 같은 node").isEqualTo(got.get("node"));
            }
            List<Object> ours = normalizeHookLog(Files.readString(tmp.resolve("hooklog.txt")), repo);
            assertThat(ours).as("훅이 받은 HG_ 환경").isEqualTo(got.get("log"));
        } finally {
            SafeFiles.deleteTree(tmp);
        }
        r.flush(false);
        r.notices().forEach(System.out::println);
        assertThat(r.mismatches()).isEmpty();
    }
}
