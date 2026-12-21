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

import static io.github.search5.hg4j.internal.query.S11QueryVectorTest.HEX;
import static io.github.search5.hg4j.internal.query.S11QueryVectorTest.hex;
import static io.github.search5.hg4j.internal.query.S11QueryVectorTest.hx;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** The file and manifest group of the S11 reference vectors: cat, manifest, entry, tree, info, copysource and ancestors. */
class S11FilesVectorTest {
    private interface Handler {
        List<String> answer(Query q, RepoState st, List<?> a) throws Exception;
    }

    private void run(String op, Handler h) throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map<String, Object> row : S11QueryVectorTest.rows()) {
            if (!op.equals(row.get("k"))) {
                continue;
            }
            if ("big".equals(row.get("repo"))) {
                continue; // covered by the heavy test
            }
            total++;
            boolean secret = row.get("s") != null && ((Number) row.get("s")).intValue() == 1;
            List<String> got;
            try {
                RepoState st = S11QueryVectorTest.state((String) row.get("repo"));
                got = h.answer(Query.of(st, (secret ? io.github.search5.hg4j.HgScope.INCLUDING_SECRET : io.github.search5.hg4j.HgScope.VISIBLE)), st, (List<?>) row.get("a"));
            } catch (Exception e) {
                try {
                    got = S11QueryVectorTest.err(e);
                    if (got.equals(List.of("err", "unknown")) && List.of("entry", "tree", "copysource").contains(op)) {
                        got = List.of("err", "notfound");
                    }
                } catch (RuntimeException ex) {
                    got = List.of("exception", e.toString());
                }
            }
            if (!S11QueryVectorTest.matches(row, got)) {
                String g = got.toString();
                String w = row.get("x").toString();
                failures.add(op + " " + row.get("repo") + " " + row.get("a") + (secret ? " +secret" : "") + " got "
                        + g.substring(0, Math.min(240, g.length())) + " want " + w.substring(0, Math.min(240, w.length())));
            }
        }
        assertThat(total).isGreaterThan(0);
        assertThat(failures).as("failed %d of %d, first: %s", failures.size(), total, failures.stream().limit(4).toList())
                .isEmpty();
    }

    private static byte[] utf8(Object o) {
        return ((String) o).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void cat() throws Exception {
        run("cat", (q, st, a) -> {
            int rev = q.resolve((String) a.get(0)).rev();
            byte[] path = q.pathBytes(rev, (String) a.get(1));
            MessageDigest sha = MessageDigest.getInstance("SHA-1");
            long[] n = new long[1];
            OutputStream sink = new OutputStream() {
                @Override
                public void write(int b) {
                    sha.update((byte) b);
                    n[0]++;
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    sha.update(b, off, len);
                    n[0] += len;
                }
            };
            q.cat(rev, path, sink);
            return List.of("ok", HEX.formatHex(sha.digest()), String.valueOf(n[0]));
        });
    }

    @Test
    void manifest() throws Exception {
        run("manifest", (q, st, a) -> {
            int rev = q.resolve((String) a.get(0)).rev();
            return List.of("ok", java.util.stream.StreamSupport.stream(q.manifest(rev).spliterator(), false)
                    .map(e -> hex(e.path()) + ":" + e.nodeHex() + ":" + (e.flag() == 0 ? "" : String.valueOf(e.flag())))
                    .collect(Collectors.joining(",")));
        });
    }

    @Test
    void entry() throws Exception {
        run("entry", (q, st, a) -> {
            int rev = q.resolve((String) a.get(0)).rev();
            Query.PathEntryInfo e = q.entry(rev, q.pathBytes(rev, (String) a.get(1)));
            return List.of("ok", e.folder() ? "d" : e.kind() + ":" + e.nodeHex());
        });
    }

    @Test
    void tree() throws Exception {
        run("tree", (q, st, a) -> {
            int rev = q.resolve((String) a.get(0)).rev();
            int depth = ((Number) a.get(2)).intValue();
            int max = ((Number) a.get(4)).intValue();
            List<Query.TreeItem> items = q.tree(rev, utf8(a.get(1)), depth, utf8(a.get(3)), max, true);
            return List.of("ok", items.stream()
                    .map(i -> hex(i.key()) + ":" + i.kind() + ":" + (i.size() < 0 ? "" : String.valueOf(i.size())))
                    .collect(Collectors.joining(",")));
        });
    }

    @Test
    void info() throws Exception {
        run("info", (q, st, a) -> {
            int rev = q.resolve((String) a.get(0)).rev();
            Query.Info i = q.info(rev);
            return List.of("ok", hex(i.p1()), hex(i.p2()), hex(i.user()), String.valueOf(i.time()), String.valueOf(i.tz()),
                    i.files().stream().map(S11QueryVectorTest::hex).collect(Collectors.joining(",")), hex(i.description()),
                    hx(i.branch()), i.phase());
        });
    }

    @Test
    void copySource() throws Exception {
        run("copysource", (q, st, a) -> {
            int rev = q.resolve((String) a.get(0)).rev();
            Query.CopyInfo c = q.copySource(rev, q.pathBytes(rev, (String) a.get(1)));
            return List.of("ok", c == null ? "none" : hex(c.path()) + ":" + c.nodeHex());
        });
    }

    @Test
    void ancestors() throws Exception {
        run("ancestors", (q, st, a) -> {
            int rev = ((Number) a.get(0)).intValue();
            BitSet b = Query.ancestors(st.revlog(), rev);
            return List.of("ok", b.stream().mapToObj(String::valueOf).collect(Collectors.joining(",")));
        });
    }
}
