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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.commit.CommitRequests.BookmarkExpectation;
import io.github.search5.hg4j.internal.commit.CommitRequests.Change;
import io.github.search5.hg4j.internal.commit.CommitRequests.Parent;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.txn.Rollback;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Replays the S14 reference vectors (commit, tag, tagfuzz, hooks, dec, secret, review). The real hg reads each repository produced by
 * the library through {@code verify}, {@code log}, {@code bookmarks} and {@code tags}, and the output must equal the reference
 * (black box). The test also checks the hook log, leftover files, that a refused request leaves the repository unchanged, and that
 * {@code rollback} restores the previous state. Skipped without hg.
 */
@Order(1)
@Tag("slow") // Replaying the vectors takes minutes per class; the slowTest task collects such classes and runs them in parallel
class S14VectorTest {
    private static final String ZERO = "0".repeat(40);
    @Test
    void commit_정답() throws Exception {
        replay("commit.json.xz", "repos.tar.xz");
    }

    @Test
    void tag_정답() throws Exception {
        replay("tag.json.xz", "repos.tar.xz");
    }

    @Test
    void tagfuzz_정답() throws Exception {
        replay("tagfuzz.json.xz", "repos.tar.xz");
    }

    @Test
    void hooks_정답() throws Exception {
        replay("hooks.json.xz", "repos.tar.xz");
    }

    @Test
    void dec_정답() throws Exception {
        replay("dec.json.xz", "dec-repos.tar.xz");
    }

    @Test
    void secret_정답() throws Exception {
        replay("secret.json.xz", "secret-repos.tar.xz");
    }

    @Test
    void review_정답() throws Exception {
        replay("review.json.xz", "review-repos.tar.xz");
    }

