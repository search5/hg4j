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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/** The S11 expected answers in {@code expected.jsonl.xz} for name resolution, tip, bookmarks, tags, branches and heads. */
class S11QueryVectorTest {
    static final HexFormat HEX = HexFormat.of();

    interface Handler {
        List<String> answer(Query q, RepoState st, List<?> a) throws Exception;
    }

    private static Path master;
    private static final Map<String, RepoState> STATES = new HashMap<>();
    private static List<Map<String, Object>> rows;

    static synchronized RepoState state(String repo) throws Exception {
        if (master == null) {
            master = Vectors.bundle("S11", "repos.tar.xz").master();
        }
        RepoState s = STATES.get(repo);
        if (s == null) {
            s = RepoState.of(OpenRepo.open(master.resolve(repo), HgEnvironment.builder().build()));
            STATES.put(repo, s);
        }
        return s;
    }

    static synchronized List<Map<String, Object>> rows() throws IOException {
        if (rows == null) {
            rows = Vectors.jsonl("S11", "expected.jsonl.xz");
        }
        return rows;
    }

    static String hx(String s) {
        return HEX.formatHex(s.getBytes(StandardCharsets.UTF_8));
    }

    static String hex(byte[] b) {
        return HEX.formatHex(b);
    }

    static List<String> err(Exception e) {
        if (e instanceof QueryException q) {
            String kind = switch (q.kind()) {
                case NOT_A_FOLDER -> "notdir";
                default -> q.kind().name().toLowerCase(Locale.ROOT);
            };
            return List.of("err", kind);
        }
        if (e instanceof io.github.search5.hg4j.internal.error.RepoFormatException r) {
            return List.of("err", "error");
        }
        throw new IllegalStateException(e);
    }

    /** Same comparison as the replayer: the error kind must match, and for secret changesets in the default scope hidden or unknown is also accepted. */
    static boolean matches(Map<String, Object> row, List<String> got) {
        List<?> want = (List<?>) row.get("x");
        String k = (String) row.get("k");
        if ("err".equals(want.get(0))) {
            boolean ok = got.size() >= 2 && got.get(0).equals("err") && got.get(1).equals(want.get(1))
                    || (k.equals("cat") || k.equals("manifest")) && got.get(0).equals("err");
            boolean flexible = Boolean.TRUE.equals(row.get("d")) || row.get("d") != null && ((Number) row.get("d")).intValue() == 1;
            boolean dec = row.get("dec") != null && ((Number) row.get("dec")).intValue() == 1;
            return ok || flexible && !dec && got.get(0).equals("err")
                    && (got.get(1).equals("hidden") || got.get(1).equals("unknown"));
        }
        if (want.size() == 2 && "".equals(want.get(1)) && got.equals(List.of("ok"))) {
            return true;
        }
        return got.equals(want.stream().map(String::valueOf).toList());
    }

    private void run(List<String> ops, Handler h) throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map<String, Object> row : rows()) {
            String k = (String) row.get("k");
            if (!ops.contains(k)) {
                continue;
            }
            total++;
            boolean secret = row.get("s") != null && ((Number) row.get("s")).intValue() == 1;
            List<String> got;
            try {
                RepoState st = state((String) row.get("repo"));
                got = h.answer(Query.of(st, (secret ? io.github.search5.hg4j.HgScope.INCLUDING_SECRET : io.github.search5.hg4j.HgScope.VISIBLE)), st, (List<?>) row.get("a"));
            } catch (Exception e) {
                try {
                    got = err(e);
                } catch (RuntimeException ex) {
                    got = List.of("exception", e.toString());
                }
            }
            if (!matches(row, got)) {
                failures.add(row.get("k") + " " + row.get("repo") + " " + row.get("a") + (secret ? " +secret" : "")
                        + " got " + got.toString().substring(0, Math.min(200, got.toString().length())) + " want "
                        + row.get("x").toString().substring(0, Math.min(200, row.get("x").toString().length())));
            }
        }
        assertThat(total).isGreaterThan(0);
        assertThat(failures).as("failed %d of %d, first: %s", failures.size(), total,
                failures.stream().limit(4).toList()).isEmpty();
    }

    private static List<String> ok(String v) {
        return List.of("ok", v);
    }

    @Test
    void tip() throws Exception {
        run(List.of("tip"), (q, st, a) -> ok(hex(q.tip())));
    }

    @Test
    void resolve() throws Exception {
        run(List.of("resolve"), (q, st, a) -> ok(hex(q.resolve((String) a.get(0)).node())));
    }

    @Test
    void prefixOnly() throws Exception {
        run(List.of("prefix"), (q, st, a) -> ok(hex(q.resolvePrefix((String) a.get(0)).node())));
    }

    @Test
    void revlogResolve() throws Exception {
        run(List.of("revlog_resolve"), (q, st, a) -> {
            byte[] n = Query.revlogResolve(st, (String) a.get(0));
            return ok(n == null ? "none" : hex(n));
        });
    }

    @Test
    void bookmarks() throws Exception {
        run(List.of("bookmarks"), (q, st, a) -> ok(q.bookmarks().stream().map(b -> hx(b.name()) + ":" + hex(b.node()))
                .collect(Collectors.joining(","))));
    }

    @Test
    void tags() throws Exception {
        run(List.of("tags"), (q, st, a) -> ok(q.tags().stream()
                .map(t -> hx(t.name()) + ":" + hex(t.node()) + ":" + (t.local() ? 1 : 0)).collect(Collectors.joining(","))));
    }

    @Test
    void privateTagVisibility() throws Exception {
        run(List.of("tagvis"), (q, st, a) -> ok(q.tags().stream()
                .map(t -> hx(t.name()) + ":" + hex(t.node()) + ":" + (t.local() ? 1 : 0) + ":" + (t.priv() ? "priv" : "pub"))
                .collect(Collectors.joining(","))));
        run(List.of("tagof"), (q, st, a) -> {
            Query.TagEntry t = q.tagOf((String) a.get(0));
            return List.of("ok", hex(t.node()), t.local() ? "1" : "0", t.priv() ? "priv" : "pub");
        });
    }

    @Test
    void branches() throws Exception {
        run(List.of("branches"), (q, st, a) -> ok(q.branches(((Number) a.get(0)).intValue() == 1).stream()
                .map(b -> hx(b.name()) + ":" + hex(b.node()) + ":" + b.state().name().toLowerCase(Locale.ROOT))
                .collect(Collectors.joining(","))));
    }

    @Test
    void heads() throws Exception {
        run(List.of("heads"), (q, st, a) -> ok(q.heads((String) a.get(0), ((Number) a.get(1)).intValue() == 1).stream()
                .map(S11QueryVectorTest::hex).collect(Collectors.joining(","))));
    }
}
