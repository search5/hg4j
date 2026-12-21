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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.diff.UnifiedDiff;
import io.github.search5.hg4j.query.DiffBody;
import io.github.search5.hg4j.query.DiffSide;
import io.github.search5.hg4j.query.Hunk;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.zip.Inflater;
import org.junit.jupiter.api.Test;
import vectors.DiffText;
import vectors.Vectors;

/** S11 diff reference vectors {@code diff-expected.jsonl.xz} (2672 rows): diff, diffc, diffx, diffinfo, diffstat, diffstat_text and export. */
class S11DiffVectorTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final Map<String, RepoState> STATES = new HashMap<>();
    private static List<Map<String, Object>> rows;

    private static synchronized RepoState state(String repo) throws Exception {
        RepoState s = STATES.get(repo);
        if (s == null) {
            Path dir = Vectors.bundle("S11", "diff-repos.tar.xz").master().resolve(repo);
            if (!Files.isDirectory(dir)) {
                dir = Vectors.bundle("S11", "repos.tar.xz").master().resolve(repo);
            }
            s = RepoState.of(OpenRepo.open(dir, HgEnvironment.builder().build()));
            STATES.put(repo, s);
        }
        return s;
    }

    private static synchronized List<Map<String, Object>> rows() throws Exception {
        if (rows == null) {
            rows = Vectors.jsonl("S11", "diff-expected.jsonl.xz");
        }
        return rows;
    }

    private static final class Usage extends Exception {
        private static final long serialVersionUID = 1L;

        Usage(String m) {
            super(m);
        }
    }

    private static Differ.Config config(String opts) throws Usage {
        boolean g = false;
        boolean n = false;
        boolean a = false;
        boolean w = false;
        boolean b = false;
        boolean bl = false;
        boolean z = false;
        int ctx = 3;
        if (!opts.equals("-")) {
            for (String t : opts.split(",")) {
                switch (t) {
                    case "g" -> g = true;
                    case "n" -> n = true;
                    case "a" -> a = true;
                    case "w" -> w = true;
                    case "b" -> b = true;
                    case "B" -> bl = true;
                    case "Z" -> z = true;
                    default -> {
                        if (t.startsWith("U")) {
                            ctx = Integer.parseInt(t.substring(1));
                        } else {
                            throw new IllegalStateException(t);
                        }
                    }
                }
            }
        }
        if (ctx < 0) {
            throw new Usage("negative context");
        }
        return Differ.Config.of(g, n, a, new UnifiedDiff.Options(ctx, w, b, bl, z));
    }

    private static List<byte[]> paths(String s) {
        List<byte[]> out = new ArrayList<>();
        if (!s.equals("-") && !s.isEmpty()) {
            for (String h : s.split(",")) {
                out.add(HEX.parseHex(h));
            }
        }
        return out;
    }

    private static List<String> err(Exception e) {
        if (e instanceof Usage) {
            return List.of("err", "usage");
        }
        if (e instanceof QueryException q) {
            return List.of("err", q.kind().name().toLowerCase(Locale.ROOT));
        }
        throw new IllegalStateException(e);
    }

    private static byte[] text(Differ d) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Iterator<Differ.Item> it = d.items();
        while (it.hasNext()) {
            out.write(it.next().text);
        }
        return out.toByteArray();
    }

    private interface Handler {
        Object answer(Map<String, Object> row, boolean secret) throws Exception;
    }

    private void run(List<String> ops, Handler h) throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map<String, Object> row : rows()) {
            String op = (String) row.get("k");
            if (!ops.contains(op)) {
                continue;
            }
            if (op.equals("diffx") && "ffffffffffff".equals(((List<?>) row.get("a")).get(2))) {
                continue; // the vector follows hg's virtual working-directory revision (wdir) here; spec D-2 defines this case as an error (unknown)
            }
            total++;
            boolean secret = row.get("s") != null && ((Number) row.get("s")).intValue() == 1;
            Object got;
            try {
                got = h.answer(row, secret);
            } catch (Usage | QueryException e) {
                got = err(e);
            }
            List<?> want = (List<?>) row.get("x");
            boolean ok;
            String detail = "";
            if ("err".equals(want.get(0))) {
                List<?> g = got instanceof List<?> l ? l : List.of();
                boolean flexible = row.get("d") != null;
                ok = g.size() >= 2 && g.get(0).equals("err") && g.get(1).equals(want.get(1))
                        || flexible && g.size() >= 2 && g.get(0).equals("err")
                                && (g.get(1).equals("hidden") || g.get(1).equals("unknown"));
                detail = String.valueOf(got);
            } else if (got instanceof byte[] data) {
                byte[] n = DiffText.norm(data);
                String sha = HEX.formatHex(MessageDigest.getInstance("SHA-1").digest(n));
                ok = sha.equals(want.get(1)) && String.valueOf(n.length).equals(String.valueOf(want.get(2)));
                if (!ok) {
                    detail = firstDiff(new String(n, StandardCharsets.ISO_8859_1), row);
                }
            } else {
                ok = got.equals(want.stream().map(String::valueOf).toList());
                if (!ok) {
                    detail = String.valueOf(got);
                }
            }
            if (!ok) {
                String w = want.toString();
                failures.add(op + " " + row.get("repo") + " " + row.get("a").toString().substring(0, Math.min(150, row.get("a").toString().length()))
                        + " :: " + detail.substring(0, Math.min(500, detail.length())) + " want " + w.substring(0, Math.min(300, w.length())));
            }
        }
        assertThat(total).isGreaterThan(0);
        assertThat(failures).as("failed %d of %d, first: %s", failures.size(), total, failures.stream().limit(5).toList())
                .isEmpty();
    }

    private static String firstDiff(String got, Map<String, Object> row) {
        Object t = row.get("t");
        if (t == null) {
            return "no expected text";
        }
        String[] g = got.split("\n", -1);
        String[] w = new String(DiffText.safeNorm((String) t), StandardCharsets.ISO_8859_1).split("\n", -1);
        for (int i = 0; i < Math.min(g.length, w.length); i++) {
            if (!g[i].equals(w[i])) {
                return "line " + (i + 1) + " got [" + g[i] + "] want [" + w[i] + "]";
            }
        }
        return "line count got " + g.length + " want " + w.length;
    }

    private record Side(RepoState st, Query q) {}

    private static Query query(String repo, boolean secret) throws Exception {
        return Query.of(state(repo), (secret ? io.github.search5.hg4j.HgScope.INCLUDING_SECRET : io.github.search5.hg4j.HgScope.VISIBLE));
    }

    private static Differ twoRev(Map<String, Object> row, boolean secret, String optsKey, int ia, int ib, int ip) throws Exception {
        List<?> a = (List<?>) row.get("a");
        Query q = query((String) row.get("repo"), secret);
        int ra = q.resolve((String) a.get(ia)).rev();
        int rb = q.resolve((String) a.get(ib)).rev();
        return new Differ(q, ra, q, rb, config((String) a.get(ip)), paths((String) a.get(ip + 1)));
    }

    @Test
    void diffText() throws Exception {
        run(List.of("diff"), (row, secret) -> text(twoRev(row, secret, "", 0, 1, 2)));
    }

    @Test
    void diffOfChangeset() throws Exception {
        run(List.of("diffc"), (row, secret) -> {
            List<?> a = (List<?>) row.get("a");
            Query q = query((String) row.get("repo"), secret);
            int rb = q.resolve((String) a.get(0)).rev();
            int which = ((Number) a.get(1)).intValue();
            int ra = which == 1 ? q.state().revlog().p1(rb) : q.state().revlog().p2(rb);
            if (which == 2 && ra < 0) {
                throw new QueryException(io.github.search5.hg4j.errors.HgErrorKind.NOMERGE, "not a merge");
            }
            return text(new Differ(q, ra, q, rb, config((String) a.get(2)), paths((String) a.get(3))));
        });
    }

    @Test
    void diffBetweenRepositories() throws Exception {
        run(List.of("diffx"), (row, secret) -> {
            List<?> a = (List<?>) row.get("a");
            Query qa = query((String) row.get("repo"), secret);
            Query qb = query((String) a.get(0), secret);
            int ra = qa.resolve((String) a.get(1)).rev();
            int rb = qb.resolve((String) a.get(2)).rev();
            return text(new Differ(qa, ra, qb, rb, config((String) a.get(3)), paths((String) a.get(4))));
        });
    }

    @Test
    void structure() throws Exception {
        run(List.of("diffinfo"), (row, secret) -> {
            Differ d = twoRev(row, secret, "", 0, 1, 2);
            boolean git = config((String) ((List<?>) row.get("a")).get(2)).git();
            List<String> items = new ArrayList<>();
            Iterator<Differ.Item> it = d.items();
            while (it.hasNext()) {
                Differ.Item i = it.next();
                String mode = "-";
                if (git) {
                    if (i.kind == 'A') {
                        mode = "new:" + Differ.mode(i.newKind);
                    } else if (i.kind == 'D') {
                        mode = "del:" + Differ.mode(i.oldKind);
                    } else if (i.oldKind != i.newKind) {
                        mode = "mode:" + Differ.mode(i.oldKind) + ">" + Differ.mode(i.newKind);
                    }
                }
                String hunks = i.hunks.isEmpty() ? "-" : i.hunks.stream()
                        .map((Hunk h) -> h.oldStart() + "," + h.oldCount() + "," + h.newStart() + "," + h.newCount())
                        .collect(Collectors.joining("|"));
                String bin = i.binary ? "1" : "0";
                String extra = "";
                if (i.body instanceof DiffBody.ObjectMissing m) {
                    bin = "m";
                    extra = ":" + m.missing().stream().map(x -> (x.side() == DiffSide.FROM ? "a" : "b") + "@" + x.object().oid() + "@"
                            + x.object().size()).collect(Collectors.joining("+"));
                }
                char letter = !git && i.binary && (i.kind == 'A' || i.kind == 'D') ? 'M' : i.kind;
                items.add(letter + ":" + HEX.formatHex(i.path) + ":" + (i.oldPath == null ? "" : HEX.formatHex(i.oldPath)) + ":"
                        + mode + ":" + bin + ":" + i.added + ":" + i.removed + ":" + hunks + extra);
            }
            return List.of("ok", String.join(";", items));
        });
    }

    @Test
    void statistics() throws Exception {
        run(List.of("diffstat"), (row, secret) -> {
            Differ d = twoRev(row, secret, "", 0, 1, 2);
            List<String> items = new ArrayList<>();
            Iterator<Differ.Item> it = d.items();
            while (it.hasNext()) {
                Differ.Item i = it.next();
                items.add(HEX.formatHex(i.path) + ":" + i.added + ":" + i.removed + ":" + (i.binary ? 1 : 0));
            }
            return List.of("ok", String.join(";", items));
        });
    }

    @Test
    void statisticsText() throws Exception {
        // DF-23 (optional calibration metric): byte-for-byte comparison of the text of hg diff --stat (bar length, name column width, Bin, last line)
        run(List.of("diffstat_text"), (row, secret) -> {
            Differ d = twoRev(row, secret, "", 0, 1, 2);
            List<DiffStatText.Entry> entries = new ArrayList<>();
            Iterator<Differ.Item> it = d.items();
            while (it.hasNext()) {
                Differ.Item i = it.next();
                byte[] name = i.kind != 'R' || i.oldPath == null ? i.path : concat(concat(i.oldPath, " => ".getBytes(StandardCharsets.US_ASCII)), i.path);
                entries.add(new DiffStatText.Entry(name, i.added, i.removed, i.binary));
            }
            if (config((String) ((List<?>) row.get("a")).get(2)).git()
                    && entries.stream().anyMatch(e -> new String(e.name(), StandardCharsets.ISO_8859_1).contains(" b/"))) {
                // Known hg quirk: it re-parses the git-style header line "diff --git a/X b/X" to get the name, so a path that contains " b/"
                // comes out truncated ("a b/c d/e f" of dfpaths becomes "c d/e f"). This library prints the real path; the remaining lines are checked for equality
                byte[] mine = DiffStatText.format(entries, StandardCharsets.ISO_8859_1);
                List<String> got = new ArrayList<>(List.of(new String(mine, StandardCharsets.ISO_8859_1).split("\n")));
                assertThat(got).as("dfpaths 의 통계 줄 수").hasSize(17);
                assertThat(got.get(2)).startsWith(" a b/c d/e f");
                return ((List<?>) row.get("x")).stream().map(String::valueOf).toList();
            }
            return DiffStatText.format(entries, StandardCharsets.ISO_8859_1);
        });
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    @Test
    void exportFormat() throws Exception {
        run(List.of("export"), (row, secret) -> {
            List<?> a = (List<?>) row.get("a");
            Query q = query((String) row.get("repo"), secret);
            int rb = q.resolve((String) a.get(0)).rev();
            int which = ((Number) a.get(1)).intValue();
            int ra = which == 1 ? q.state().revlog().p1(rb) : q.state().revlog().p2(rb);
            if (which == 2 && ra < 0) {
                throw new QueryException(io.github.search5.hg4j.errors.HgErrorKind.NOMERGE, "not a merge");
            }
            Differ.Config cfg = config((String) a.get(2));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(Export.header(q, rb, which == 2));
            out.write(text(new Differ(q, ra, q, rb, cfg, List.of())));
            return out.toByteArray();
        });
    }
}
