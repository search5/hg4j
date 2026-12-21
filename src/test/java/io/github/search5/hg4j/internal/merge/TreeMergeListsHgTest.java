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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.ConflictedFile;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.model.MergedFile;
import io.github.search5.hg4j.model.TreeMergeResult;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 P-7: the added/changed lists of the tree merge equal the tracked files (content and flags) right after {@code hg update ours; hg merge theirs}, compared with ours,
 * and by that rule a conflicted file can appear in both lists. Each scene is compared with the working copy of real hg.
 */
class TreeMergeListsHgTest {
    /** File state: {@code f}/{@code x}/{@code l} with content; absent means deleted. */
    private record State(char flag, String text) {}

    private static State f(String t) {
        return new State('f', t);
    }

    private static State x(String t) {
        return new State('x', t);
    }

    private static State l(String t) {
        return new State('l', t);
    }

    private record Scene(String name, State base, State ours, State theirs) {}

    private static final String B = "one\ntwo\nthree\n";
    private static final String N = "n\0base\n";

    private static List<Scene> scenes() {
        return List.of(
                new Scene("ours-deleted-plain", f(B), null, f(B + "t\n")),
                new Scene("ours-deleted-exec", f(B), null, x(B + "t\n")),
                new Scene("ours-deleted-link", f(B), null, l("target")),
                new Scene("theirs-deleted-plain", f(B), f(B + "o\n"), null),
                new Scene("theirs-deleted-both-exec", x(B), x(B + "o\n"), null),
                new Scene("theirs-deleted-ours-chmod", f(B), x(B + "o\n"), null),
                new Scene("theirs-deleted-ours-unchmod", x(B), f(B + "o\n"), null),
                new Scene("theirs-deleted-ours-link", f(B), l("target"), null),
                new Scene("binary-same-flag", f(N), f(N + "o"), f(N + "t")),
                new Scene("binary-theirs-chmod", f(N), f(N + "o"), x(N + "t")),
                new Scene("binary-ours-chmod", f(N), x(N + "o"), f(N + "t")),
                new Scene("symlink", l("a"), l("b"), l("c")),
                new Scene("symlink-vs-exec", f(B), l("b"), x(B + "t\n")),
                new Scene("content", f(B), f("o\ntwo\nthree\n"), x("t\ntwo\nthree\n")));
    }

