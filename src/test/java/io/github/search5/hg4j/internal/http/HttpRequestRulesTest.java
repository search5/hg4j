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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.InflaterInputStream;
import org.junit.jupiter.api.Test;

/** Tests the rules of S06 section 3 (request parsing) and 4.2 (compression negotiation) directly from the specification text; the reference scenes are covered by the S06 HTTP vector test. */
class HttpRequestRulesTest {
    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String s(byte[] v) {
        return new String(v, StandardCharsets.ISO_8859_1);
    }

    // ---- T-16 form encoding ----

    @Test
    void formSplitsOnAmpersandAndFirstEquals() {
        Map<String, byte[]> m = FormArgs.parse(b("a=1&b=x=y&c"));
        assertThat(s(m.get("a"))).isEqualTo("1");
        assertThat(s(m.get("b"))).isEqualTo("x=y");
        assertThat(s(m.get("c"))).isEmpty();
    }

    @Test
    void formPlusIsSpaceAndPercentIsByte() {
        Map<String, byte[]> m = FormArgs.parse(b("k=a+b%20c%c3%a9"));
        assertThat(m.get("k")).containsExactly('a', ' ', 'b', ' ', 'c', (byte) 0xc3, (byte) 0xa9);
    }

    @Test
    void formKeepsBadPercentLiterally() {
        assertThat(s(FormArgs.parse(b("k=%zz%4")).get("k"))).isEqualTo("%zz%4");
    }

    @Test
    void formFirstWinsAndEmptyPiecesSkipped() {
        Map<String, byte[]> m = FormArgs.parse(b("&&one=a&=x&one=b&"));
        assertThat(m).containsOnlyKeys("one");
        assertThat(s(m.get("one"))).isEqualTo("a");
    }

    @Test
    void formSemicolonIsNotASeparator() {
        assertThat(s(FormArgs.parse(b("one=a;two=b")).get("one"))).isEqualTo("a;two=b");
    }

    @Test
    void formNamesAreDecodedToo() {
        assertThat(FormArgs.parse(b("k%65y=v"))).containsOnlyKeys("key");
    }

    // ---- T-9 ~ T-11, T-38 repository URLs ----

    @Test
    void addressRootMatchesOnlyRoot() throws Exception {
        assertThat(RepoAddress.match("/", "").kind()).isEqualTo(RepoAddress.Kind.WIRE);
        assertThat(RepoAddress.match("", "").kind()).isEqualTo(RepoAddress.Kind.WIRE);
        assertThat(RepoAddress.match("//", "/").kind()).isEqualTo(RepoAddress.Kind.WIRE);
        assertThat(RepoAddress.match("/x", "").kind()).isEqualTo(RepoAddress.Kind.OUTSIDE);
        assertThat(RepoAddress.match("/.hg", "").kind()).isEqualTo(RepoAddress.Kind.OUTSIDE);
        assertThat(RepoAddress.match("/..", "").kind()).isEqualTo(RepoAddress.Kind.OUTSIDE);
    }

    @Test
    void addressBasePathRules() throws Exception {
        String base = "own/proj";
        for (String ok : List.of("/own/proj", "/own/proj/", "/own/proj//", "//own/proj", "/own/%70roj")) {
            assertThat(RepoAddress.match(ok, base).kind()).as(ok).isEqualTo(RepoAddress.Kind.WIRE);
        }
        for (String no : List.of("/own/proj/x", "/own/proj/.hg", "/own/projx", "/own", "/", "/OWN/proj", "/own//proj")) {
            assertThat(RepoAddress.match(no, base).kind()).as(no).isEqualTo(RepoAddress.Kind.OUTSIDE);
        }
    }

    @Test
    void addressBaseWithSlashesAndPercentIsNormalised() throws Exception {
        assertThat(RepoAddress.match("/a/b", "/a/b/").kind()).isEqualTo(RepoAddress.Kind.WIRE);
        assertThat(RepoAddress.match("/a/%C3%A9", "/a/é").kind()).isEqualTo(RepoAddress.Kind.WIRE);
        assertThat(RepoAddress.match("/a/%c3%a9", "/a/%C3%A9").kind()).isEqualTo(RepoAddress.Kind.WIRE);
        assertThat(RepoAddress.match("/ctx/o/n", "/ctx/o/n").kind()).isEqualTo(RepoAddress.Kind.WIRE);
    }

