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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;

/**
 * Feeds the SSH sessions (82 cases) among the S06 recorded {@code scenarios} to {@code HgSshServer} as input bytes and
 * compares the results (specification section 11): the standard output bytes; for streamed responses only the first 4
 * bytes; for the error channel, whether the listed lines are present; for {@code unchanged}, that {@code .hg} is
 * unchanged; for {@code final}, the changesets, phases and bookmarks. To run a single scene, set the environment
 * variable {@code S06_ONLY=<part of a scene name>}.
 */
class S06SshVectorTest {
    @Test
    void sshScenes() throws Exception {
        Map<String, Object> root = io.github.search5.hg4j.internal.http.S06ScenesBridge.expected();
        RepoBundle repos = io.github.search5.hg4j.internal.http.S06ScenesBridge.repos();
        String only = System.getenv("S06_ONLY");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            String name = Json.str(sc.get("name"));
            if (!Json.str(sc.get("transport")).equals("ssh") || only != null && !name.contains(only)) {
                continue;
            }
            Path repo = io.github.search5.hg4j.internal.http.S06ScenesBridge.unpack(sc, repos);
            Path work = repo.getParent();
            try {
                String before = Boolean.TRUE.equals(sc.get("unchanged")) ? io.github.search5.hg4j.internal.http.S06ScenesBridge.stateHash(repo)
                        : null;
                Map<String, Object> opts = Json.map(sc.get("opts"));
                byte[] stdin = Base64.getDecoder().decode(Json.str(sc.get("stdin")));
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                boolean useErr = num(opts, "err") == 1;
                String detail;
                try (Hg hg = Hg.open(repo)) {
                    run(hg, opts, new ByteArrayInputStream(stdin), out, useErr ? err : null);
                    detail = check(Json.map(sc.get("expect")), out.toByteArray(), err.toByteArray());
                } catch (IOException | RuntimeException e) {
                    detail = "예외 " + e;
                }
                total++;
                if (detail != null) {
                    failures.add(name + " : " + detail);
                }
                if (before != null) {
                    total++;
                    if (!before.equals(io.github.search5.hg4j.internal.http.S06ScenesBridge.stateHash(repo))) {
                        failures.add(name + " (저장소 불변) : repository changed");
                    }
                }
                if (sc.get("final") != null) {
                    total++;
                    String now = io.github.search5.hg4j.internal.http.S06ScenesBridge.stateText(work, repo);
                    if (!now.equals(Json.str(sc.get("final")))) {
                        failures.add(name + " (끝 상태) : want " + Json.str(sc.get("final")) + " got " + now);
                    }
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        System.out.println("S06 SSH 정답: " + total + "건, 실패 " + failures.size());
        assertThat(failures).as("실패 %d/%d\n%s", failures.size(), total, String.join("\n", failures.stream().limit(25).toList()))
                .isEmpty();
    }

    private static long num(Map<String, Object> opts, String key) {
        return opts.get(key) == null ? 0 : Json.num(opts.get(key));
    }

    public static void run(Hg hg, Map<String, Object> opts, java.io.InputStream in, java.io.OutputStream out, java.io.OutputStream err)
            throws IOException {
        if (opts.get("reject") != null) {
            HgSshServer.reject(in, out, err, Json.str(opts.get("reject")));
            return;
        }
        HgHooks.Builder hb = HgHooks.builder();
        if (opts.get("pretx") != null) {
            hb.onPreTransaction(ctx -> false);
        }
        if (opts.get("prepushkey") != null) {
            hb.onPrePushkey(ctx -> false);
        }
        HgServerPolicy policy = HgServerPolicy.builder().hooks(hb.build()).readOnly(num(opts, "rosrv") == 1).build();
        HgSshServer.builder(hg, policy).build().handle(in, out, err, num(opts, "ro") == 1);
    }

    private static String clip(byte[] b) {
        return new String(b, 0, Math.min(b.length, 300), StandardCharsets.ISO_8859_1).replace("\n", "\\n");
    }

    private static byte[] ub(Object b64) {
        return Base64.getDecoder().decode(Json.str(b64));
    }

    private static boolean startsWith(byte[] a, byte[] p) {
        return a.length >= p.length && java.util.Arrays.equals(a, 0, p.length, p, 0, p.length);
    }

    static String check(Map<String, Object> want, byte[] out, byte[] err) {
        if (want.get("out") != null && !java.util.Arrays.equals(out, ub(want.get("out")))) {
            return "out want " + clip(ub(want.get("out"))) + " got " + clip(out);
        }
        if (want.get("out_prefix") != null && !startsWith(out, ub(want.get("out_prefix")))) {
            return "out prefix want " + clip(ub(want.get("out_prefix"))) + " got " + clip(out);
        }
        if (want.get("out_suffix") != null) {
            byte[] s = ub(want.get("out_suffix"));
            if (out.length < s.length || !java.util.Arrays.equals(out, out.length - s.length, out.length, s, 0, s.length)) {
                return "out suffix want " + clip(s) + " got " + clip(out);
            }
        }
        if (want.get("out_regex") != null
                && !Pattern.compile(Json.str(want.get("out_regex")), Pattern.DOTALL).matcher(new String(out, StandardCharsets.ISO_8859_1)).lookingAt()) {
            return "out regex " + Json.str(want.get("out_regex")) + " got " + clip(out);
        }
        if (Boolean.TRUE.equals(want.get("nonempty")) && out.length <= 4) {
            return "short out " + clip(out);
        }
        if (want.get("err_has") != null) {
            String e = new String(err, StandardCharsets.UTF_8);
            for (Object line : Json.list(want.get("err_has"))) {
                if (!e.contains(Json.str(line))) {
                    return "err lacks " + Json.str(line) + ", got " + e;
                }
            }
        }
        return null;
    }
}
