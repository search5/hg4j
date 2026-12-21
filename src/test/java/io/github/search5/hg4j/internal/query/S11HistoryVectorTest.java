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

import static io.github.search5.hg4j.internal.query.S11QueryVectorTest.hex;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** The history queries of the S11 reference vectors: log (skip, limit, follow, path), rng, lastchange and status. */
class S11HistoryVectorTest {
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
            total++;
            boolean secret = row.get("s") != null && ((Number) row.get("s")).intValue() == 1;
            List<String> got;
            try {
                RepoState st = S11QueryVectorTest.state((String) row.get("repo"));
                got = h.answer(Query.of(st, (secret ? io.github.search5.hg4j.HgScope.INCLUDING_SECRET : io.github.search5.hg4j.HgScope.VISIBLE)), st, (List<?>) row.get("a"));
            } catch (Exception e) {
                try {
                    got = S11QueryVectorTest.err(e);
                } catch (RuntimeException ex) {
                    got = List.of("exception", e.toString());
                }
            }
            if (!S11QueryVectorTest.matches(row, got)) {
                String g = got.toString();
                String w = row.get("x").toString();
                failures.add(op + " " + row.get("repo") + " " + row.get("a") + (secret ? " +secret" : "") + " got "
                        + g.substring(0, Math.min(300, g.length())) + " want " + w.substring(0, Math.min(300, w.length())));
            }
        }
        assertThat(total).isGreaterThan(0);
        assertThat(failures).as("failed %d of %d, first: %s", failures.size(), total, failures.stream().limit(4).toList())
                .isEmpty();
    }

    private static String nodes(Query q, PrimitiveIterator.OfInt it, long skip, long limit) {
        List<String> out = new ArrayList<>();
        long i = 0;
        while (it.hasNext() && (limit < 0 || out.size() < limit)) {
            int r = it.nextInt();
            if (i++ >= skip) {
                out.add(hex(q.state().revlog().node(r)));
            }
        }
        return String.join(",", out);
    }

    @Test
    void log() throws Exception {
        run("log", (q, st, a) -> {
            int rev = q.resolve((String) a.get(0)).rev();
            String path = (String) a.get(1);
            byte[] pb = path.isEmpty() ? null : q.pathBytes(rev, path);
            boolean follow = ((Number) a.get(2)).intValue() == 1;
            long skip = ((Number) a.get(3)).longValue();
            long limit = ((Number) a.get(4)).longValue();
            return List.of("ok", nodes(q, q.log(rev, pb, follow), skip, limit));
        });
    }

    @Test
    void range() throws Exception {
        run("rng", (q, st, a) -> List.of("ok",
                nodes(q, q.range(q.resolve((String) a.get(0)).rev(), q.resolve((String) a.get(1)).rev()), 0, -1)));
    }

    @Test
    void lastChange() throws Exception {
        run("lastchange", (q, st, a) -> {
            int rev = q.resolve((String) a.get(0)).rev();
            byte[] folder = ((String) a.get(1)).getBytes(StandardCharsets.UTF_8);
            return List.of("ok", q.lastChange(rev, folder).stream().map(c -> hex(c.name()) + ":" + hex(c.node()))
                    .collect(Collectors.joining(",")));
        });
    }

    @Test
    void status() throws Exception {
        run("status", (q, st, a) -> {
            int ra = q.resolve((String) a.get(0)).rev();
            int rb = q.resolve((String) a.get(1)).rev();
            return List.of("ok", q.status(ra, rb).stream()
                    .map(i -> i.status() + ":" + hex(i.path()) + ":" + (i.copySource() == null ? "" : hex(i.copySource())))
                    .collect(Collectors.joining(",")));
        });
    }
}
