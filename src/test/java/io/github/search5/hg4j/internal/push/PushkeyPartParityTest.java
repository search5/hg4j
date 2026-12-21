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

import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.exchange.PartPayloads;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S07 R-29, R-112, R-114: {@code pushkey} 파트의 뜻은 명령과 같고(S05 6.2), 비밀 node 를 가리키는 파트의 답은 없는 node 와 같다.
 * bookmark 이름의 앞뒤 공백 판정은 파트와 명령이 같다(ASCII 공백).
 */
class PushkeyPartParityTest {
    private Path work;
    private Path repo;
    private String c0;
    private String secret;

    @BeforeEach
    void setUp() throws Exception {
        work = SafeFiles.newTempDir("pkpart-");
        repo = work.resolve("r");
        try (var hg = io.github.search5.hg4j.api.Hg.init().setDirectory(repo).call()) {
            var first = hg.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Root())
                    .setUser(new io.github.search5.hg4j.HgUser("a")).setMessage("a")
                    .addChange(new io.github.search5.hg4j.write.FileChange.Put("a",
                            io.github.search5.hg4j.FileContent.of("a\n".getBytes(StandardCharsets.US_ASCII)), null))
                    .call();
            var second = hg.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(first.node()))
                    .setUser(new io.github.search5.hg4j.HgUser("a")).setMessage("s")
                    .addChange(new io.github.search5.hg4j.write.FileChange.Put("s",
                            io.github.search5.hg4j.FileContent.of("s\n".getBytes(StandardCharsets.US_ASCII)), null))
                    .call();
            c0 = HexFormat.of().formatHex(first.node().toBytes());
            secret = HexFormat.of().formatHex(second.node().toBytes());
        }
        Files.writeString(repo.resolve(".hg/store/phaseroots"), "1 " + c0 + "\n2 " + secret + "\n");
        Files.writeString(repo.resolve(".hg/hgrc"), "[phases]\npublish = False\n");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(work);
    }

    private interface Parts {
        void write(Bundle2Writer w) throws IOException;
    }

    private String push(Parts parts) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(body, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "error=abort,pushkey".getBytes(StandardCharsets.US_ASCII));
            parts.write(w);
            w.finish();
        }
        var server = new io.github.search5.hg4j.internal.wire.WireServer(
                io.github.search5.hg4j.internal.query.OpenRepo.open(repo, io.github.search5.hg4j.HgEnvironment.builder().build()),
                new io.github.search5.hg4j.internal.wire.WireOptions());
        var req = io.github.search5.hg4j.internal.wire.WireRequest.of("unbundle",
                io.github.search5.hg4j.internal.wire.WireRequest.Transport.HTTP);
        req.arg("heads", "666f726365".getBytes(StandardCharsets.US_ASCII));
        req.body(new ByteArrayInputStream(body.toByteArray()));
        try (var resp = server.execute(req)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            resp.writeTo(out);
            return out.toString(StandardCharsets.ISO_8859_1);
        }
    }

    /** hg 7.2 의 {@code serve --stdio} 관찰: 상대의 {@code error=} 목록은 {@code pushkey} 밖의 오류 파트 종류를 바꾸지 않는다. */
    @Test
    void theErrorListOfReplycapsDoesNotRewriteOtherErrorKinds() throws Exception {
        // push() 의 replycaps 는 error=abort,pushkey 이다
        assertThat(push(w -> w.writePart("CHECK:HEADS", List.of(), new byte[] {1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1})))
                .contains("ERROR:PUSHRACED");
        assertThat(push(w -> w.writePart("NOSUCH", List.of(), new byte[0]))).contains("ERROR:UNSUPPORTEDCONTENT");
    }

    /** S07 R-10: push 는 {@code targetphase} 를 무시한다(hg 7.2 의 push 는 9 도 받는다). */
    @Test
    void aPushIgnoresTargetphase() throws Exception {
        for (String value : new String[] {"9", "2", "-1"}) {
            assertThat(push(w -> w.writePart("CHANGEGROUP", List.of(PartParam.advisory("targetphase", value)), new byte[12])))
                    .as(value).doesNotContain("ERROR:");
        }
    }

    private static Parts pushkey(boolean mandatory, String ns, String key, String old, String neu) {
        return w -> w.writePart(mandatory ? "PUSHKEY" : "pushkey", List.of(PartParam.mandatory("namespace", ns),
                PartParam.mandatory("key", key), PartParam.mandatory("old", old), PartParam.mandatory("new", neu)), new byte[0]);
    }

    private static boolean succeeded(String answer) {
        return answer.contains("return1") && !answer.contains("ERROR:");
    }

    @Test
    void phaseNumberMinusOneIsNotDraftAsInTheCommand() throws Exception {
        // 287회차: -1 은 draft 별칭이 아니라 다른 음수와 같이 old 가 맞지 않는 값이다
        assertThat(succeeded(push(pushkey(false, "phases", c0, "-1", "0")))).isFalse();
        assertThat(succeeded(push(pushkey(false, "phases", c0, "1", "-1")))).isFalse();
    }

    @Test
    void theWorkingCopyNodeOfPhasesSucceedsWithoutAChange() throws Exception {
        assertThat(succeeded(push(pushkey(false, "phases", "f".repeat(40), "1", "0")))).isTrue();
    }

    @Test
    void aSecretNodeAnswersLikeAMissingNode() throws Exception {
        for (boolean mandatory : new boolean[] {true, false}) {
            String hidden = push(pushkey(mandatory, "phases", secret, "2", "0"));
            String missing = push(pushkey(mandatory, "phases", "1".repeat(40), "2", "0"));
            assertThat(hidden).as("mandatory=" + mandatory).isEqualTo(missing);
        }
        assertThat(Files.readString(repo.resolve(".hg/store/phaseroots"))).isEqualTo("1 " + c0 + "\n2 " + secret + "\n");
    }

    @Test
    void aBookmarksPartPointingAtASecretNodeAnswersLikeAMissingNodeHooksIncluded() throws Exception {
        Files.writeString(repo.resolve(".hg/hgrc"), "[phases]\npublish = False\n[hooks]\nprepushkey = echo checked\n");
        java.util.function.Function<String, Parts> mark = node -> w -> w.writePart("BOOKMARKS", List.of(), PartPayloads.encodeBookmarks(
                List.of(new PartPayloads.BookmarkEntry(HexFormat.of().parseHex(node), "bm".getBytes(StandardCharsets.UTF_8)))));
        assertThat(push(mark.apply(secret))).isEqualTo(push(mark.apply("1".repeat(40))));
        assertThat(repo.resolve(".hg/bookmarks")).doesNotExist();
    }

    @Test
    void theBookmarksPartTakesNonAsciiSpacesLikeTheCommand() throws Exception {
        String name = "　x";
        String answer = push(w -> w.writePart("BOOKMARKS", List.of(), PartPayloads.encodeBookmarks(List.of(
                new PartPayloads.BookmarkEntry(HexFormat.of().parseHex(c0), name.getBytes(StandardCharsets.UTF_8))))));
        assertThat(answer).doesNotContain("ERROR:");
        assertThat(Files.readString(repo.resolve(".hg/bookmarks"), StandardCharsets.UTF_8)).isEqualTo(c0 + " " + name + "\n");
    }

    /** hg 7.2 관찰: output 파트의 빈 줄도 {@code remote: } 줄이 되고 CR LF 는 줄 끝 하나다. */
    @Test
    void emptyLinesOfAnOutputPartAreRelayedToo() throws Exception {
        String answer = push(w -> w.writePart("output", List.of(), "a\n\nb\r\nc".getBytes(StandardCharsets.US_ASCII)));
        assertThat(answer).contains("remote: a\nremote: \nremote: b\nremote: c\n");
    }
}
