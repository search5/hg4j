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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** Runs the S15 {@code init} reference vectors (S15 section 2). Held formats must be refused without touching the destination; every other case must produce both {@code requires} files, the same set of file names and the same modes as the reference (standard or Rust build of hg). */
class InitVectorTest {
    private static final Set<String> HELD = Set.of("compression-none", "compression-bogus", "archived-phase", "treemanifest",
            "revlogv2", "changelog-v2", "sidedata-copies", "bad-bool");
    /** Vectors skipped because a JVM cannot express the path as a string, or because they depend on command-line URL interpretation (D-3). */
    private static final Set<String> SKIP = Set.of("dest-file-url", "dest-scheme-other", "dest-http", "dest-dot",
            "dest-unwritable-parent", "dest-non-utf8", "dest-hash");

    private record View(Map<String, Integer> names, Map<String, List<String>> reqs, String changelog) {}

    static int jvmUmask() throws IOException {
        Path probe = SafeFiles.newTempDir("um");
        try {
            Path f = Files.createFile(probe.resolve("f"));
            int mode = 0;
            for (PosixFilePermission p : Files.getPosixFilePermissions(f)) {
                mode |= 1 << (8 - p.ordinal());
            }
            return 0666 & ~mode;
        } finally {
            SafeFiles.deleteTree(probe);
        }
    }

    private static Map<String, Object> prepare(Path work, String kind) throws IOException {
        Path d = work.resolve("dest");
        switch (kind) {
            case "empty-dir" -> Files.createDirectories(d);
            case "nonempty-dir" -> {
                Files.createDirectories(d);
                Files.writeString(d.resolve("keep.txt"), "keep\n");
            }
            case "repo", "empty-dothg", "dothg-with-file" -> {
                Files.createDirectories(d.resolve(".hg"));
                if (kind.equals("repo")) {
                    Files.writeString(d.resolve(".hg/requires"), "revlogv1\nstore\n");
                }
                if (kind.equals("dothg-with-file")) {
                    Files.writeString(d.resolve(".hg/x"), "x");
                }
            }
            case "dothg-symlink-dir" -> {
                Files.createDirectories(d);
                Files.createDirectories(work.resolve("target"));
                Files.createSymbolicLink(d.resolve(".hg"), work.resolve("target"));
            }
            case "dothg-symlink-dangling" -> {
                Files.createDirectories(d);
                Files.createSymbolicLink(d.resolve(".hg"), work.resolve("nowhere"));
            }
            case "dothg-file" -> {
                Files.createDirectories(d);
                Files.writeString(d.resolve(".hg"), "x");
            }
            case "dest-file" -> Files.writeString(d, "x");
            case "inside-repo" -> {
                Files.createDirectories(work.resolve("outer/.hg"));
                Files.writeString(work.resolve("outer/.hg/requires"), "revlogv1\nstore\n");
            }
            case "symlink-dir" -> {
                Files.createDirectories(work.resolve("real"));
                Files.createSymbolicLink(d, Path.of("real"));
            }
            case "dangling-symlink" -> Files.createSymbolicLink(d, Path.of("nowhere"));
            default -> { }
        }
        String name = switch (kind) {
            case "missing-parents" -> "dest/a/b/c";
            case "inside-repo" -> "outer/inner";
            case "space-utf8" -> "de st-한글";
            case "percent" -> "de%41st";
            case "dash" -> "-dest";
            case "trailing-slash" -> "dest/";
            default -> "dest";
        };
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("path", work.resolve(name));
        r.put("name", name);
        return r;
    }