    @Test
    void addressBadPercentIsRejected() {
        assertThatThrownBy(() -> RepoAddress.match("/a%zz", "")).isInstanceOf(BadPercentException.class);
        assertThatThrownBy(() -> RepoAddress.match("/a%4", "")).isInstanceOf(BadPercentException.class);
    }

    @Test
    void addressLfsPaths() throws Exception {
        assertThat(RepoAddress.match("/o/p/.git/info/lfs/objects/batch", "o/p").kind()).isEqualTo(RepoAddress.Kind.LFS_BATCH);
        assertThat(RepoAddress.match("/o/p//.git//info/lfs/objects/batch/", "o/p").kind()).isEqualTo(RepoAddress.Kind.LFS_BATCH);
        assertThat(RepoAddress.match("/o/p/%2Egit/info/lfs/objects/batch", "o/p").kind()).isEqualTo(RepoAddress.Kind.LFS_BATCH);
        RepoAddress.Match m = RepoAddress.match("/o/p/.hg/lfs/objects/abc", "o/p");
        assertThat(m.kind()).isEqualTo(RepoAddress.Kind.LFS_OBJECT);
        assertThat(m.oid()).isEqualTo("abc");
        assertThat(RepoAddress.match("/o/p/.hg/lfs/objects/abc/def", "o/p").kind()).isEqualTo(RepoAddress.Kind.OUTSIDE);
        assertThat(RepoAddress.match("/o/p/.git/info/lfs/locks", "o/p").kind()).isEqualTo(RepoAddress.Kind.OUTSIDE);
        assertThat(RepoAddress.match("/o/p/.hg/lfs/objects//abc", "o/p").kind()).isEqualTo(RepoAddress.Kind.OUTSIDE);
    }

    // ---- T-12 ~ T-14 cmd ----

    @Test
    void cmdIsReadOnlyFromQuery() {
        CmdQuery q = CmdQuery.parse("x=1&cmd=heads&&=y&z");
        assertThat(q.cmd()).isEqualTo("heads");
        assertThat(q.ambiguous()).isFalse();
        assertThat(q.args()).containsOnlyKeys("x", "z");
    }

    @Test
    void cmdAbsentOrEmpty() {
        assertThat(CmdQuery.parse(null).cmd()).isNull();
        assertThat(CmdQuery.parse("CMD=heads").cmd()).isNull();
        assertThat(CmdQuery.parse("cmd=").cmd()).isEmpty();
        assertThat(CmdQuery.parse("cmd").cmd()).isEmpty();
        assertThat(CmdQuery.parse("cmd").ambiguous()).isFalse();
    }

    @Test
    void cmdAmbiguousCases() {
        for (String q : List.of("cmd=heads&cmd=unbundle", "cmd=heads&cmd", "cmd=heads&%63md=unbundle", "%63md=heads",
                "cmd=%68eads", "cmd=heads+", "cmd=heads%00", "c%6Dd=heads&cmd=x")) {
            assertThat(CmdQuery.parse(q).ambiguous()).as(q).isTrue();
        }
    }

    @Test
    void cmdValueWithSemicolonIsOneValue() {
        CmdQuery q = CmdQuery.parse("cmd=lookup;key=tip");
        assertThat(q.cmd()).isEqualTo("lookup;key=tip");
        assertThat(q.ambiguous()).isFalse();
    }

    // ---- T-21 peer capabilities ----

    @Test
    void protoWordsSplitOnWhitespace() {
        assertThat(Negotiation.words("  0.2   comp=zlib partial-pull")).containsExactlyInAnyOrder("0.2", "comp=zlib", "partial-pull");
        assertThat(Negotiation.words("")).isEmpty();
    }

    // ---- T-26, T-27 negotiation ----

    private static Negotiation.Choice pick(String words, String... server) {
        return Negotiation.choose(Negotiation.words(words), List.of(server));
    }

