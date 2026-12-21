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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.LfsServing;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.zip.InflaterInputStream;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;

/**
 * Sends the HTTP part of the S06 reference {@code scenarios} (318 raw request steps, excluding record-only steps) to {@link HgHttpServer} on the minimal test servlet container and compares the results.
 * The comparison follows specification section 11: status, media type, compression, the first 4 bytes after decompression (stream), and otherwise the body bytes. The body of a refusal (any status other than 200)
 * is not examined. To run a single scene, set the environment variable {@code S06_ONLY=<part of the name>}. The LFS batch and object PUT steps (lfs-batch-readonly#0, pretx-deny#3) are served by S09 serving
 * and replayed like all other steps.
 */
class S06HttpVectorTest {
    @Test
    void httpScenes() throws Exception {
        Map<String, Object> root = S06Scenes.expected();
        RepoBundle repos = S06Scenes.repos();
        String only = System.getenv("S06_ONLY");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            String name = Json.str(sc.get("name"));
            if (!Json.str(sc.get("transport")).equals("http") || only != null && !name.contains(only)) {
                continue;
            }
            Path repo = S06Scenes.unpack(sc, repos);
            Path work = repo.getParent();
            try {
                String before = Boolean.TRUE.equals(sc.get("unchanged")) ? S06Scenes.stateHash(repo) : null;
                try (Hg hg = Hg.open(repo); MiniContainer c = new MiniContainer(servletFor(hg, Json.map(sc.get("opts"))))) {
                    List<Object> steps = Json.list(sc.get("steps"));
                    for (int i = 0; i < steps.size(); i++) {
                        Map<String, Object> step = Json.map(steps.get(i));
                        if (Boolean.TRUE.equals(step.get("record"))) {
                            continue;
                        }
                        total++;
                        String ident = name + "#" + i + " " + Json.str(step.get("m")) + " " + clip(Json.str(step.get("path")));
                        String detail;
                        try {
                            detail = checkStep(c.port(), step);
                        } catch (Exception | AssertionError e) {
                            detail = "예외 " + e;
                        }
                        if (detail != null) {
                            failures.add(ident + " : " + detail);
                        }
                    }
                }
                if (before != null) {
                    total++;
                    if (!before.equals(S06Scenes.stateHash(repo))) {
                        failures.add(name + " (저장소 불변) : repository changed");
                    }
                }
                if (sc.get("final") != null) {
                    total++;
                    String now = S06Scenes.stateText(work, repo);
                    if (!now.equals(Json.str(sc.get("final")))) {
                        failures.add(name + " (끝 상태) : want " + Json.str(sc.get("final")) + " got " + now);
                    }
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        System.out.println("S06 HTTP 정답: " + total + "단계, 실패 " + failures.size());
        assertThat(failures).as("실패 %d/%d\n%s", failures.size(), total, String.join("\n", failures.stream().limit(25).toList()))
                .isEmpty();
    }

    private static String clip(String s) {
        return s.length() > 90 ? s.substring(0, 90) + "..." : s;
    }

    /** Servlet that maps the section 11 opts of the specification to server configuration and, for each request, first calls {@code isWriteRequest} and reports the result in a header. */
    static MiniContainer.Servlet servletFor(Hg hg, Map<String, Object> opts) {
        HgHttpServer server = buildServer(hg, opts);
        return (req, res) -> {
            try {
                res.setHeader("X-Test-Write", server.isWriteRequest(req) ? "1" : "0");
            } catch (IOException | RuntimeException e) {
                // if isWriteRequest throws, no header is set
            }
            server.service(req, res);
        };
    }

    static HgHttpServer buildServer(Hg hg, Map<String, Object> opts) {
        boolean ro = num(opts, "ro") == 1;
        HgHooks.Builder hb = HgHooks.builder();
        if (opts.get("pretx") != null) {
            hb.onPreTransaction(ctx -> false);
        }
        if (opts.get("prepushkey") != null) {
            hb.onPrePushkey(ctx -> false);
        }
        HgServerPolicy policy = HgServerPolicy.builder().hooks(hb.build()).readOnly(ro).build();
        HgHttpServer.Builder b = HgHttpServer.builder(hg, policy);
        b.enforceWebPermissions(num(opts, "enforce") == 1);
        b.allowAnonymousPush(num(opts, "anon") == 1);
        b.allowBatchedWrites(num(opts, "batched") == 1);
        if (num(opts, "userhdr") == 1) {
            b.remoteUser(r -> r.getHeader("X-Test-User"));
        }
        if (num(opts, "rohdr") == 1) {
            b.readOnlyResolver((HttpServletRequest r) -> "1".equals(r.getHeader("X-Test-RO")));
        }
        if (opts.get("base") != null) {
            b.basePath(Json.str(opts.get("base")));
        }
        if (opts.get("lfs") != null) {
            b.lfsServing(num(opts, "lfs") == 1 ? LfsServing.ENABLED : LfsServing.DISABLED);
        }
        return b.build();
    }

    private static long num(Map<String, Object> opts, String key) {
        return opts.get(key) == null ? 0 : Json.num(opts.get(key));
    }

    // ------------------------------------------------------------------ one step

    static String checkStep(int port, Map<String, Object> step) throws Exception {
        List<String[]> headers = new ArrayList<>();
        for (Object h : Json.list(step.get("headers"))) {
            List<Object> kv = Json.list(h);
            headers.add(new String[] {Json.str(kv.get(0)), Json.str(kv.get(1))});
        }
        byte[] body = step.get("body") == null ? null : Base64.getDecoder().decode(Json.str(step.get("body")));
        RawHttp.Response r = RawHttp.send(port, Json.str(step.get("m")), Json.str(step.get("path")), headers, body);
        String d = match(Json.map(step.get("expect")), r, step.get("stream"));
        if (d == null && step.get("w") != null) {
            String got = r.header("x-test-write");
            if (!String.valueOf(Json.num(step.get("w"))).equals(got)) {
                d = "isWriteRequest want " + Json.num(step.get("w")) + " got " + got;
            }
        }
        return d;
    }

    private static String ub(Object b64) {
        return new String(Base64.getDecoder().decode(Json.str(b64)), StandardCharsets.ISO_8859_1);
    }

    private static String clipBytes(byte[] b) {
        String s = new String(b, 0, Math.min(b.length, 120), StandardCharsets.ISO_8859_1).replace("\n", "\\n");
        return s;
    }

    private static String match(Map<String, Object> want, RawHttp.Response r, Object stream) throws Exception {
        for (Map.Entry<String, Object> e : want.entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            switch (k) {
                case "status" -> {
                    List<Long> ok = new ArrayList<>();
                    if (v instanceof List<?> l) {
                        l.forEach(x -> ok.add(((Number) x).longValue()));
                    } else {
                        ok.add(((Number) v).longValue());
                    }
                    if (!ok.contains((long) r.status())) {
                        return "status want " + ok + " got " + r.status() + " " + clipBytes(r.body());
                    }
                }
                case "body_prefix" -> {
                    if (!r.text().startsWith(ub(v))) {
                        return "body prefix want " + ub(v) + " got " + clipBytes(r.body());
                    }
                }
                default -> { }
            }
        }
        if (r.truncated()) {
            return "truncated response";
        }
        int status = r.status();
        if (status != 200) {
            return null;
        }
        String ct = r.header("content-type");
        ct = ct == null ? "" : ct.split(";")[0];
        String media = switch (ct) {
            case "application/mercurial-0.1" -> "0.1";
            case "application/mercurial-0.2" -> "0.2";
            case "application/hg-error" -> "error";
            case "application/vnd.git-lfs+json" -> "lfs-json";
            case "application/octet-stream" -> "octet";
            default -> ct;
        };
        if (want.get("ct") != null && !Json.str(want.get("ct")).equals(media)) {
            return "ct want " + want.get("ct") + " got " + media + " headers " + r.headers();
        }
        byte[] body = r.body();
        String engine = null;
        if (stream != null && !Boolean.FALSE.equals(stream) && (media.equals("0.1") || media.equals("0.2")) && !"raw".equals(stream)) {
            if (media.equals("0.2")) {
                int n = body[0] & 0xff;
                engine = new String(body, 1, n, StandardCharsets.ISO_8859_1);
                body = java.util.Arrays.copyOfRange(body, 1 + n, body.length);
            } else {
                engine = "zlib";
            }
            body = switch (engine) {
                case "zlib" -> new InflaterInputStream(new ByteArrayInputStream(body)).readNBytes(4);
                case "zstd" -> io.github.search5.hg4j.internal.compress.ZstdCodec.DEFAULT
                        .decompress(new ByteArrayInputStream(body), 31).readNBytes(4);
                default -> java.util.Arrays.copyOf(body, Math.min(4, body.length));
            };
            if (want.get("engine") != null && !Json.str(want.get("engine")).equals(engine)) {
                return "engine want " + want.get("engine") + " got " + engine;
            }
            if (want.get("magic") != null && !ub(want.get("magic")).equals(new String(body, StandardCharsets.ISO_8859_1))) {
                return "magic want " + ub(want.get("magic")) + " got " + clipBytes(body);
            }
            return null;
        }
        if ("raw".equals(stream)) {
            if (want.get("prefix") != null && !ub(want.get("prefix")).equals(new String(body, 0, Math.min(2, body.length),
                    StandardCharsets.ISO_8859_1))) {
                return "prefix want " + ub(want.get("prefix")) + " got " + clipBytes(body);
            }
            return null;
        }
        if (want.get("body") != null && !ub(want.get("body")).equals(new String(body, StandardCharsets.ISO_8859_1))) {
            return "body want " + clipBytes(Base64.getDecoder().decode(Json.str(want.get("body")))) + " got " + clipBytes(body);
        }
        return null;
    }
}
