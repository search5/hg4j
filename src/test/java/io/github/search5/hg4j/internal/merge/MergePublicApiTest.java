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

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.ConflictedFile;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.model.MergedFile;
import io.github.search5.hg4j.model.TreeMergeResult;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.Vectors;

/** Tests that wire the public API (treeMerge, merge, squash, graft, setDryRun) to the golden scenes, cross-checked against real hg as a black box. */
class MergePublicApiTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime EPOCH = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private static S13Golden.Scene scene(String id) throws Exception {
        for (S13Golden.Scene s : S13Golden.scenes()) {
            if (s.id().equals(id)) {
                return s;
            }
        }
        throw new IllegalArgumentException(id);
    }

    private static Map<?, ?> op(S13Golden.Scene s, String kind, int nth) {
        int n = 0;
        for (Map<?, ?> o : s.ops()) {
            Map<?, ?> a = (Map<?, ?>) o.get("args");
            boolean match = kind.equals("squash") ? "merge".equals(a.get("op")) && Boolean.TRUE.equals(a.get("squash"))
                    : kind.equals("merge") ? "merge".equals(a.get("op")) && !Boolean.TRUE.equals(a.get("squash")) : kind.equals(a.get("op"));
            if (match && n++ == nth) {
                return o;
            }
        }
        throw new IllegalArgumentException(kind);
    }

    private static Path repoOf(S13Golden.Scene s) throws Exception {
        return s.bundle().freshCopy(s.id()).resolve(s.id());
    }

    /** Name, size and content hash of every file under the repository's {@code .hg} directory (to check immutability; working-directory files are not examined). */
    static String snapshot(Path repo) throws IOException {
        TreeMap<String, String> m = new TreeMap<>();
        try (Stream<Path> w = Files.walk(repo.resolve(".hg"))) {
            for (Path p : (Iterable<Path>) w::iterator) {
                if (Files.isRegularFile(p)) {
                    m.put(repo.relativize(p).toString(), Files.size(p) + ":" + java.util.Arrays.hashCode(Files.readAllBytes(p)));
                }
            }
        }
        return m.toString();
    }

    /** Runs real hg as a black box (on a copy in a temporary directory, with a memory limit). */
    static String hg(Path repo, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("sh", "-c", "ulimit -v 4000000; HGRCPATH= exec /usr/bin/hg -R \"$0\" \"$@\"", repo.toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        p.getInputStream().transferTo(out);
        p.waitFor();
        return out.toString() + "#" + p.exitValue();
    }

    @Test
    void mergeDryRunThenRunMatchesGoldenAndRealHgVerifies() throws Exception {
        S13Golden.Scene s = scene("old-Y01-plain-merge");
        Map<?, ?> op = op(s, "merge", 0);
        Map<?, ?> args = (Map<?, ?>) op.get("args");
        Map<?, ?> want = (Map<?, ?>) ((List<?>) ((Map<?, ?>) op.get("expected")).get("new")).get(0);
        Path repo = repoOf(s);
        String before = snapshot(repo);
        try (Hg hg = Hg.open(repo).includingSecret()) {
            MergeOutcome dry = hg.merge().setP1(NodeId.fromHex((String) args.get("p1"))).setP2(NodeId.fromHex((String) args.get("p2")))
                    .setAllowAncestorMerge(true).setUser(USER).setMessage("m").setDate(EPOCH).setDryRun(true).call();
            assertThat(dry).isInstanceOf(MergeOutcome.Created.class);
            MergeOutcome.Created d = (MergeOutcome.Created) dry;
            assertThat(d.node().toHex()).isEqualTo(want.get("node"));
            assertThat(d.written()).isFalse();
            assertThat(snapshot(repo)).as("미리 보기는 저장소를 바꾸지 않는다").isEqualTo(before);
            MergeOutcome run = hg.merge().setP1(NodeId.fromHex((String) args.get("p1"))).setP2(NodeId.fromHex((String) args.get("p2")))
                    .setAllowAncestorMerge(true).setUser(USER).setMessage("m").setDate(EPOCH).call();
            MergeOutcome.Created c = (MergeOutcome.Created) run;
            assertThat(c.node().toHex()).isEqualTo(want.get("node"));
            assertThat(c.written()).isTrue();
        }
        assertThat(hg(repo, "verify")).contains("checked 4 changesets").endsWith("#0");
        assertThat(hg(repo, "log", "-r", (String) want.get("node"), "--template", "{node} {p1node} {p2node}")).startsWith(
                want.get("node") + " " + args.get("p1") + " " + args.get("p2"));
    }

    @Test
    void squashAndGraftMatchGoldenAndRealHgVerifies() throws Exception {
        S13Golden.Scene s = scene("old-R01-plain");
        Map<?, ?> g = op(s, "graft", 0);
        Map<?, ?> exp = (Map<?, ?>) g.get("expected");
        Path repo = repoOf(s);
        List<NodeId> sources = new ArrayList<>();
        for (Object o : (List<?>) exp.get("revs")) {
            sources.add(NodeId.fromHex((String) o));
        }
        String before = snapshot(repo);
        try (Hg hg = Hg.open(repo).includingSecret()) {
            GraftOutcome dry = hg.graft().setDestination(NodeId.fromHex((String) exp.get("to"))).setSources(sources).setDryRun(true).call();
            assertThat(dry).isInstanceOf(GraftOutcome.Applied.class);
            assertThat(snapshot(repo)).isEqualTo(before);
            GraftOutcome out = hg.graft().setDestination(NodeId.fromHex((String) exp.get("to"))).setSources(sources).call();
            GraftOutcome.Applied a = (GraftOutcome.Applied) out;
            List<String> got = new ArrayList<>();
            for (GraftOutcome.Step st : a.steps()) {
                got.add(st.result().toHex());
            }
            List<String> want = new ArrayList<>();
            for (Object o : (List<?>) exp.get("new")) {
                want.add((String) ((Map<?, ?>) o).get("node"));
            }
            assertThat(got).isEqualTo(want);
            assertThat(((GraftOutcome.Applied) dry).steps().stream().map(x -> x.result().toHex()).toList()).isEqualTo(want);
        }
        assertThat(hg(repo, "verify")).endsWith("#0");
        assertThat(hg(repo, "log", "-r", "tip", "--template", "{node}")).startsWith(want0(exp));
        S13Golden.Scene sq = scene("old-Y04-p2-renames-only-squash");
        Map<?, ?> m = op(sq, "squash", 0);
        Map<?, ?> margs = (Map<?, ?>) m.get("args");
        Path repo2 = repoOf(sq);
        try (Hg hg = Hg.open(repo2).includingSecret()) {
            MergeOutcome r = hg.squash().setP1(NodeId.fromHex((String) margs.get("p1"))).setP2(NodeId.fromHex((String) margs.get("p2")))
                    .setAllowAncestorMerge(Boolean.TRUE.equals(margs.get("allow"))).setUser(USER).setMessage("m").setDate(EPOCH).call();
            String want = (String) ((Map<?, ?>) ((List<?>) ((Map<?, ?>) m.get("expected")).get("new")).get(0)).get("node");
            assertThat(((MergeOutcome.Created) r).node().toHex()).isEqualTo(want);
            assertThat(hg(repo2, "verify")).endsWith("#0");
            assertThat(hg(repo2, "log", "-r", want, "--template", "{p1node} {p2node}")).startsWith(margs.get("p1") + " " + "0".repeat(40));
        }
    }

    private static String want0(Map<?, ?> exp) {
        List<?> n = (List<?>) exp.get("new");
        return (String) ((Map<?, ?>) n.get(n.size() - 1)).get("node");
    }

    @Test
    void conflictsAreResultsAndTreeMergeListsFiles() throws Exception {
        S13Golden.Scene s = scene("old-R12-binary");
        Map<?, ?> g = op(s, "graft", 0);
        Map<?, ?> exp = (Map<?, ?>) g.get("expected");
        Path repo = repoOf(s);
        String before = snapshot(repo);
        try (Hg hg = Hg.open(repo).includingSecret()) {
            GraftOutcome out = hg.graft().setDestination(NodeId.fromHex((String) exp.get("to")))
                    .setSources(List.of(NodeId.fromHex((String) ((List<?>) exp.get("revs")).get(0)))).call();
            assertThat(out).isInstanceOf(GraftOutcome.Conflicted.class);
            GraftOutcome.Conflicted c = (GraftOutcome.Conflicted) out;
            assertThat(c.files()).extracting(ConflictedFile::path).containsExactly("b");
            assertThat(c.files().get(0).kind()).isEqualTo(ConflictedFile.Kind.BINARY);
            assertThat(c.blockedSource().toHex()).isEqualTo(((List<?>) exp.get("revs")).get(0));
        }
        assertThat(snapshot(repo)).as("충돌은 저장소를 바꾸지 않는다").isEqualTo(before);
        S13Golden.Scene t = scene("old-Y01-plain-merge");
        Map<?, ?> top = op(t, "tree", 0);
        Map<?, ?> ta = (Map<?, ?>) top.get("args");
        try (Hg hg = Hg.open(repoOf(t)).includingSecret()) {
            TreeMergeResult r = hg.treeMerge().setOurs(NodeId.fromHex((String) ta.get("ours"))).setTheirs(NodeId.fromHex((String) ta.get("theirs"))).call();
            assertThat(r.conflicts()).isEmpty();
            assertThat(r.additions()).extracting(MergedFile::path).containsExactly("a");
            try (java.io.InputStream in = r.additions().get(0).openContent()) {
                assertThat(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1)).isEqualTo("A\n2\n3\n4\nE\n");
            }
        }
    }

    @Test
    void secretChangesetsAreUnknownWithoutIncludingSecret() throws Exception {
        S13Golden.Scene s = scene("ph-secret-p2");
        Map<?, ?> op = op(s, "merge", 0);
        Map<?, ?> a = (Map<?, ?>) op.get("args");
        Path repo = repoOf(s);
        String before = snapshot(repo);
        try (Hg hg = Hg.open(repo)) {
            io.github.search5.hg4j.errors.HgLookupException e = org.junit.jupiter.api.Assertions.assertThrows(
                    io.github.search5.hg4j.errors.HgLookupException.class,
                    () -> hg.merge().setP1(NodeId.fromHex((String) a.get("p1"))).setP2(NodeId.fromHex((String) a.get("p2")))
                            .setAllowAncestorMerge(true).setUser(USER).setMessage("m").setDate(EPOCH).call());
            assertThat(e.kind()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.UNKNOWN);
        }
        assertThat(snapshot(repo)).isEqualTo(before);
    }
}
