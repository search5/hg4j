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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.push.S07Replay.Canon;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** S07 gap-filling rules: R-2, R-4, R-22, R-73, R-119 (check:bookmarks) and the related R-72 and reply-part checks. Most cases need a real hg executable and are skipped without it. */
class S07GapRulesTest {
    private static void needHg() {
        assumeTrue(Files.isExecutable(Path.of(S07Replay.HG)), "hg 가 없다");
    }

    private static int changesets(Path repo) throws Exception {
        String out = S07Replay.hg(repo.getParent(), S07Replay.hgR(repo, "log", "--hidden", "-T", "x\n")).out();
        return (int) out.lines().filter(l -> l.equals("x")).count();
    }

    private static String phases(Path repo) throws Exception {
        return S07Replay.hg(repo.getParent(), S07Replay.hgR(repo, "log", "--hidden", "-r", "sort(all(), node)", "-T", "{node} {phase}\n")).out();
    }

    // ---- S07 R-2: the transaction is named serve; an accepted request leaves undo files, and undo.desc holds "<changeset count before the request>\nserve\n"
    @Test
    void r2AcceptedPushWritesUndoDescWithTheCountBeforeAndServe() throws Exception {
        needHg();
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            int before = changesets(fx.repo);
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isFalse();
            assertThat(changesets(fx.repo)).isGreaterThan(before);
            assertThat(Files.readString(fx.repo.resolve(".hg/undo.desc"))).isEqualTo(before + "\nserve\n");
        }
    }

    // ---- S07 R-4: even when the request is rejected, the rest of the body is read to the end
    @Test
    void r4ARejectedPushStillReadsTheWholeBody() throws Exception {
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            fx.policy.readOnly = true;
            byte[] body = fx.body(0);
            AtomicLong read = new AtomicLong();
            ByteArrayInputStream src = new ByteArrayInputStream(body);
            InputStream counting = new InputStream() {
                @Override
                public int read() {
                    int c = src.read();
                    if (c >= 0) {
                        read.incrementAndGet();
                    }
                    return c;
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    int n = src.read(b, off, len);
                    if (n > 0) {
                        read.addAndGet(n);
                    }
                    return n;
                }
            };
            PushResponse r = fx.receiver().unbundle(new UnbundleRequest(counting));
            assertThat(r.rejected()).isTrue();
            assertThat(read.get()).as("읽기 전용 거절 뒤에도 몸통 전부").isEqualTo(body.length);
        }
    }

    // ---- S07 R-22: phases.new-commit has no effect on received changesets
    @Test
    void r22PhasesNewCommitDoesNotAffectReceivedChangesets() throws Exception {
        needHg();
        String plain;
        try (SceneFixture fx = SceneFixture.of("rc-ff", "")) {
            assertThat(fx.receiver().unbundle(fx.request(0)).rejected()).isFalse();
            plain = phases(fx.repo);
        }
        try (SceneFixture fx = SceneFixture.of("rc-ff", "[phases]\nnew-commit = secret\n")) {
            assertThat(fx.receiver().unbundle(fx.request(0)).rejected()).isFalse();
            assertThat(phases(fx.repo)).isEqualTo(plain);
        }
    }

    // ---- S07 R-73: rejection answers carry no server file path, exception name or stack trace
    @Test
    void r73RejectionAnswersCarryNoServerPathExceptionNameOrTrace() throws Exception {
        for (String scene : List.of("val-path-hgrc", "val-missing-manifest-validate", "fmt-truncated-payload", "val-bad-file-node",
                "val-unknown-delta-base", "fmt-magic", "fmt-chunk-length", "sec-huge-header", "sec-negative-chunk", "hook-reject-pretxnclose")) {
            try (SceneFixture fx = SceneFixture.of(scene, "")) {
                PushResponse r = fx.receiver().unbundle(fx.request(0));
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                r.writeTo(o);
                String text = o.toString(StandardCharsets.ISO_8859_1);
                assertThat(text).as(scene).doesNotContain(fx.work.toString()).doesNotContain("Exception").doesNotContain("\tat ")
                        .doesNotContain(".java").doesNotContain("io.github");
            }
        }
    }

    // ---- S07 R-119: a check:bookmarks naming an excluded bookmark is answered with error:abort without comparing values (and without putting a node in the text)
    @Test
    void r119CheckBookmarksNamingAnExcludedBookmarkIsRefusedWithoutLeakingTheNode() throws Exception {
        needHg();
        try (SceneFixture fx = SceneFixture.of("check-bookmarks-moved", "")) {
            fx.policy.bookmarkExcluded = n -> true;
            Map<String, Object> before = S07Replay.state(fx.repo);
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            assertThat(r.rejected()).isTrue();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            r.writeTo(o);
            Canon c = S07Replay.canon(r.kind() == PushResponse.Kind.BUNDLE2 ? "rawstream" : "push", o.toByteArray(), fx.repo);
            String parts = String.valueOf(c.parts());
            assertThat(parts).contains("error:abort").doesNotContainIgnoringCase("pushraced");
            assertThat(parts).as("node 를 글에 싣지 않는다").doesNotContainPattern("[0-9a-f]{40}");
            assertThat(S07Replay.state(fx.repo)).isEqualTo(before);
        }
        try (SceneFixture fx = SceneFixture.of("check-bookmarks-moved", "")) {
            fx.policy.bookmarkExcluded = n -> false;
            PushResponse r = fx.receiver().unbundle(fx.request(0));
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            r.writeTo(o);
            // Without the exclusion the value comparison happens (this scene's values differ, so the answer is pushraced)
            assertThat(new String(o.toByteArray(), StandardCharsets.ISO_8859_1)).containsIgnoringCase("pushraced");
        }
    }

    private static byte[] replaceFirst(byte[] body, String from, String to) {
        assertThat(from).hasSameSizeAs(to);
        byte[] f = from.getBytes(StandardCharsets.ISO_8859_1);
        outer:
        for (int i = 0; i + f.length <= body.length; i++) {
            for (int j = 0; j < f.length; j++) {
                if (body[i + j] != f[j]) {
                    continue outer;
                }
            }
            byte[] out = body.clone();
            System.arraycopy(to.getBytes(StandardCharsets.ISO_8859_1), 0, out, i, f.length);
            return out;
        }
        throw new AssertionError("본문에 " + from + " 가 없다");
    }

    // ---- S07 R-72: the error= list of the peer's replycaps does not change the pushraced and unsupportedcontent kinds (observed over SSH and HTTP with standard 7.2)
    @Test
    void r72AnErrorKindMissingFromTheClientsReplycapsIsKept() throws Exception {
        for (String[] c : new String[][] {{"check-heads-bad", "pushraced", "pushracex", "error:pushraced"},
                {"fmt-part-mandatory-unknown", "unsupportedcontent", "unsupportedcontenx", "error:unsupportedcontent"}}) {
            try (SceneFixture fx = SceneFixture.of(c[0], "")) {
                // Baseline: when the kind is in the list, the rejection part has that kind
                PushResponse base = fx.receiver().unbundle(fx.request(0));
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                base.writeTo(bo);
                assertThat(S07Replay.canon(base.kind() == PushResponse.Kind.BUNDLE2 ? "rawstream" : "push", bo.toByteArray(), fx.repo).parts().toString())
                        .as(c[0]).contains(c[3]);
            }
            try (SceneFixture fx = SceneFixture.of(c[0], "")) {
                byte[] changed = replaceFirst(fx.body(0), c[1], c[2]);
                UnbundleRequest rq = new UnbundleRequest(new ByteArrayInputStream(changed));
                if (fx.heads(0) != null) {
                    rq.headsArg(fx.heads(0));
                }
                PushResponse r = fx.receiver().unbundle(rq);
                assertThat(r.rejected()).isTrue();
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                r.writeTo(o);
                String parts = S07Replay.canon(r.kind() == PushResponse.Kind.BUNDLE2 ? "rawstream" : "push", o.toByteArray(), fx.repo).parts().toString();
                assertThat(parts).as(c[0] + ": 목록에 없어도 종류는 그대로").contains(c[3]);
            }
        }
    }

    // ---- S07 section 4 table: a reply:* part cannot appear in a request. Even standing alone (not as an answer to another part) it is refused and the repository is left untouched
    @Test
    void aReplyPartAloneInARequestIsRefusedAndLeavesTheRepositoryUntouched() throws Exception {
        for (String replyType : new String[] {"REPLY:PUSHKEY", "REPLY:CHANGEGROUP"}) {
            try (SceneFixture fx = SceneFixture.of("fmt-part-mandatory-unknown", "")) {
                byte[] body = fx.body(0);
                byte[] from = "CHANGEGROUP".getBytes(StandardCharsets.ISO_8859_1);
                int at = -1;
                outer:
                for (int i = 5; i + from.length <= body.length && at < 0; i++) {
                    for (int j = 0; j < from.length; j++) {
                        if (body[i + j] != from[j]) {
                            continue outer;
                        }
                    }
                    at = i;
                }
                assertThat(at).as("부품 종류 글의 자리").isPositive();
                assertThat(body[at - 1]).isEqualTo((byte) from.length);
                byte[] to = replyType.getBytes(StandardCharsets.ISO_8859_1);
                int delta = to.length - from.length;
                java.nio.ByteBuffer hdr = java.nio.ByteBuffer.wrap(body, at - 5, 4);
                int oldLen = hdr.getInt();
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                o.write(body, 0, at - 5);
                o.write(java.nio.ByteBuffer.allocate(4).putInt(oldLen + delta).array());
                o.write(to.length);
                o.write(to);
                o.write(body, at + from.length, body.length - at - from.length);
                Object before = S07Replay.state(fx.repo);
                UnbundleRequest rq = new UnbundleRequest(new ByteArrayInputStream(o.toByteArray()));
                if (fx.heads(0) != null) {
                    rq.headsArg(fx.heads(0));
                }
                PushResponse r = fx.receiver().unbundle(rq);
                assertThat(r.rejected()).as(replyType).isTrue();
                assertThat(S07Replay.state(fx.repo)).as(replyType + " 뒤 저장소").isEqualTo(before);
            }
        }
    }
}
