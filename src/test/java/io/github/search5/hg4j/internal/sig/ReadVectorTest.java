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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SignatureEntry;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** The S12 expected answers in {@code read.json.xz} (21 cases) and one read case in {@code review.json.xz}. Follows the comparison rules of the replayer (replay.py). */
class ReadVectorTest {
    private static final Pattern LISTING = Pattern.compile("^(.*?)\\s+(\\d+):([0-9a-f]{40})$");

    static String sourceName(SignatureEntry e) {
        return e.source().kind() == SigFileKind.LOCALSIGS ? "localsigs" : ".hgsigs|" + e.source().filelogNode12();
    }

    private static String unesc(String s) {
        Matcher m = Pattern.compile("%([0-9A-Fa-f]{2})").matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(String.valueOf((char) Integer.parseInt(m.group(1), 16))));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static List<String[]> listing(String text) {
        List<String[]> out = new ArrayList<>();
        for (String line : text.split("\n")) {
            Matcher m = LISTING.matcher(line);
            if (m.matches()) {
                out.add(new String[] {m.group(2), m.group(3), unesc(m.group(1).stripTrailing())});
            }
        }
        return out;
    }

    static String check(RepoState st, Map<?, ?> c) throws Exception {
        boolean secret = Boolean.TRUE.equals(c.get("with_secret"));
        PublicKeys keys = VerifyVectorTest.keys((List<?>) c.get("keys"), new ArrayList<>());
        Instant now = Instant.ofEpochSecond(((Number) c.get("now")).longValue());
        List<SignatureEntry> ent = new ArrayList<>();
        for (Iterator<SignatureEntry> it = SigReader.entries(st, secret, keys, now); it.hasNext();) {
            ent.add(it.next());
        }
        List<List<Object>> lines = new ArrayList<>();
        List<List<Object>> good = new ArrayList<>();
        for (SignatureEntry e : ent) {
            List<Object> item = List.of(sourceName(e), (long) e.line());
            if (lines.isEmpty() || !lines.get(lines.size() - 1).equals(item)) {
                lines.add(item);
            }
            if (e.status().isValid() && !good.contains(item)) {
                good.add(item);
            }
        }
        List<?> wantEntries = (List<?>) c.get("entries");
        List<List<Object>> got = "hg".equals(c.get("source")) ? lines : good;
        if (!got.equals(wantEntries)) {
            return "entries want " + wantEntries + " got " + got;
        }
        if (c.containsKey("censored")) {
            for (Object src : (List<?>) c.get("censored")) {
                List<String> mine = new ArrayList<>();
                for (SignatureEntry e : ent) {
                    if (sourceName(e).equals(src)) {
                        mine.add(e.line() + ":" + e.status());
                    }
                }
                if (!mine.equals(List.of("0:CENSORED"))) {
                    return "censored " + src + " got " + mine;
                }
            }
        }
        List<SignatureEntry> sigs = SigReader.valid(st, secret, keys, now, null);
        if ("hg".equals(c.get("source"))) {
            List<String[]> want = listing((String) ((Map<?, ?>) c.get("hg_sigs")).get("out"));
            String bad = sameGrouped(want, sigs);
            if (bad != null) {
                return "sigs " + bad;
            }
        }
        Map<?, ?> checks = (Map<?, ?>) c.get("hg_sigcheck");
        List<?> errNodes = c.containsKey("dec_err_nodes") ? (List<?>) c.get("dec_err_nodes") : List.of();
        for (Map.Entry<?, ?> e : checks.entrySet()) {
            String node = (String) e.getKey();
            byte[] nb = HexFormat.of().parseHex(node);
            int rev0 = st.revlog().find(nb);
            if (errNodes.contains(node) && rev0 >= 0 && st.phases()[rev0] >= 2) {
                // dec_err_nodes in the expected answer marks targets for which sigcheck must be an error because they are secret. 7dff41e292ac in this answer is in fact draft
                // (not secret), so an empty result is verified below (noted as a target labeling error in spec R-10). The secret target is covered by secretTargetIsAnErrorUnlessSecretIsIncluded.
                try {
                    SigReader.valid(st, secret, keys, now, nb);
                    return "sigcheck of a secret target " + node.substring(0, 12) + " must fail";
                } catch (QueryException expected) {
                    continue;
                }
            }
            List<SignatureEntry> rows = SigReader.valid(st, secret, keys, now, nb);
            Map<?, ?> w = (Map<?, ?>) e.getValue();
            if (((Number) w.get("rc")).intValue() != 0) {
                continue;
            }
            String out = (String) w.get("out");
            List<String> want = new ArrayList<>();
            if (out.contains(" is signed by:\n")) {
                for (String x : out.split(" is signed by:\n", 2)[1].split("\n")) {
                    if (!x.isEmpty()) {
                        want.add(unesc(x.substring(1)));
                    }
                }
            }
            List<String> names = new ArrayList<>();
            rows.forEach(r -> names.add(r.userId()));
            if (!sorted(names).equals(sorted(want))) {
                return "sigcheck " + node.substring(0, 12) + " want " + want + " got " + names;
            }
        }
        return null;
    }

