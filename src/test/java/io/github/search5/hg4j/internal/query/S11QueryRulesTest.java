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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.errors.HgErrorKind;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** S11 rules that the expected answers do not cover: T-1 (line splitting), V-6 (no leakage between ranges), R-2, R-5 (U-S11-10 B), D-5 (unused), and S02 A-55 (out-of-range linkrev). */
class S11QueryRulesTest {
    private static final HexFormat HEX = HexFormat.of();

    private static RepoState open(Path repo) throws Exception {
        return RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
    }

    private interface Body {
        void run(Path repo) throws Exception;
    }

    private static void withCopy(String name, Body body) throws Exception {
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy(name);
        try {
            body.run(root.resolve(name));
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void localtagsLineSplittingFollowsT1() throws Exception {
        withCopy("basic", repo -> {
            String node = HEX.formatHex(Query.of(open(repo), io.github.search5.hg4j.HgScope.INCLUDING_SECRET).tip());
            String text = node + " cr\rmid\n" + node + "\tx\n" + node + "  a\tb \n" + node + " \n" + node + " nb\n"
                    + node + " crlf\r\n" + node + " last";
            Files.write(repo.resolve(".hg/localtags"), text.getBytes(StandardCharsets.UTF_8));
            Map<String, Boolean> names = new TreeMap<>();
            for (Query.TagEntry t : Query.of(open(repo), io.github.search5.hg4j.HgScope.INCLUDING_SECRET).tags()) {
                names.put(t.name(), t.local());
            }
            assertThat(names).containsKeys("cr", "a\tb", "", "crlf", "last");
            assertThat(names).doesNotContainKeys("mid", "x", "\tx");
            // a non-breaking space (U+00A0) is part of the node column rather than a separator, so the whole line is ignored
            assertThat(names.keySet()).noneMatch(n -> n.contains("nb"));
            assertThat(names.get("cr")).isTrue();
        });
    }

    // S02 A-55: a filelog revision whose linkrev is at or beyond the changelog length (or negative) is treated as absent from history
    // enumeration: no exception is thrown and no phantom changeset appears
    @Test
    void aFilelogRevisionWithAnOutOfRangeLinkrevIsLeftOutOfTheHistory() throws Exception {
        withCopy("basic", repo -> {
            Query q0 = Query.of(open(repo), io.github.search5.hg4j.HgScope.INCLUDING_SECRET);
            int tip = q0.tipRev();
            // pick one file whose name is simple (lowercase letters, dots and digits only)
            byte[] path = q0.tree(tip, new byte[0], 0, new byte[0], -1, true).stream()
                    .filter(i -> i.kind() == 'f' || i.kind() == 'l' || i.kind() == 'x')
                    .map(Query.TreeItem::key).filter(k -> new String(k, StandardCharsets.UTF_8).matches("[a-z0-9][a-z0-9._]*")).findFirst()
                    .orElseThrow();
            Path idx = repo.resolve(".hg/store/data/" + new String(path, StandardCharsets.UTF_8) + ".i");
            assertThat(idx).exists();
            java.util.function.Supplier<List<Integer>> hist = () -> {
                try {
                    var it = Query.of(open(repo), io.github.search5.hg4j.HgScope.INCLUDING_SECRET).log(tip, path, true);
                    List<Integer> out = new java.util.ArrayList<>();
                    while (it.hasNext()) {
                        out.add(it.nextInt());
                    }
                    return out;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            };
            List<Integer> before = hist.get();
            assertThat(before).isNotEmpty();
            for (int bad : new int[] {1_000_000, -1}) {
                byte[] raw = Files.readAllBytes(idx);
                byte[] saved = raw.clone();
                raw[20] = (byte) (bad >>> 24);
                raw[21] = (byte) (bad >>> 16);
                raw[22] = (byte) (bad >>> 8);
                raw[23] = (byte) bad;
                Files.write(idx, raw);
                try {
                    List<Integer> after = hist.get();
                    assertThat(after).as("linkrev " + bad).allMatch(r -> r >= 0 && r <= tip);
                } finally {
                    Files.write(idx, saved);
                }
            }
        });
    }

    @Test
    void secretOnlyPrefixIsIndistinguishableFromMissingPrefix() throws Exception {
        withCopy("pfxsec", repo -> {
            RepoState st = open(repo);
            Query dflt = Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE);
            int checked = 0;
            for (int r : st.visibleRevs(io.github.search5.hg4j.HgScope.INCLUDING_SECRET)) {
                if (st.isVisible(r, io.github.search5.hg4j.HgScope.VISIBLE)) {
                    continue;
                }
                String node = HEX.formatHex(st.revlog().node(r));
                for (int len : new int[] {4, 12, 40}) {
                    String prefix = node.substring(0, len);
                    boolean visibleAlso = false;
                    for (int v : st.visibleRevs(io.github.search5.hg4j.HgScope.VISIBLE)) {
                        visibleAlso |= HEX.formatHex(st.revlog().node(v)).startsWith(prefix);
                    }
                    if (visibleAlso) {
                        continue;
                    }
                    checked++;
                    assertThatThrownBy(() -> dflt.resolve(prefix)).isInstanceOfSatisfying(QueryException.class, e -> {
                        assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN);
                        assertThat(e.getMessage()).isEqualTo("unknown revision '" + prefix + "'");
                    });
                    assertThat(Query.of(st, io.github.search5.hg4j.HgScope.INCLUDING_SECRET).resolve(prefix).node()).isEqualTo(st.revlog().node(r));
                }
            }
            assertThat(checked).isGreaterThan(0);
        });
    }

    @Test
    void secretByNumberIsAnErrorInDefaultScopeAndNeverFallsThrough() throws Exception {
        withCopy("basic", repo -> {
            RepoState st = open(repo);
            int secretRev = -1;
            for (int r : st.visibleRevs(io.github.search5.hg4j.HgScope.INCLUDING_SECRET)) {
                if (!st.isVisible(r, io.github.search5.hg4j.HgScope.VISIBLE)) {
                    secretRev = r;
                }
            }
            assertThat(secretRev).isGreaterThanOrEqualTo(0);
            String num = String.valueOf(secretRev);
            assertThatThrownBy(() -> Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE).resolve(num)).isInstanceOfSatisfying(QueryException.class,
                    e -> assertThat(e.kind()).isIn(HgErrorKind.HIDDEN, HgErrorKind.UNKNOWN));
            assertThat(Query.of(st, io.github.search5.hg4j.HgScope.INCLUDING_SECRET).resolve(num).rev()).isEqualTo(secretRev);
        });
    }