    private static void replay(String file, String repos) throws Exception {
        Assumptions.assumeTrue(TestHg.available(), "실제 hg 가 없다");
        List<Object> cases = Json.list(Vectors.json("S14", file));
        var bundle = Vectors.bundle("S14", repos);
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : cases) {
            Map<String, Object> c = Json.map(o);
            String id = Json.str(c.get("id"));
            String only = System.getenv("S14_ONLY");
            if (only != null && !id.contains(only)) {
                continue;
            }
            total++;
            Path work = bundle.freshCopy(Json.str(c.get("repo")));
            try {
                String problem = one(c, work.resolve(Json.str(c.get("repo"))));
                if (problem != null) {
                    failures.add(id + ": " + problem);
                }
            } catch (Throwable t) {
                failures.add(id + ": 예외 " + t);
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        assertThat(total).isGreaterThan(0);
        assertThat(failures).as("%s 정답 %d건 중 실패 %d", file, total, failures.size()).isEmpty();
    }

    private static boolean violatesExtraRule(Map<String, Object> c) {
        if (!(c.get("extra") instanceof Map)) {
            return false;
        }
        for (Map.Entry<String, Object> e : Json.map(c.get("extra")).entrySet()) {
            String k = e.getKey();
            if (k.isEmpty() || k.indexOf(':') >= 0 || k.indexOf('\0') >= 0 || k.indexOf('\n') >= 0 || Json.str(e.getValue()).indexOf('\0') >= 0) {
                return true;
            }
        }
        return false;
    }

    private static byte[] b(Object s) {
        return Json.str(s).getBytes(StandardCharsets.UTF_8);
    }

    private static Parent parentOf(Object spec) {
        if (spec == null) {
            return new Parent.None();
        }
        Map<String, Object> m = Json.map(spec);
        if (m.containsKey("null")) {
            return new Parent.Null();
        }
        if (m.containsKey("node")) {
            return new Parent.Node(Json.str(m.get("node")));
        }
        if (m.containsKey("rev")) {
            return new Parent.Rev(Json.num(m.get("rev")));
        }
        if (m.containsKey("bookmark")) {
            return new Parent.Bookmark(b(m.get("bookmark")));
        }
        return new Parent.Branch(b(m.get("branch")));
    }

    private static void common(CommitRequests.Common r, Map<String, Object> c) {
        r.parent = parentOf(c.get("parent"));
        r.bookmark = c.get("bookmark") == null ? null : b(c.get("bookmark"));
        String ep = (String) c.get("expect_parent");
        r.expectedParentHex = ep == null ? null : ep;
        String eb = (String) c.get("expect_bookmark");
        r.expectedBookmark = eb == null ? new BookmarkExpectation.Unchecked()
                : eb.equals(ZERO) ? new BookmarkExpectation.Absent() : new BookmarkExpectation.At(eb);
        r.user = b(c.get("user"));
        r.time = Json.num(c.get("time"));
        r.tz = (int) Json.num(c.get("tz"));
        r.message = c.get("message") == null ? null : b(c.get("message"));
        r.phase = (String) c.get("phase");
        r.includeSecret = Boolean.TRUE.equals(c.get("with_secret"));
    }

    private static FileContent content(Map<String, Object> op) {
        if (op.containsKey("gen")) {
            List<Object> g = Json.list(op.get("gen"));
            long size = Json.num(g.get(0));
            byte v = (byte) Json.num(g.get(1));
            return () -> new java.io.InputStream() {
                long left = size;

                @Override
                public int read() {
                    return left-- > 0 ? v & 0xff : -1;
                }
            };
        }
        if (op.containsKey("data")) {
            return FileContent.of(Base64.getDecoder().decode(Json.str(op.get("data"))));
        }
        return null;
    }

    private static Change changeOf(Map<String, Object> op) {
        String k = Json.str(op.get("k"));
        char mode = op.containsKey("mode") ? Json.str(op.get("mode")).charAt(0) : '-';
        return switch (k) {
            case "put" -> new Change.Put(b(op.get("path")), content(op), mode);
            case "rm" -> new Change.Delete(b(op.get("path")));
            case "mv" -> new Change.Rename(b(op.get("src")), b(op.get("path")), content(op), mode);
            default -> new Change.Copy(b(op.get("src")), b(op.get("path")), content(op), mode);
        };
    }

    static String kindName(Throwable t) {
        HgErrorKind k = null;
        if (t instanceof CommitException e) {
            k = e.kind();
        } else if (t instanceof TxnException e) {
            k = e.kind();
        } else if (t instanceof io.github.search5.hg4j.internal.error.RepoFormatException e) {
            k = e.kind();
        }
        return k == null ? t.toString() : k.name().replace("_", "").toLowerCase();
    }

    private static String one(Map<String, Object> c, Path repo) throws Exception {
        List<Object> config = Json.list(c.get("config"));
        if (!config.isEmpty()) {
            StringBuilder sb = new StringBuilder("\n");
            config.forEach(l -> sb.append(Json.str(l)).append('\n'));
            Files.writeString(repo.resolve(".hg/hgrc"), sb.toString(), java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        }
        Map<String, String> before = digest(repo);
        String viewBefore = c.get("refuse") == null ? view(repo) : null;
        HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin", "LC_ALL", "C.UTF-8")).build();
        OpenRepo open = OpenRepo.open(repo, env);
        Throwable thrown = null;
        CommitRequests.Outcome out = null;
        try {
            if (Json.str(c.get("op")).equals("commit")) {
                CommitRequests.Commit r = new CommitRequests.Commit();
                common(r, c);
                r.branch = c.get("branch") == null ? null : b(c.get("branch"));
                r.close = Boolean.TRUE.equals(c.get("close"));
                r.allowEmpty = Boolean.TRUE.equals(c.get("allow_empty"));
                r.forceBranch = Boolean.TRUE.equals(c.get("force_branch"));
                List<CommitRequests.ExtraItem> ex = new ArrayList<>();
                Json.map(c.get("extra")).forEach((k, v) -> ex.add(new CommitRequests.ExtraItem(k.getBytes(StandardCharsets.UTF_8), b(v))));
                r.extra = ex;
                List<Change> ch = new ArrayList<>();
                for (Object op : Json.list(c.get("ops"))) {
                    ch.add(changeOf(Json.map(op)));
                }
                r.changes = ch;
                out = CommitEngine.commit(open, r);
            } else {
                CommitRequests.Tag r = new CommitRequests.Tag();
                common(r, c);
                List<byte[]> names = new ArrayList<>();
                Json.list(c.get("names")).forEach(n -> names.add(b(n)));
                r.names = names;
                r.targetHex = (String) c.get("target");
                r.remove = Boolean.TRUE.equals(c.get("remove"));
                r.force = Boolean.TRUE.equals(c.get("force"));
                out = CommitEngine.tag(open, r);
            }
        } catch (IOException | RuntimeException e) {
            thrown = e;
        } finally {
            open.close();
        }
        // The repository root must contain only {@code .hg}, and no leftover files may remain
        try (var s = Files.list(repo)) {
            List<String> top = s.map(p -> p.getFileName().toString()).sorted().toList();
            if (!top.equals(List.of(".hg"))) {
                return "저장소 루트에 .hg 말고 생김: " + top;
            }
        }
        String left = leftovers(repo);
        if (left != null) {
            return "남은 파일 " + left;
        }
        if (c.get("refuse") == null && violatesExtraRule(c)) {
            // S17 D-17: a key with NUL or a newline, or a value with NUL, is refused when the library makes the changeset (the answer
            // of hg accepts it, S01 F-50); nothing may change
            if (thrown == null) {
                return "extra 규칙(D-17)을 어기는데 성공 " + out.nodeHex();
            }
            if (!String.valueOf(thrown.getMessage()).contains("invalid extra")) {
                return "extra 거절 문구 기대 invalid extra 실제 " + thrown;
            }
            return digest(repo).equals(before) ? null : "거절했는데 저장소가 바뀜 " + diff(before, digest(repo));
        }
        if (c.get("refuse") != null) {
            String want = Json.str(c.get("refuse"));
            if (thrown == null) {
                return "거절 " + want + " 해야 하는데 성공 " + out.nodeHex();
            }
            if (!kindName(thrown).equals(want)) {
                return "거절 종류 기대 " + want + " 실제 " + kindName(thrown) + " (" + thrown.getMessage() + ")";
            }
            if ("review".equals(c.get("group")) && Files.exists(repo.resolve(".hg/hooklog"))) {
                return "입력 검사로 거절한 요청에 훅이 돌았다";
            }
            return digest(repo).equals(before) ? null : "거절했는데 저장소가 바뀜 " + diff(before, digest(repo));
        }
        if (thrown != null) {
            return "실패: " + thrown + (thrown.getCause() != null ? " / " + thrown.getCause() : "");
        }
        Map<String, Object> want = Json.map(c.get("expect"));
        if (!out.nodeHex().equals(Json.str(want.get("node")))) {
            return "node 기대 " + want.get("node") + " 실제 " + out.nodeHex();
        }
        String objects = objectProblem(repo, want);
        if (objects != null) {
            return objects;
        }
        Path log = repo.resolve(".hg/hooklog");
        List<String> hooks = Files.exists(log) ? Files.readAllLines(log) : List.of();
        if (want.containsKey("hooks")) {
            List<String> wh = Json.list(want.get("hooks")).stream().map(Json::str).toList();
            if (!hooks.equals(wh)) {
                return "훅 기대 " + wh + " 실제 " + hooks;
            }
        }
        String phase = hg(repo, "log", "-r", out.nodeHex(), "-T", "{phase}");
        if (!phase.equals(Json.str(want.get("phase")))) {
            return "phase 기대 " + want.get("phase") + " 실제 " + phase;
        }
        Map<String, String> marks = table(repo, "bookmarks", "{bookmark}\t{node}\n");
        if (!marks.equals(strMap(want.get("bookmarks")))) {
            return "bookmarks 기대 " + want.get("bookmarks") + " 실제 " + marks;
        }
        Map<String, String> tags = table(repo, "tags", "{tag}\t{node}\n");
        if (!tags.equals(strMap(want.get("tags")))) {
            return "tags 기대 " + want.get("tags") + " 실제 " + tags;
        }
        if (want.containsKey("hgtags")) {
            String got = HexFormat.of().formatHex(hgBytes(repo, "cat", "-r", out.nodeHex(), ".hgtags"));
            if (!got.equals(Json.str(want.get("hgtags")))) {
                return ".hgtags 다름 " + new String(HexFormat.of().parseHex(got), StandardCharsets.UTF_8);
            }
        }
        if (want.containsKey("message")) {
            String m = hg(repo, "log", "-r", out.nodeHex(), "-T", "{desc}");
            if (!m.equals(Json.str(want.get("message")))) {
                return "설명 기대 " + want.get("message") + " 실제 " + m;
            }
        }
        if (!"tagfuzz".equals(c.get("group"))) {
            TestHg.Out v = TestHg.run(repo, "verify", "-q");
            if (v.rc() != 0) {
                return "hg verify: " + v.out();
            }
            if (!out.alreadyExisted() || !view(repo).equals(viewBefore)) {
                RepoLayoutHolder.rollback(repo);
            }
            if (!view(repo).equals(viewBefore)) {
                return "rollback 으로 되돌아오지 않음";
            }
            TestHg.Out v2 = TestHg.run(repo, "verify", "-q");
            if (v2.rc() != 0) {
                return "rollback 뒤 hg verify: " + v2.out();
            }
        }
        return null;
    }

    /** Compares the expected {@code lfs} and {@code largefiles} lists (names of the stored objects) with the object directories in the repository (S14 C-42, C-44). */
    private static String objectProblem(Path repo, Map<String, Object> want) throws IOException {
        if (want.containsKey("lfs")) {
            List<String> got = new ArrayList<>();
            Path base = repo.resolve(".hg/store/lfs/objects");
            if (Files.isDirectory(base)) {
                try (var s = Files.walk(base)) {
                    for (Path p : (Iterable<Path>) s::iterator) {
                        if (Files.isRegularFile(p)) {
                            got.add(p.getParent().getFileName() + p.getFileName().toString());
                        }
                    }
                }
            }
            got.sort(null);
            List<String> exp = Json.list(want.get("lfs")).stream().map(Json::str).sorted().toList();
            if (!got.equals(exp)) {
                return "LFS 객체 기대 " + exp + " 실제 " + got;
            }
        }
        if (want.containsKey("largefiles")) {
            List<String> got = new ArrayList<>();
            Path base = repo.resolve(".hg/largefiles");
            if (Files.isDirectory(base)) {
                try (var s = Files.list(base)) {
                    for (Path p : (Iterable<Path>) s::iterator) {
                        if (p.getFileName().toString().matches("[0-9a-f]{40}")) {
                            got.add(p.getFileName().toString());
                        }
                    }
                }
            }
            got.sort(null);
            List<String> exp = Json.list(want.get("largefiles")).stream().map(Json::str).sorted().toList();
            if (!got.equals(exp)) {
                return "largefiles 객체 기대 " + exp + " 실제 " + got;
            }
        }
        return null;
    }

    private static final class RepoLayoutHolder {
        static void rollback(Path repo) throws IOException {
            Rollback.rollback(io.github.search5.hg4j.internal.store.RepoLayout.open(repo), 0, false);
        }
    }

    private static Map<String, String> strMap(Object o) {
        Map<String, String> m = new TreeMap<>();
        Json.map(o).forEach((k, v) -> m.put(k, Json.str(v)));
        return m;
    }

    private static String hg(Path repo, String... args) throws Exception {
        return TestHg.run(repo, args).out();
    }

    private static byte[] hgBytes(Path repo, String... args) throws Exception {
        return TestHg.run(repo, args).out().getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, String> table(Path repo, String cmd, String template) throws Exception {
        Map<String, String> got = new TreeMap<>();
        for (String line : hg(repo, cmd, "-T", template).split("\n")) {
            int tab = line.lastIndexOf('\t');
            if (tab >= 0) {
                got.put(line.substring(0, tab), line.substring(tab + 1));
            }
        }
        got.remove("tip");
        return got;
    }

    private static String view(Path repo) throws Exception {
        return hg(repo, "--hidden", "log", "-r", "all()", "-T", "{node} {phase}\n") + "|" + hg(repo, "bookmarks", "-T", "{bookmark} {node}\n")
                + "|" + hg(repo, "tags", "-T", "{tag} {node}\n");
    }

    private static Map<String, String> digest(Path repo) throws Exception {
        Map<String, String> out = new TreeMap<>();
        Path hgDir = repo.resolve(".hg");
        try (var s = Files.walk(hgDir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = repo.relativize(p).toString();
                if (!Files.isRegularFile(p) || Files.isSymbolicLink(p) || rel.matches(".*(^|/)(w?cache)/.*|.*lock$|.*(^|/)undo[^/]*$|.*hooklog$|.*/lfs/.*|.*/largefiles/.*|.*dirstate.*")) {
                    continue;
                }
                byte[] data = Files.readAllBytes(p);
                if (data.length > 0) {
                    out.put(rel, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(data)));
                }
            }
        }
        return out;
    }

    private static String diff(Map<String, String> a, Map<String, String> b) {
        Set<String> k = new java.util.TreeSet<>(a.keySet());
        k.addAll(b.keySet());
        List<String> d = new ArrayList<>();
        for (String x : k) {
            if (!java.util.Objects.equals(a.get(x), b.get(x))) {
                d.add(x);
            }
        }
        return d.toString();
    }

    private static String leftovers(Path repo) throws IOException {
        try (var s = Files.walk(repo.resolve(".hg"))) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = repo.relativize(p).toString();
                if (rel.matches("^\\.hg/w?cache(/.*)?$")) {
                    continue;
                }
                if (Files.isDirectory(p)) {
                    continue;
                }
                if (rel.matches(".*(^|/)journal.*|.*(^|/)w?lock$|.*\\.pending$|.*\\.i\\.a$|.*\\.tmp$|.*(^|/)tmp[^/]*$") || Files.isSymbolicLink(p)) {
                    return rel;
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unused")
    private static final Map<String, Object> UNUSED = new LinkedHashMap<>();

    @SuppressWarnings("unused")
    private static void unusedSafeFiles() throws IOException {
        SafeFiles.root();
    }
}