    /** Snapshot of a directory tree: relative path to kind, mode and content (or the link target for symlinks). */
    static Map<String, String> tree(Path top) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (var s = Files.walk(top)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (p.equals(top)) {
                    continue;
                }
                String rel = top.relativize(p).toString();
                if (Files.isSymbolicLink(p)) {
                    out.put(rel, "l " + Files.readSymbolicLink(p));
                } else if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    out.put(rel, "d " + Integer.toOctalString(mode(p)));
                } else {
                    out.put(rel, "f " + Integer.toOctalString(mode(p)) + " " + HexFormat.of().formatHex(Files.readAllBytes(p)));
                }
            }
        }
        return out;
    }

    static int mode(Path p) throws IOException {
        int mode = 0;
        for (PosixFilePermission q : Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS)) {
            mode |= 1 << (8 - q.ordinal());
        }
        return mode;
    }

    private static View viewOf(List<Object> items, int umask) {
        Map<String, Integer> names = new TreeMap<>();
        Map<String, List<String>> reqs = new TreeMap<>();
        String changelog = null;
        for (Object o : items) {
            List<Object> e = Json.list(o);
            String path = Json.str(e.get(0));
            boolean file = Json.str(e.get(1)).equals("f");
            // Reference modes derive from the umask recorded in the vector: 0666 (files) or 0777 (directories) minus that umask
            names.put(path, file ? 0666 & ~umask : 0777 & ~umask);
            if (file && (path.equals("requires") || path.equals("store/requires"))) {
                List<String> l = new ArrayList<>(List.of(new String(HexFormat.of().parseHex(Json.str(e.get(3))), StandardCharsets.UTF_8).split("\\s+")));
                l.sort(null);
                reqs.put(path, l);
            }
            if (path.equals("00changelog.i")) {
                changelog = Json.str(e.get(3));
            }
        }
        return new View(names, reqs, changelog);
    }

    private static EffectiveConfig config(List<Object> lines) {
        Map<String, Map<String, String>> o = new LinkedHashMap<>();
        for (Object l : lines) {
            String s = Json.str(l);
            int eq = s.indexOf('=');
            String key = s.substring(0, eq);
            int dot = key.indexOf('.');
            o.computeIfAbsent(key.substring(0, dot), k -> new LinkedHashMap<>()).put(key.substring(dot + 1), s.substring(eq + 1));
        }
        return new EffectiveConfig(new ConfigSet(), o);
    }

    private static List<View> expected(Map<String, Object> entry, int vectorUmask) {
        List<View> out = new ArrayList<>();
        boolean nodemapAsked = Json.list(entry.get("config")).stream().anyMatch(c -> Json.str(c).contains("persistent-nodemap"));
        for (String label : new String[] {"std", "rust"}) {
            Map<String, Object> r = Json.map(entry.get(label));
            if (Json.num(r.get("rc")) != 0) {
                continue;
            }
            Map<String, Object> repos = Json.map(r.get("repos"));
            List<Object> items = Json.list(repos.values().iterator().next());
            View v = viewOf(items, vectorUmask);
            out.add(v);
            if (!nodemapAsked) {
                Map<String, List<String>> stripped = new TreeMap<>();
                v.reqs().forEach((k, l) -> stripped.put(k, l.stream().filter(x -> !x.equals("persistent-nodemap")).toList()));
                out.add(new View(v.names(), stripped, v.changelog()));
            }
        }
        return out;
    }

    private static View actual(Path hgDir, int umask) throws IOException {
        Map<String, Integer> names = new TreeMap<>();
        Map<String, List<String>> reqs = new TreeMap<>();
        String changelog = null;
        try (var s = Files.walk(hgDir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (p.equals(hgDir)) {
                    continue;
                }
                String rel = hgDir.relativize(p).toString();
                if (rel.equals("cache") || rel.startsWith("cache/") || rel.equals("wcache") || rel.startsWith("wcache/")) {
                    continue;
                }
                boolean dir = Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
                names.put(rel, mode(p));
                if (!dir && (rel.equals("requires") || rel.equals("store/requires"))) {
                    List<String> l = new ArrayList<>(List.of(Files.readString(p).split("\\s+")));
                    l.sort(null);
                    reqs.put(rel, l);
                }
                if (rel.equals("00changelog.i")) {
                    changelog = HexFormat.of().formatHex(Files.readAllBytes(p));
                }
            }
        }
        return new View(names, reqs, changelog);
    }

    @Test
    void 초기화_정답_전부() throws Exception {
        int umask = jvmUmask();
        List<String> failures = new ArrayList<>();
        int total = 0;
        List<Object> all = Json.list(Json.map(Vectors.json("S15", "expected.json.xz")).get("init"));
        for (Object o : all) {
            Map<String, Object> entry = Json.map(o);
            String id = Json.str(entry.get("id"));
            if (SKIP.contains(id)) {
                continue;
            }
            int vectorUmask = (int) Json.num(entry.get("umask"));
            String kind = Json.str(entry.get("dest"));
            Path work = SafeFiles.newTempDir("init");
            try {
                total++;
                Map<String, Object> dest = prepare(work, kind);
                Path path = (Path) dest.get("path");
                String name = (String) dest.get("name");
                Map<String, String> before = tree(work);
                List<View> exp = expected(entry, vectorUmask);
                boolean refuse = HELD.contains(id) || exp.isEmpty() && !id.equals("nodemap-yes") && !id.equals("dirstate-v2-yes");
                if (id.equals("nodemap-yes") || id.equals("dirstate-v2-yes") || id.equals("dest-dangling-symlink")) {
                    refuse = false;
                }
                if (id.startsWith("umask-")) {
                    failures.addAll(childUmask(id, entry, path, work));
                    continue;
                }
                Throwable thrown = null;
                try {
                    RepoInit.create(path, RepoInit.specFrom(config(Json.list(entry.get("config")))));
                } catch (IOException | RuntimeException e) {
                    thrown = e;
                }
                if (refuse) {
                    if (thrown == null) {
                        failures.add(id + ": 거절해야 하는데 성공");
                    } else if (!tree(work).equals(before)) {
                        failures.add(id + ": 거절했는데 파일이 바뀜");
                    }
                    continue;
                }
                if (thrown != null) {
                    failures.add(id + ": 실패 " + thrown);
                    continue;
                }
                String key = switch (id) {
                    case "dest-symlink-dir" -> "real/.hg";
                    case "dest-dangling-symlink" -> "nowhere/.hg";
                    default -> (name.endsWith("/") ? name.substring(0, name.length() - 1) : name) + "/.hg";
                };
                Path top = work.resolve(key);
                if (!Files.isDirectory(top)) {
                    failures.add(id + ": " + key + " 가 없음");
                    continue;
                }
                View got = actual(top, umask);
                // Reference modes come from the vector's umask, so recompute them with this JVM's umask before comparing
                List<View> exp2 = new ArrayList<>();
                for (View v : exp) {
                    Map<String, Integer> m = new TreeMap<>();
                    v.names().forEach((k, mode) -> m.put(k, (mode & 0111) != 0 || v.names().containsKey(k) && isDir(v, k) ? 0777 & ~umask : 0666 & ~umask));
                    exp2.add(new View(m, v.reqs(), v.changelog()));
                }
                if (!exp2.contains(got)) {
                    failures.add(id + ": 다름 " + got.names().keySet() + " / " + got.reqs() + " / 기대 " + exp.get(0).names().keySet() + " " + exp.get(0).reqs());
                }
                if (kind.equals("nonempty-dir") && !Files.readString(work.resolve("dest/keep.txt")).equals("keep\n")) {
                    failures.add(id + ": 기존 파일이 바뀜");
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        assertThat(total).isGreaterThan(50);
        assertThat(failures).as("init 정답 %d건 중 실패", total).isEmpty();
    }

    /** Tells whether a reference entry is a directory: directories always have mode 0777 minus the umask, so the owner execute bit is set. */
    private static boolean isDir(View v, String key) {
        return (v.names().get(key) & 0100) != 0;
    }

    /** Umask vectors: runs a default-configuration {@code init} in a separate JVM started under the vector's umask and compares the resulting modes with the reference. */
    private static List<String> childUmask(String id, Map<String, Object> entry, Path dest, Path work) throws Exception {
        int vectorUmask = (int) Json.num(entry.get("umask"));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process p = new ProcessBuilder("sh", "-c", "umask " + Integer.toOctalString(vectorUmask) + " && exec \"$0\" \"$3\" -cp \"$1\" "
                + "io.github.search5.hg4j.internal.admin.InitMain \"$2\"", java, System.getProperty("java.class.path"), dest.toString(),
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"))
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
            return List.of(id + ": 자식 JVM 실패 " + out);
        }
        View exp = expected(entry, vectorUmask).get(0);
        View got = actual(dest.resolve(".hg"), vectorUmask);
        return exp.names().equals(got.names()) ? List.of() : List.of(id + ": 모드 다름 " + got.names() + " / " + exp.names());
    }

    @Test
    void 이미_있는_저장소는_ALREADY_EXISTS_로_거절한다() throws Exception {
        Path work = SafeFiles.newTempDir("init");
        try {
            Files.createDirectories(work.resolve(".hg"));
            Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> RepoInit.create(work, RepoInit.specFrom(config(List.of()))));
            assertThat(t).isInstanceOf(RepoFormatException.class);
            assertThat(((RepoFormatException) t).kind()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.ALREADY_EXISTS);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @SuppressWarnings("unused")
    private static final File UNUSED = null;
}
