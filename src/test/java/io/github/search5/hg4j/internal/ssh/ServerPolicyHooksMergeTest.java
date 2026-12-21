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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.http.ServerFixture;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Directly checks the rules for merging the server policy {@code HgServerPolicy.hooks()} with the environment {@code
 * HgEnvironment.hooks} (00 3.3, HgHooks documentation). For the same name the request (policy) side wins; names absent
 * from the policy are taken from the environment; unnamed hooks run in environment order and then policy order; and if
 * an earlier hook rejects, the later ones do not run.
 */
class ServerPolicyHooksMergeTest {
    private static final String NODE = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";
    private static final String PUSHKEY = "pushkey\nnamespace 9\nbookmarkskey 1\nkold 0\nnew 40\n" + NODE;
    private static final String RC = ServerFixture.BASE_RC + "[hooks]\nprepushkey.a = java:guard\nprepushkey.b = java:envonly\n";

    private static String push(HgSshServer s) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        s.handle(new ByteArrayInputStream(PUSHKEY.getBytes(StandardCharsets.ISO_8859_1)), out, null, false);
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    @Test
    void sameNameRequestWinsOtherNamesComeFromEnvironmentAndUnnamedRunEnvironmentFirst() throws Exception {
        List<String> calls = new ArrayList<>();
        HgEnvironment env = HgEnvironment.builder().hooks(HgHooks.builder()
                .named("guard", c -> { calls.add("env-guard"); return true; })
                .named("envonly", c -> { calls.add("env-envonly"); return true; })
                .onPrePushkey(c -> { calls.add("env-unnamed"); return true; })
                .build()).build();
        HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder()
                .named("guard", c -> { calls.add("req-guard"); return true; })
                .onPrePushkey(c -> { calls.add("req-unnamed"); return true; })
                .build()).build();
        try (ServerFixture fx = ServerFixture.of("W1-linear", RC, env)) {
            assertThat(push(HgSshServer.builder(fx.hg, policy).build())).isEqualTo("2\n1\n");
        }
        assertThat(calls).containsExactly("req-guard", "env-envonly", "env-unnamed", "req-unnamed");
    }

    @Test
    void withoutPolicyHooksTheEnvironmentOnesRunAndAnEarlierRejectionStopsTheLaterOnes() throws Exception {
        List<String> calls = new ArrayList<>();
        HgEnvironment env = HgEnvironment.builder().hooks(HgHooks.builder()
                .named("guard", c -> { calls.add("env-guard"); return true; })
                .named("envonly", c -> { calls.add("env-envonly"); return true; })
                .onPrePushkey(c -> { calls.add("env-unnamed"); return false; })
                .build()).build();
        HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder()
                .onPrePushkey(c -> { calls.add("req-unnamed"); return true; })
                .build()).build();
        try (ServerFixture fx = ServerFixture.of("W1-linear", RC, env)) {
            assertThat(push(HgSshServer.builder(fx.hg, policy).build())).as("환경의 이름 없는 훅이 거절").isEqualTo("2\n0\n");
            assertThat(calls).containsExactly("env-guard", "env-envonly", "env-unnamed");
            calls.clear();
            assertThat(push(HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build())).isEqualTo("2\n0\n");
            assertThat(calls).as("정책에 훅이 없으면 환경 훅만").containsExactly("env-guard", "env-envonly", "env-unnamed");
        }
    }

    @Test
    void aRequestNamedHookThatRejectsOverridesAnApprovingEnvironmentHookOfTheSameName() throws Exception {
        List<String> calls = new ArrayList<>();
        HgEnvironment env = HgEnvironment.builder().hooks(HgHooks.builder()
                .named("guard", c -> { calls.add("env-guard"); return true; })
                .named("envonly", c -> { calls.add("env-envonly"); return true; })
                .build()).build();
        HgServerPolicy policy = HgServerPolicy.builder().hooks(HgHooks.builder()
                .named("guard", c -> { calls.add("req-guard"); return false; })
                .build()).build();
        try (ServerFixture fx = ServerFixture.of("W1-linear", RC, env)) {
            assertThat(push(HgSshServer.builder(fx.hg, policy).build())).isEqualTo("2\n0\n");
        }
        assertThat(calls).containsExactly("req-guard");
    }
}