    @Test
    void scopesDoNotLeakThroughSharedState() throws Exception {
        withCopy("basic", repo -> {
            RepoState st = open(repo);
            // fill the caches with the secret-including scope first, then read the default scope (and the reverse order)
            List<Query.TagEntry> withSecret = Query.of(st, io.github.search5.hg4j.HgScope.INCLUDING_SECRET).tags();
            List<Query.TagEntry> dflt = Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE).tags();
            assertThat(dflt).hasSizeLessThanOrEqualTo(withSecret.size());
            assertThat(Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE).branches(true)).isNotEqualTo(Query.of(st, io.github.search5.hg4j.HgScope.INCLUDING_SECRET).branches(true));
            assertThat(Query.of(st, io.github.search5.hg4j.HgScope.VISIBLE).bookmarks().size()).isLessThan(Query.of(st, io.github.search5.hg4j.HgScope.INCLUDING_SECRET).bookmarks().size());
        });
    }

    @Test
    void queriesNeverWriteToTheRepository() throws Exception {
        withCopy("basic", repo -> {
            Map<Path, Long> before = snapshot(repo);
            RepoState st = open(repo);
            for (boolean secret : new boolean[] {false, true}) {
                Query q = Query.of(st, (secret ? io.github.search5.hg4j.HgScope.INCLUDING_SECRET : io.github.search5.hg4j.HgScope.VISIBLE));
                q.tip();
                q.tags();
                q.branches(true);
                q.bookmarks();
                q.resolve("tip");
                q.resolve("default");
            }
            assertThat(snapshot(repo)).isEqualTo(before);
            assertThat(Files.exists(repo.resolve(".hg/cache"))).isFalse();
        });
    }

    static Map<Path, Long> snapshot(Path repo) throws Exception {
        Map<Path, Long> m = new TreeMap<>();
        try (var s = Files.walk(repo)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                m.put(p, Files.isDirectory(p) ? -1L : Files.getLastModifiedTime(p).toMillis() * 1_000_000 + Files.size(p));
            }
        }
        return m;
    }
}
