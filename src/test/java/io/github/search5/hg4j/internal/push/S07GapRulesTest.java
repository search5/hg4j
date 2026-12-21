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

/** S07 재감사(2차) ② 공백 메우기: R-2, R-4, R-22, R-73, R-119(check:bookmarks). */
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

    // ---- S07 R-2: 트랜잭션 이름 serve, 성공한 요청은 undo 를 남기고 undo.desc 는 "<요청 전 changeset 수>\nserve\n"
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

    // ---- S07 R-4: 거절하는 경우에도 남은 몸통을 끝까지 읽는다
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

    // ---- S07 R-22: phases.new-commit 은 받은 changeset 에 영향이 없다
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

    // ---- S07 R-73: 거절 응답에 서버 파일 경로, 예외 이름, 호출 흔적을 싣지 않는다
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

    // ---- S07 R-119: 제외한 이름이 든 check:bookmarks 는 값을 비교하지 않고 error:abort 로 답한다(node 를 글에 싣지 않는다)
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
            // 제외가 없으면 값 비교의 결과가 나온다(이 장면은 값이 달라 pushraced)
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

    // ---- S07 R-72: 상대 replycaps 의 error= 목록은 pushraced, unsupportedcontent 의 종류를 바꾸지 않는다(표준 7.2 의 SSH, HTTP 관찰; 2026-12-09)
    @Test
    void r72AnErrorKindMissingFromTheClientsReplycapsIsKept() throws Exception {
        for (String[] c : new String[][] {{"check-heads-bad", "pushraced", "pushracex", "error:pushraced"},
                {"fmt-part-mandatory-unknown", "unsupportedcontent", "unsupportedcontenx", "error:unsupportedcontent"}}) {
            try (SceneFixture fx = SceneFixture.of(c[0], "")) {
                // 기준: 목록에 있으면 그 종류의 거절 파트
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

    // ---- S07 4절 표: reply:* 파트는 요청에 올 수 없다. 단독으로(다른 파트의 답이 아닌 채) 와도 거절하고 저장소는 그대로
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