    @Test
    void negotiationDefaultServerList() {
        String[] d = {"zstd", "zlib"};
        assertThat(pick("", d)).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
        assertThat(pick("0.1", d)).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
        assertThat(pick("0.2", d)).isEqualTo(new Negotiation.Choice("0.2", "zlib"));
        assertThat(pick("0.2 comp=none", d)).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
        assertThat(pick("0.2 comp=zstd", d)).isEqualTo(new Negotiation.Choice("0.2", "zstd"));
        assertThat(pick("0.2 comp=bzip2", d)).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
        assertThat(pick("0.2 comp=foo,zlib", d)).isEqualTo(new Negotiation.Choice("0.2", "zlib"));
        assertThat(pick("0.2 comp=", d)).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
        assertThat(pick("comp=zstd", d)).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
        assertThat(pick("0.3 comp=zstd", d)).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
        assertThat(pick("0.2comp=zlib", d)).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
        assertThat(pick("0.1 0.2 comp=zstd,zlib,none,bzip2 partial-pull", d)).isEqualTo(new Negotiation.Choice("0.2", "zstd"));
    }

    @Test
    void negotiationFollowsServerOrder() {
        assertThat(pick("0.2", "none", "zstd")).isEqualTo(new Negotiation.Choice("0.2", "none"));
        assertThat(pick("0.2 comp=zlib", "none", "zstd")).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
        assertThat(pick("0.2 comp=zstd", "zlib")).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
        assertThat(pick("0.2 comp=none", "zlib")).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
    }

    @Test
    void inlineDoesNotNegotiate() {
        assertThat(Negotiation.inline(Set.of("0.2", "comp=zstd,zlib"))).isEqualTo(new Negotiation.Choice("0.2", "none"));
        assertThat(Negotiation.inline(Set.of("0.2", "comp="))).isEqualTo(new Negotiation.Choice("0.2", "none"));
        assertThat(Negotiation.inline(Set.of("0.2", "comp=bzip2"))).isEqualTo(new Negotiation.Choice("0.2", "none"));
        assertThat(Negotiation.inline(Set.of("0.1"))).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
        assertThat(Negotiation.inline(Set.of())).isEqualTo(new Negotiation.Choice("0.1", "zlib"));
    }

    @Test
    void streamFramingAndRoundTrip() throws Exception {
        byte[] data = "hello hello hello hello".repeat(50).getBytes(StandardCharsets.UTF_8);
        for (String engine : List.of("none", "zlib", "zstd", "bzip2")) {
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            try (var out = new Negotiation.Choice("0.2", engine).open(sink, -1, 3)) {
                out.write(data);
            }
            byte[] wire = sink.toByteArray();
            assertThat(wire[0]).isEqualTo((byte) engine.length());
            assertThat(new String(wire, 1, engine.length(), StandardCharsets.US_ASCII)).isEqualTo(engine);
            byte[] body = java.util.Arrays.copyOfRange(wire, 1 + engine.length(), wire.length);
            if (engine.equals("zlib")) {
                assertThat(body[0]).isEqualTo((byte) 0x78);
                assertThat(inflate(body)).isEqualTo(data);
            } else if (engine.equals("none")) {
                assertThat(body).isEqualTo(data);
            } else if (engine.equals("zstd")) {
                assertThat(body).startsWith((byte) 0x28, (byte) 0xb5, (byte) 0x2f, (byte) 0xfd);
            } else {
                assertThat(body).startsWith((byte) 'B', (byte) 'Z', (byte) 'h');
            }
        }
    }

    @Test
    void zeroPointOneIsPlainZlibWithoutNamePrefix() throws Exception {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        try (var out = new Negotiation.Choice("0.1", "zlib").open(sink, -1, 3)) {
            out.write("abc".getBytes(StandardCharsets.US_ASCII));
        }
        assertThat(sink.toByteArray()[0]).isEqualTo((byte) 0x78);
        assertThat(inflate(sink.toByteArray())).isEqualTo("abc".getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] inflate(byte[] z) throws Exception {
        InputStream in = new InflaterInputStream(new ByteArrayInputStream(z));
        return in.readAllBytes();
    }
}
