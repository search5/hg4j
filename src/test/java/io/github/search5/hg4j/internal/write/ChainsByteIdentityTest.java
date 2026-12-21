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

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.TestRepos;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 8.5 P-5 (test item, progress indicator): adds the revisions of the recorded repositories {@code chains-*} (revlogs made by real hg 7.2)
 * to a new repository in the same order and counts the revlog files that are byte-identical. Because this is not a pass criterion
 * (the pass criterion is the size of Q-5), it prints a table to standard output and, for each revlog whose bytes differ, notes the first
 * revision where they diverge. It fails if the count drops below the baseline ({@code MIN_IDENTICAL} below).
 */
class ChainsByteIdentityTest {
    /** Lower bound of byte-identical revlogs per repository (out of 135 in total). The one remaining (data/f.i) differs by one byte because hg uses a line-based delta, and it picks a different base (ours is smaller). */
    private static final java.util.Map<String, Integer> MIN_IDENTICAL = java.util.Map.of("chains-zstd", 134, "chains-zlib-plain", 134, "chains-gd-nosparse", 134);

    record Result(String repo, String log, boolean same, String firstDiff) {}

    static String decode(String enc) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < enc.length(); i++) {
            char c = enc.charAt(i);
            if (c == '~' && i + 2 < enc.length() + 0 && Character.digit(enc.charAt(i + 1), 16) >= 0) {
                sb.append((char) Integer.parseInt(enc.substring(i + 1, i + 3), 16));
                i += 2;
            } else if (c == '_' && i + 1 < enc.length()) {
                char n = enc.charAt(++i);
                sb.append(n == '_' ? '_' : Character.toUpperCase(n));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static List<Result> replay(Path src, Path work, String repoName) throws Exception {
        Path dst = work.resolve(repoName);
        Files.createDirectories(dst.resolve(".hg/store/data"));
        Files.copy(src.resolve(".hg/requires"), dst.resolve(".hg/requires"));
        if (Files.exists(src.resolve(".hg/store/requires"))) {
            Files.copy(src.resolve(".hg/store/requires"), dst.resolve(".hg/store/requires"));
        }
        RepoLayout layout = RepoLayout.open(dst);
        Path sstore = src.resolve(".hg/store");
        List<String> indexes = new ArrayList<>();
        try (Stream<Path> s = Files.walk(sstore)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = sstore.relativize(p).toString();
                if (Files.isRegularFile(p) && rel.endsWith(".i") && !rel.startsWith("undo")) {
                    indexes.add(rel);
                }
            }
        }
        indexes.sort(null);
        List<Result> out = new ArrayList<>();
        try (Transaction tx = Transaction.open(layout, "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            for (String rel : indexes) {
                Revlog in = Revlog.open(sstore.resolve(rel), sstore.resolve(rel.substring(0, rel.length() - 2) + ".d"));
                String logical = rel.startsWith("data/") ? "data/" + decode(rel.substring(5)) : rel;
                for (int r = 0; r < in.count(); r++) {
                    sw.addRevision(logical, in.rawText(r), in.p1(r), in.p2(r), in.linkRev(r));
                }
            }
            tx.commit();
        }
        for (String rel : indexes) {
            out.add(compare(sstore, dst.resolve(".hg/store"), rel, repoName));
        }
        return out;
    }

    private static Result compare(Path s, Path d, String rel, String repo) throws IOException {
        boolean same = true;
        StringBuilder diff = new StringBuilder();
        for (String f : new String[] {rel, rel.substring(0, rel.length() - 2) + ".d"}) {
            byte[] a = Files.exists(s.resolve(f)) ? Files.readAllBytes(s.resolve(f)) : new byte[0];
            byte[] b = Files.exists(d.resolve(f)) ? Files.readAllBytes(d.resolve(f)) : new byte[0];
            if (!Arrays.equals(a, b)) {
                same = false;
                diff.append(f.endsWith(".i") ? "i" : "d").append(" hg=").append(a.length).append(" ours=").append(b.length).append(' ');
            }
        }
        if (!same) {
            diff.append(firstEntryDiff(s, d, rel));
        }
        return new Result(repo, rel, same, diff.toString());
    }

    /** The first revision whose entry (base column, stored length, flags) differs, and the number of differing revisions. */
    private static String firstEntryDiff(Path s, Path d, String rel) throws IOException {
        String dat = rel.substring(0, rel.length() - 2) + ".d";
        Revlog a = Revlog.open(s.resolve(rel), s.resolve(dat));
        Revlog b = Revlog.open(d.resolve(rel), d.resolve(dat));
        if (a.count() != b.count()) {
            return "개정 수 " + a.count() + " / " + b.count();
        }
        StringBuilder sb0 = new StringBuilder();
        int first = -1;
        int n = 0;
        int baseDiff = 0;
        long hgSum = 0;
        long ourSum = 0;
        for (int r = 0; r < a.count(); r++) {
            if (a.base(r) != b.base(r)) {
                baseDiff++;
                sb0.append("{rev ").append(r).append(" base hg=").append(a.base(r)).append(" ours=").append(b.base(r))
                        .append(" stored hg=").append(a.storedLength(r)).append(" ours=").append(b.storedLength(r)).append("} ");
            }
            hgSum += a.storedLength(r);
            ourSum += b.storedLength(r);
        }
        sb0.append("바탕 칸이 다른 개정 ").append(baseDiff).append("개, 조각 길이 합 hg=").append(hgSum).append(" ours=").append(ourSum).append("; ");
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < a.count(); r++) {
            if (a.base(r) != b.base(r) || a.storedLength(r) != b.storedLength(r) || a.flags(r) != b.flags(r)) {
                if (first < 0) {
                    first = r;
                }
                if (n++ < 8) {
                    sb.append("[rev ").append(r).append(" base hg=").append(a.base(r)).append(" ours=").append(b.base(r))
                            .append(" stored hg=").append(a.storedLength(r)).append(" ours=").append(b.storedLength(r))
                            .append(" p1=").append(a.p1(r)).append(" p2=").append(a.p2(r)).append("] ");
                }
            }
        }
        return sb0 + "항목이 다른 개정 " + n + "개, 처음 " + first + " " + sb;
    }

    @Test
    void chains_저장소의_revlog_가_바이트까지_같은_수를_센다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path all = TestRepos.s01Repos();
        Path work = SafeFiles.newTempDir("chainsbi");
        try {
            for (String repo : new String[] {"chains-zstd", "chains-zlib-plain", "chains-gd-nosparse"}) {
                List<Result> rs = replay(all.resolve(repo), work, repo);
                long same = rs.stream().filter(Result::same).count();
                System.out.println("P-5 " + repo + ": 바이트 동일 " + same + " / " + rs.size());
                for (Result r : rs) {
                    if (!r.same()) {
                        System.out.println("  다름 " + r.log() + " " + r.firstDiff());
                    }
                }
                int min = MIN_IDENTICAL.getOrDefault(repo, 0);
                assertThat(same).as(repo + " 바이트 동일 revlog 수").isGreaterThanOrEqualTo(min);
            }
        } finally {
            SafeFiles.deleteTree(all);
            SafeFiles.deleteTree(work);
        }
    }
}
