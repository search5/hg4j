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
package io.github.search5.hg4j.internal.sig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.commit.CommitException;
import io.github.search5.hg4j.internal.commit.CommitRequests;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Replays the S12 recorded expectations {@code sign.json.xz} (35 cases) and the 3 sign cases of {@code review.json.xz}.
 * The result must match the commits made by real hg in node, content and phase.
 */
class SignVectorTest {
    private static final HexFormat HEX = HexFormat.of();

    /**
     * Replay digest: the SHA-1 of every file under {@code .hg}, excluding caches, locks, dirstate, undo files and
     * links.
     */
    static Map<String, String> digest(Path repo) throws Exception {
        Map<String, String> out = new TreeMap<>();
        Path hg = repo.resolve(".hg");
        try (var walk = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                String rel = repo.relativize(p).toString();
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(p)
                        || Pattern.compile("(^|/)(cache|wcache)/|lock$|dirstate|undo").matcher(rel).find()) {
                    continue;
                }
                byte[] data = Files.readAllBytes(p);
                if (data.length > 0) {
                    out.put(rel, HEX.formatHex(MessageDigest.getInstance("SHA-1").digest(data)));
                }
            }
        }
        return out;
    }

    private static String diff(Map<String, String> a, Map<String, String> b) {
        List<String> out = new ArrayList<>();
        for (String k : a.keySet()) {
            if (!java.util.Objects.equals(a.get(k), b.get(k))) {
                out.add(k);
            }
        }
        for (String k : b.keySet()) {
            if (!a.containsKey(k)) {
                out.add("+" + k);
            }
        }
        return out.toString();
    }

    static String kindOf(IOException e) {
        HgErrorKind k = e instanceof TxnException t ? t.kind() : e instanceof CommitException m ? m.kind() : e instanceof QueryException q ? q.kind() : HgErrorKind.IO;
        return switch (k) {
            case SECRET -> "secret-target";
            default -> k.name().toLowerCase();
        };
    }

    private static String hg(Path repo, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("--hidden", "-R", repo.toString()));
        a.addAll(List.of(args));
        return TestHg.run(repo.getParent(), a.toArray(String[]::new)).out();
    }

    static String play(Map<?, ?> c, Path repo) throws Exception {
        List<byte[]> sigs = new ArrayList<>();
        for (Object s : (List<?>) c.get("sigs")) {
            sigs.add(Base64.getDecoder().decode((String) s));
        }
        List<byte[]> targets = new ArrayList<>();
        for (Object t : (List<?>) c.get("targets")) {
            targets.add(HEX.parseHex((String) t));
        }
        OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
        Map<String, String> before = digest(repo);
        int count = hg(repo, "log", "-r", "all()", "-T", "x").length();
        boolean secret = Boolean.TRUE.equals(c.get("with_secret"));
        if ("sign-local".equals(c.get("op"))) {
            SignCommit.local(open, 0, secret, targets, sigs);
            byte[] got = Files.readAllBytes(repo.resolve(".hg/localsigs"));
            if (!HEX.formatHex(got).equals(((Map<?, ?>) c.get("expect")).get("localsigs"))) {
                return "localsigs differ";
            }
            return hg(repo, "log", "-r", "all()", "-T", "x").length() == count ? null : "sign-local made a commit";
        }
        CommitRequests.Common common = new CommitRequests.Common();
        common.parent = new CommitRequests.Parent.Node((String) c.get("parent"));
        common.user = ((String) c.get("user")).getBytes(StandardCharsets.UTF_8);
        common.time = ((Number) c.get("time")).longValue();
        common.tz = ((Number) c.get("tz")).intValue();
        common.includeSecret = secret;
        SignCommit.Request req = new SignCommit.Request(common, targets, sigs, (String) c.get("message"));
        CommitRequests.Outcome r;
        try {
            r = SignCommit.commit(open, req);
        } catch (IOException e) {
            if (!c.containsKey("refuse")) {
                return "unexpected refusal " + e;
            }
            if (!kindOf(e).equals(c.get("refuse"))) {
                return "want err " + c.get("refuse") + " got " + kindOf(e);
            }
            Map<String, String> after = digest(repo);
            return after.equals(before) ? null : "repository changed by a refused request: " + diff(before, after);
        }
        if (c.containsKey("refuse")) {
            return "want refusal " + c.get("refuse") + " but committed";
        }
        Map<?, ?> x = (Map<?, ?>) c.get("expect");
        String node = r.nodeHex();
        if (!node.equals(x.get("node"))) {
            return "node want " + x.get("node") + " got " + node;
        }
        TestHg.Out cat = TestHg.run(repo.getParent(), "-R", repo.toString(), "cat", "-r", node, "path:.hgsigs");
        if (!HEX.formatHex(cat.out().getBytes(StandardCharsets.ISO_8859_1)).equals(x.get("content"))) {
            return "content differs";
        }
        if (!hg(repo, "log", "-r", node, "-T", "{phase}").equals(x.get("phase"))) {
            return "phase differs: " + hg(repo, "log", "-r", node, "-T", "{phase}");
        }
        boolean exec = Pattern.compile("^755 \\* \\.hgsigs$", Pattern.MULTILINE).matcher(hg(repo, "manifest", "-v", "-r", node)).find();
        if (!(exec ? "x" : "").equals(x.get("flags"))) {
            return "flags differ";
        }
        int want = "existing-commit".equals(c.get("id")) ? count : count + 1;
        int now = hg(repo, "log", "-r", "all()", "-T", "x").length();
        if (now != want) {
            return "revision count " + now + ", want " + want;
        }
        TestHg.Out v = TestHg.run(repo.getParent(), "-R", repo.toString(), "verify", "-q");
        if (v.rc() != 0 || v.out().contains("warning")) {
            return "hg verify: " + v.out();
        }
        return null;
    }

    private static void run(String bundleName, List<Map<?, ?>> cases) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        RepoBundle bundle = Vectors.bundle("S12", bundleName);
        List<String> failures = new ArrayList<>();
        for (Map<?, ?> c : cases) {
            Path root = bundle.freshCopy((String) c.get("repo"));
            try {
                String bad;
                try {
                    bad = play(c, root.resolve((String) c.get("repo")));
                } catch (UnsupportedOperationException e) {
                    bad = e.toString();
                }
                if (bad != null) {
                    failures.add(c.get("id") + ": " + bad);
                }
            } finally {
                SafeFiles.deleteTree(root);
            }
        }
        assertThat(failures).as("failed %d of %d, first: %s", failures.size(), cases.size(), failures.stream().limit(4).toList())
                .isEmpty();
    }

    @Test
    void signVectors() throws Exception {
        List<Map<?, ?>> cases = new ArrayList<>();
        for (Object o : (List<?>) Vectors.json("S12", "sign.json.xz")) {
            cases.add((Map<?, ?>) o);
        }
        assertThat(cases).hasSize(35);
        run("repos.tar.xz", cases);
    }

    @Test
    void reviewSignVectors() throws Exception {
        List<Map<?, ?>> cases = new ArrayList<>();
        for (Object o : (List<?>) Vectors.json("S12", "review.json.xz")) {
            if ("sign".equals(((Map<?, ?>) o).get("kind"))) {
                cases.add((Map<?, ?>) o);
            }
        }
        assertThat(cases).hasSize(3);
        run("review-repos.tar.xz", cases);
    }
}