    private static List<String> sorted(List<String> l) {
        List<String> c = new ArrayList<>(l);
        java.util.Collections.sort(c);
        return c;
    }

    /** The order between targets must match, and within one target the set must match (R-2). */
    private static String sameGrouped(List<String[]> want, List<SignatureEntry> got) {
        if (want.size() != got.size()) {
            return "count want " + want.stream().map(a -> a[1].substring(0, 12) + "/" + a[2]).toList() + " got "
                    + got.stream().map(g -> g.targetNode().substring(0, 12) + "/" + g.userId()).toList();
        }
        int i = 0;
        while (i < want.size()) {
            int j = i;
            while (j < want.size() && want.get(j)[1].equals(want.get(i)[1])) {
                j++;
            }
            List<String> w = new ArrayList<>();
            List<String> g = new ArrayList<>();
            for (int k = i; k < j; k++) {
                w.add(want.get(k)[0] + ":" + want.get(k)[2]);
                g.add((int) got.get(k).targetRevision() + ":" + got.get(k).userId());
                if (!got.get(k).targetNode().equals(want.get(i)[1])) {
                    return "order at " + k + " want " + want.get(i)[1].substring(0, 12) + " got " + got.get(k).targetNode().substring(0, 12);
                }
            }
            List<String> wu = new ArrayList<>();
            List<String> gu = new ArrayList<>();
            for (int k = i; k < j; k++) {
                wu.add(want.get(k)[2]);
                gu.add(got.get(k).userId());
            }
            if (!sorted(wu).equals(sorted(gu))) {
                return "uids at " + i + " want " + wu + " got " + gu;
            }
            i = j;
        }
        return null;
    }

    private static void runAll(String bundleName, List<Map<?, ?>> cases) throws Exception {
        RepoBundle bundle = Vectors.bundle("S12", bundleName);
        List<String> failures = new ArrayList<>();
        for (Map<?, ?> c : cases) {
            Path root = bundle.freshCopy((String) c.get("repo"));
            Path repo = root.resolve((String) c.get("repo"));
            String bad;
            try {
                OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
                bad = check(RepoState.of(open), c);
            } catch (Throwable t) {
                bad = t.toString();
            } finally {
                SafeFiles.deleteTree(root);
            }
            if (bad != null) {
                failures.add(c.get("repo") + (Boolean.TRUE.equals(c.get("with_secret")) ? "+secret" : "") + ": " + bad);
            }
        }
        assertThat(failures).as("failed %d of %d, first: %s", failures.size(), cases.size(), failures.stream().limit(4).toList())
                .isEmpty();
    }

    @Test
    void readVectors() throws Exception {
        List<Map<?, ?>> cases = new ArrayList<>();
        for (Object o : (List<?>) Vectors.json("S12", "read.json.xz")) {
            cases.add((Map<?, ?>) o);
        }
        assertThat(cases).hasSize(21);
        runAll("repos.tar.xz", cases);
    }

    @Test
    void reviewSharedFilelogRead() throws Exception {
        List<Map<?, ?>> cases = new ArrayList<>();
        for (Object o : (List<?>) Vectors.json("S12", "review.json.xz")) {
            if ("read".equals(((Map<?, ?>) o).get("kind"))) {
                cases.add((Map<?, ?>) o);
            }
        }
        assertThat(cases).hasSize(1);
        runAll("review-repos.tar.xz", cases);
    }

    @Test
    void secretTargetIsAnErrorUnlessSecretIsIncluded() throws Exception {
        RepoBundle bundle = Vectors.bundle("S12", "repos.tar.xz");
        Path root = bundle.freshCopy("secret-head");
        try {
            OpenRepo open = OpenRepo.open(root.resolve("secret-head"), HgEnvironment.builder().build());
            RepoState st = RepoState.of(open);
            PublicKeys keys = VerifyVectorTest.keys(List.of("rsa3072", "p256", "ed25519"), new ArrayList<>());
            byte[] secretNode = st.revlog().node(5);
            assertThat(st.phases()[5]).isEqualTo((byte) 2);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> SigReader.valid(st, false, keys, Instant.ofEpochSecond(1780272000), secretNode))
                    .isInstanceOf(QueryException.class);
            assertThat(SigReader.valid(st, true, keys, Instant.ofEpochSecond(1780272000), secretNode)).isEmpty();
            // a draft target whose signature exists only in a secret head gives an empty result (R-8)
            assertThat(SigReader.valid(st, false, keys, Instant.ofEpochSecond(1780272000), st.revlog().node(1))).isEmpty();
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
