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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.hooks.HookContext;
import io.github.search5.hg4j.hooks.HookPoint;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Implementation tests for the hook follow-ups (S03 J-3, H-17a, the order in 8.4; S07 R-105). */
class HookFollowupPushTest {
    private static List<String> lines(Path f) throws Exception {
        return Files.exists(f) ? Files.readAllLines(f) : List.of();
    }

    // ---- 8.4: pretxnchangegroup runs after the changegroup part and before prepushkey of the next bookmark part
    @Test
    void pretxnchangegroupRunsBeforeThePrepushkeyOfALaterBookmarkPart() throws Exception {
        String hooks = "[hooks]\npretxnchangegroup.t = echo pretxnchangegroup >> order.log\n"
                + "prepushkey.t = echo prepushkey >> order.log\n"
                + "pretxnclose-bookmark.t = echo pretxnclose-bookmark >> order.log\n"
                + "pretxnclose.t = echo pretxnclose >> order.log\n";
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", hooks)) {
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isFalse();
            assertThat(lines(fx.repo.resolve("order.log"))).containsExactly("pretxnchangegroup", "prepushkey", "pretxnclose-bookmark",
                    "pretxnclose");
        }
    }

    // ---- J-3: when the (Java) prepushkey runs, repository() sees the new changeset of the same request
    @Test
    void javaPrepushkeySeesTheChangesetReceivedInTheSameRequest() throws Exception {
        List<NodeId> tips = new ArrayList<>();
        List<Throwable> writes = new ArrayList<>();
        Hg[] kept = new Hg[1];
        HgHooks hooks = HgHooks.builder().onPrePushkey(ctx -> {
            Hg h = ctx.repository();
            kept[0] = h;
            tips.add(h.tip().call());
            try {
                h.commit();
            } catch (IllegalStateException e) {
                writes.add(e);
            }
            return true;
        }).build();
        try (SceneFixture fx = SceneFixture.of("rc-bookmark-advance", "")) {
            PushReceiver rc = fx.receiver();
            NodeId before;
            try (Hg h = Hg.open(fx.repo)) {
                before = h.tip().call();
            }
            PushResponse r = rc.unbundle(fx.request(0).hooks(hooks));
            assertThat(r.rejected()).isFalse();
            assertThat(tips).hasSize(1);
            assertThat(tips.get(0)).isNotEqualTo(before);
            assertThat(tips.get(0).toHex()).isEqualTo(hex(r.newNodes().get(r.newNodes().size() - 1)));
            assertThat(writes).as("쓰기 명령은 거절").hasSize(1);
            assertThatThrownBy(() -> kept[0].tip().call()).as("훅이 끝나면 쓸 수 없다").isInstanceOf(IllegalStateException.class);
        }
    }

    // ---- J-3: a java: hook before closing (pretxnchangegroup) also sees the new changeset; the point after closing (txnclose) sees the applied state
    @Test
    void javaNamedHooksSeeThePendingStateBeforeCloseAndTheClosedStateAfter() throws Exception {
        List<String> seen = new ArrayList<>();
        HgHooks hooks = HgHooks.builder()
                .named("a", ctx -> seen.add("pretxnchangegroup=" + ctx.repository().tip().call().toHex()))
                .named("b", ctx -> seen.add("pretxnclose=" + ctx.repository().tip().call().toHex()))
                .namedPost("c", ctx -> seen.add("txnclose=" + ctx.repository().tip().call().toHex())).build();
        String cfg = "[hooks]\npretxnchangegroup.j = java:a\npretxnclose.j = java:b\ntxnclose.j = java:c\n";
        try (SceneFixture fx = SceneFixture.of("rc-ff", cfg)) {
            NodeId before;
            try (Hg h = Hg.open(fx.repo)) {
                before = h.tip().call();
            }
            PushResponse r = fx.receiver().unbundle(fx.request(0).hooks(hooks));
            assertThat(r.rejected()).isFalse();
            String last = hex(r.newNodes().get(r.newNodes().size() - 1));
            assertThat(last).isNotEqualTo(before.toHex());
            assertThat(seen).containsExactly("pretxnchangegroup=" + last, "pretxnclose=" + last, "txnclose=" + last);
        }
    }

    // ---- H-17a, R-105: when hook output exceeds 16 MiB the request is rejected and the repository stays unchanged
    @Test
    void hookOutputOverSixteenMiBRejectsTheRequestAndLeavesTheRepositoryUntouched() throws Exception {
        String hooks = "[hooks]\npretxnclose.big = head -c 17000000 /dev/zero | tr '\\\\0' 'x'\n";
        try (SceneFixture fx = SceneFixture.of("rc-ff", hooks)) {
            NodeId before;
            try (Hg h = Hg.open(fx.repo)) {
                before = h.tip().call();
            }
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            try (Hg h = Hg.open(fx.repo)) {
                assertThat(h.tip().call()).isEqualTo(before);
            }
            assertThat(Files.exists(fx.repo.resolve(".hg/store/journal"))).isFalse();
            assertThat(Files.exists(fx.repo.resolve(".hg/store/00changelog.i.a"))).isFalse();
        }
    }

    // ---- B-29, R3b1-05: when post-hook output is truncated at the limit, the response ends with one line saying so; exactly 16 MiB is kept as is
    private static String postHookOutput(String hookCommand) throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "[hooks]\ntxnclose.big = " + hookCommand + "\n")) {
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).as("사후 훅은 거절하지 못한다").isFalse();
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            r.writeTo(o);
            // payload of the output parts of the bundle2 response (with chunk framing stripped)
            try (var br = io.github.search5.hg4j.internal.exchange.BundleReader.open(
                    new java.io.ByteArrayInputStream(o.toByteArray()), io.github.search5.hg4j.internal.exchange.ExchangeLimits.defaults())) {
                io.github.search5.hg4j.internal.exchange.Part p;
                StringBuilder all = new StringBuilder(); // S07 R-71a: output is divided into per-part output and output outside parts
                while ((p = br.nextPart()) != null) {
                    if (p.kind().equals("output")) {
                        all.append(new String(p.payload().readAllBytes(), StandardCharsets.ISO_8859_1));
                    } else {
                        p.payload().transferTo(java.io.OutputStream.nullOutputStream());
                    }
                }
                return all.toString();
            }
        }
    }

    private static final String TRUNCATION_NOTICE = "warning: hook output truncated at 16 MiB\n";

    @Test
    void postHookOutputOverTheLimitIsTruncatedWithANotice() throws Exception {
        String out = postHookOutput("yes | head -c 17000000");
        assertThat(out).endsWith("\n" + TRUNCATION_NOTICE);
        assertThat(out.indexOf(TRUNCATION_NOTICE)).isEqualTo(out.lastIndexOf(TRUNCATION_NOTICE));
        assertThat(out.length()).isEqualTo((16 << 20) + (out.charAt((16 << 20) - 1) == '\n' ? 0 : 1) + TRUNCATION_NOTICE.length());
    }

    /** The number of bytes of the notice lines that are not hook output (the limit applies to the sum of all output carried in the response). */
    private static int baseOutputBytes() throws Exception {
        return postHookOutput("true").length();
    }

    @Test
    void postHookOutputExactlyAtTheLimitHasNoNotice() throws Exception {
        int hookBytes = (16 << 20) - baseOutputBytes();
        String out = postHookOutput("yes | head -c " + hookBytes);
        assertThat(out).doesNotContain("truncated at");
        assertThat(out.length()).isEqualTo(16 << 20);
    }

    @Test
    void postHookOutputOneByteOverTheLimitHasTheNotice() throws Exception {
        int hookBytes = (16 << 20) - baseOutputBytes() + 1;
        String out = postHookOutput("yes | head -c " + hookBytes);
        assertThat(out).endsWith(TRUNCATION_NOTICE);
        assertThat(out.length()).isEqualTo((16 << 20) + (out.charAt((16 << 20) - 1) == '\n' ? 0 : 1) + TRUNCATION_NOTICE.length());
    }

    @Test
    void standardOutputAndStandardErrorCountTogetherTowardTheLimit() throws Exception {
        String out = postHookOutput("{ yes | head -c 9000000; yes err | head -c 9000000 >&2; }");
        assertThat(out).contains(TRUNCATION_NOTICE);
    }

    @Test
    void hookOutputUnderTheLimitIsKept() throws Exception {
        String hooks = "[hooks]\npretxnclose.small = echo small-output-marker\n";
        try (SceneFixture fx = SceneFixture.of("rc-ff", hooks)) {
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isFalse();
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            r.writeTo(o);
            assertThat(o.toString(StandardCharsets.UTF_8)).contains("small-output-marker");
        }
    }

    private static String hex(byte[] n) {
        return java.util.HexFormat.of().formatHex(n);
    }
}