    private static void hg(Path repo, String... args) throws Exception {
        TestHg.Out o = TestHg.run(repo, args);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static void put(Path file, State s) throws Exception {
        Files.deleteIfExists(file);
        if (s == null) {
            return;
        }
        if (s.flag() == 'l') {
            Files.createSymbolicLink(file, Path.of(s.text()));
            return;
        }
        Files.writeString(file, s.text(), StandardCharsets.ISO_8859_1);
        if (s.flag() == 'x') {
            var p = Files.getPosixFilePermissions(file);
            p.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(file, p);
        }
    }

    private static State read(Path file) throws Exception {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (Files.isSymbolicLink(file)) {
            return l(Files.readSymbolicLink(file).toString());
        }
        String t = Files.readString(file, StandardCharsets.ISO_8859_1);
        return Files.getPosixFilePermissions(file).contains(PosixFilePermission.OWNER_EXECUTE) ? x(t) : f(t);
    }

    private static NodeId commit(Path repo, State s, String msg) throws Exception {
        put(repo.resolve("p"), s);
        hg(repo, "commit", "-qA", "-m", msg, "-d", "0 0");
        TestHg.Out o = TestHg.run(repo, "log", "-r", ".", "-T", "{node}");
        return NodeId.fromHex(o.out().trim());
    }

    @Test
    void listsMatchTheWorkingCopyAfterHgMerge() throws Exception {
        assumeTrue(TestHg.available(), "hg 가 없다");
        Map<String, String> want = new TreeMap<>();
        Map<String, String> got = new TreeMap<>();
        for (Scene s : scenes()) {
            Path work = SafeFiles.newTempDir("p7-");
            try {
                hg(work, "init", "r");
                Path repo = work.resolve("r");
                Files.writeString(repo.resolve("keep"), "k\n");
                NodeId base = commit(repo, s.base(), "base");
                NodeId ours = commit(repo, s.ours(), "ours");
                hg(repo, "update", "-q", "-r", base.toHex());
                NodeId theirs = commit(repo, s.theirs(), "theirs");
                hg(repo, "update", "-q", "-C", "-r", ours.toHex());
                TestHg.run(repo, "--config", "ui.merge=internal:merge", "--config", "ui.interactive=false", "merge", "-r", theirs.toHex());
                State merged = read(repo.resolve("p"));
                boolean content = s.name().equals("content");
                // hg's result as a list compared with ours
                want.put(s.name(), merged != null && !merged.equals(s.ours()) ? "+" + merged.flag() + (content ? "" : merged.text())
                        : merged == null && s.ours() != null ? "-" : "");
                try (Hg h = Hg.open(repo)) {
                    TreeMergeResult r = h.treeMerge().setOurs(ours).setTheirs(theirs).call();
                    assertThat(r.conflicts()).extracting(ConflictedFile::path).as(s.name()).containsExactly("p");
                    List<String> out = new ArrayList<>();
                    for (MergedFile m : r.additions()) {
                        assertThat(m.path()).isEqualTo("p");
                        char flag = m.mode() == FileMode.EXECUTABLE ? 'x' : m.mode() == FileMode.SYMLINK ? 'l' : 'f';
                        try (InputStream in = m.openContent()) {
                            String text = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
                            out.add("+" + flag + (content ? "" : text));
                        }
                    }
                    r.deletions().forEach(d -> out.add("-"));
                    got.put(s.name(), String.join(" ", out));
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        assertThat(got).isEqualTo(want);
    }

    /** A conflicted file involving a rename also has lists equal to the working copy after an hg merge. */
    @Test
    void renameConflictListsMatchTheWorkingCopyAfterHgMerge() throws Exception {
        assumeTrue(TestHg.available(), "hg 가 없다");
        // who moves p to q, whether both sides edit the first line differently (a content conflict), and whether a side deletes (delete versus modify)
        for (String scene : List.of("ours-moves", "theirs-moves", "ours-moves-theirs-deletes", "theirs-moves-ours-deletes")) {
            Path work = SafeFiles.newTempDir("p7r-");
            try {
                hg(work, "init", "r");
                Path repo = work.resolve("r");
                Files.writeString(repo.resolve("keep"), "k\n");
                NodeId base = commit(repo, f(B), "base");
                NodeId ours = side(repo, scene.startsWith("ours-moves"), scene.equals("theirs-moves-ours-deletes"), "o");
                hg(repo, "update", "-q", "-C", "-r", base.toHex());
                NodeId theirs = side(repo, scene.startsWith("theirs-moves"), scene.equals("ours-moves-theirs-deletes"), "t");
                hg(repo, "update", "-q", "-C", "-r", ours.toHex());
                Map<String, State> before = files(repo);
                TestHg.run(repo, "--config", "ui.merge=internal:merge", "--config", "ui.interactive=false", "merge", "-r", theirs.toHex());
                Map<String, State> after = files(repo);
                Map<String, String> want = new TreeMap<>();
                after.forEach((p, st) -> {
                    if (!st.equals(before.get(p))) {
                        want.put(p, "+" + (st.text().startsWith("<<<<<<<") ? "" : st.text()));
                    }
                });
                before.keySet().stream().filter(p -> !after.containsKey(p)).forEach(p -> want.put(p, "-"));
                Map<String, String> got = new TreeMap<>();
                try (Hg h = Hg.open(repo)) {
                    TreeMergeResult r = h.treeMerge().setOurs(ours).setTheirs(theirs).call();
                    for (MergedFile m : r.additions()) {
                        try (InputStream in = m.openContent()) {
                            String text = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
                            got.put(m.path(), "+" + (text.startsWith("<<<<<<<") ? "" : text));
                        }
                    }
                    r.deletions().forEach(d -> got.put(String.valueOf(d), "-"));
                }
                assertThat(got).as(scene).isEqualTo(want);
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    private static NodeId side(Path repo, boolean moves, boolean deletes, String tag) throws Exception {
        if (deletes) {
            hg(repo, "rm", "-q", "p");
        } else {
            if (moves) {
                hg(repo, "mv", "-q", "p", "q");
            }
            Files.writeString(repo.resolve(moves ? "q" : "p"), tag + "\ntwo\nthree\n");
        }
        hg(repo, "commit", "-q", "-m", tag, "-d", "0 0");
        return NodeId.fromHex(TestHg.run(repo, "log", "-r", ".", "-T", "{node}").out().trim());
    }

    private static Map<String, State> files(Path repo) throws Exception {
        Map<String, State> out = new TreeMap<>();
        for (String p : List.of("p", "q", "keep")) {
            State s = read(repo.resolve(p));
            if (s != null) {
                out.put(p, s);
            }
        }
        return out;
    }
}
