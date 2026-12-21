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
package io.github.search5.hg4j.internal.exchange;

import static io.github.search5.hg4j.internal.exchange.RawBundles.bundle2;
import static io.github.search5.hg4j.internal.exchange.RawBundles.chunk;
import static io.github.search5.hg4j.internal.exchange.RawBundles.part;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.internal.exchange.BundleException.Reason;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;

/**
 * Verifies that the bundle read limits an application sets through {@link HgLimits} reach the reader layer (S04 D-10, E-74, E-76; S07 R-105, R-106).
 * Each limit is lowered to a small value: exceeding it fails with {@code LIMIT} (the stream parameter length instead fails with the format reason {@code FORMAT}), input exactly at the limit is accepted, and the defaults let the same input through.
 */
class ExchangeLimitsWiringTest {
    private static final String[][] NONE = {};

    private static BundleReader open(byte[] b, ExchangeLimits l) throws IOException {
        return BundleReader.open(new ByteArrayInputStream(b), l);
    }

    private static void readAll(byte[] b, ExchangeLimits l) throws IOException {
        BundleReader r = open(b, l);
        while (r.nextPart() != null) {
            // drain all parts
        }
    }

    @Test
    void 기본_한도는_명세의_숫자이다() {
        ExchangeLimits d = ExchangeLimits.of(HgLimits.builder().build());
        assertThat(d.maxPartHeader()).isEqualTo(512 * 1024);
        assertThat(d.maxStreamParams()).isEqualTo(64 * 1024);
        assertThat(d.maxNameChunk()).isEqualTo(64 * 1024);
        assertThat(d.maxMemoryTotal()).isEqualTo(64L << 20);
        assertThat(d.maxMemoryPart()).isEqualTo(16L << 20);
        assertThat(d.maxParts()).isEqualTo(100_000);
        assertThat(d.maxInflated()).isEqualTo(Long.MAX_VALUE);
        assertThat(d.maxRevision()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void memoryPartMaxBytes_는_메모리에_모으는_파트_하나의_상한이다() throws IOException {
        byte[] sixty = "x".repeat(60).getBytes(StandardCharsets.ISO_8859_1);
        byte[] b = bundle2("", part("check:heads", 0, 0, NONE, chunk(sixty)));
        ExchangeLimits exact = ExchangeLimits.of(HgLimits.builder().memoryPartMaxBytes(60).build());
        assertThat(open(b, exact).nextPart().payloadBytes()).hasSize(60);
        ExchangeLimits below = ExchangeLimits.of(HgLimits.builder().memoryPartMaxBytes(59).build());
        assertThatThrownBy(() -> open(b, below).nextPart().payloadBytes()).isInstanceOfSatisfying(BundleException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.LIMIT));
        assertThat(open(b, ExchangeLimits.of(HgLimits.builder().build())).nextPart().payloadBytes()).hasSize(60);
    }

    @Test
    void partCountMax_는_bundle_하나의_파트_수_상한이다() throws IOException {
        byte[] b = bundle2("", part("output", 0, 0, NONE, chunk("a")), part("output", 1, 0, NONE, chunk("b")),
                part("x-unknown", 2, 0, NONE, chunk("c")));
        readAll(b, ExchangeLimits.of(HgLimits.builder().partCountMax(3).build()));
        assertThatThrownBy(() -> readAll(b, ExchangeLimits.of(HgLimits.builder().partCountMax(2).build())))
                .isInstanceOfSatisfying(BundleException.class, e -> assertThat(e.reason()).isEqualTo(Reason.LIMIT));
        readAll(b, ExchangeLimits.of(HgLimits.builder().build()));
    }

    /** Covers the limits that previously had no test showing they reach the reader. */
    @Test
    void streamParamMaxBytes_는_stream_파라미터_글_길이_상한이다() throws IOException {
        String params = "x".repeat(40);
        byte[] b = bundle2(params, part("output", 0, 0, NONE, chunk("a")));
        readAll(b, ExchangeLimits.of(HgLimits.builder().streamParamMaxBytes(params.length()).build()));
        assertThatThrownBy(() -> readAll(b, ExchangeLimits.of(HgLimits.builder().streamParamMaxBytes(params.length() - 1L).build())))
                .as("구현은 bad stream parameter size 라는 형식 이유로 거절한다(한도 이유가 아님; hg 관찰은 하지 않았다)")
                .isInstanceOfSatisfying(BundleException.class, e -> assertThat(e.reason()).isEqualTo(Reason.FORMAT));
        readAll(b, ExchangeLimits.of(HgLimits.builder().build()));
    }

    @Test
    void memoryPartsTotalMaxBytes_는_메모리에_모으는_파트_payload_합계_상한이다() throws IOException {
        byte[] fifty = "y".repeat(50).getBytes(StandardCharsets.ISO_8859_1);
        byte[] b = bundle2("", part("check:heads", 0, 0, NONE, chunk(fifty)), part("check:heads", 1, 0, NONE, chunk(fifty)));
        java.util.function.LongConsumer collectBoth = total -> {
            try {
                BundleReader r = open(b, ExchangeLimits.of(HgLimits.builder().memoryPartsTotalMaxBytes(total).build()));
                r.nextPart().payloadBytes();
                r.nextPart().payloadBytes();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        collectBoth.accept(100);
        assertThatThrownBy(() -> collectBoth.accept(99)).hasCauseInstanceOf(BundleException.class)
                .satisfies(e -> assertThat(((BundleException) e.getCause()).reason()).isEqualTo(Reason.LIMIT));
    }

    /** Default-limit boundary: four parts of 16 MiB each (exactly 64 MiB in total) are accepted, while one extra byte in any part is rejected. */
    @Test
    void 기본_메모리_파트_합계_64MiB_는_정확히는_받고_한_바이트_넘으면_거절한다() throws IOException {
        String sixteen = "y".repeat(16 << 20);
        for (int extra : new int[] {0, 1}) {
            java.util.List<byte[]> parts = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                parts.add(part("check:heads", i, 0, NONE, chunk(sixteen)));
            }
            if (extra > 0) {
                parts.add(part("check:heads", 4, 0, NONE, chunk("z")));
            }
            byte[] b = bundle2("", parts.toArray(byte[][]::new));
            int count = parts.size();
            org.assertj.core.api.ThrowableAssert.ThrowingCallable collect = () -> {
                BundleReader r = open(b, ExchangeLimits.of(HgLimits.builder().build()));
                for (int i = 0; i < count; i++) {
                    r.nextPart().payloadBytes();
                }
            };
            if (extra == 0) {
                org.assertj.core.api.Assertions.assertThatCode(collect).doesNotThrowAnyException();
            } else {
                assertThatThrownBy(collect)
                        .isInstanceOfSatisfying(BundleException.class, e -> assertThat(e.reason()).isEqualTo(Reason.LIMIT));
            }
        }
    }

    @Test
    void fileNameChunkMaxBytes_는_changegroup_파일_이름_조각_길이_상한이다() throws IOException {
        byte[] name = "d/".repeat(20).concat("f").getBytes(StandardCharsets.ISO_8859_1);
        byte[] cg = new RawBundles.B().u32(0).u32(0).u32(name.length + 4).bytes(name).u32(0).u32(0).done();
        ChangegroupReader.Visitor v = new ChangegroupReader.Visitor() {
            @Override
            public void segment(Segment s) {
                // ignored
            }

            @Override
            public void delta(DeltaEntry e) throws IOException {
                e.data().readAllBytes();
            }
        };
        new ChangegroupReader(new ByteArrayInputStream(cg), 1, ExchangeLimits.of(HgLimits.builder().fileNameChunkMaxBytes(name.length).build())).read(v);
        assertThatThrownBy(() -> new ChangegroupReader(new ByteArrayInputStream(cg), 1,
                ExchangeLimits.of(HgLimits.builder().fileNameChunkMaxBytes(name.length - 1L).build())).read(v))
                .isInstanceOfSatisfying(BundleException.class, e -> assertThat(e.reason()).isEqualTo(Reason.LIMIT));
    }

    @Test
    void inflatedMaxBytes_는_푼_뒤_몸통의_크기이며_압축_폭탄을_막는다() throws IOException {
        byte[] plain = bundle2("", part("output", 0, 0, NONE, chunk("x".repeat(1000))));
        int bodyLen = plain.length - 8; // everything after the HG20 magic and the parameter length field (end marker included)
        ByteArrayOutputStream z = new ByteArrayOutputStream();
        try (DeflaterOutputStream d = new DeflaterOutputStream(z)) {
            d.write(plain, 8, bodyLen);
        }
        byte[] gz = new RawBundles.B().bytes("HG20".getBytes(StandardCharsets.ISO_8859_1)).u32(14)
                .bytes("Compression=GZ".getBytes(StandardCharsets.ISO_8859_1)).bytes(z.toByteArray()).done();
        assertThat(z.size()).isLessThan(bodyLen);
        for (byte[] b : new byte[][] {plain, gz}) {
            readAll(b, ExchangeLimits.forPush(HgLimits.builder().inflatedMaxBytes((long) bodyLen).build()));
            assertThatThrownBy(() -> readAll(b, ExchangeLimits.forPush(HgLimits.builder().inflatedMaxBytes(bodyLen - 1L).build())))
                    .isInstanceOfSatisfying(BundleException.class, e -> assertThat(e.reason()).isEqualTo(Reason.LIMIT));
            readAll(b, ExchangeLimits.forPush(HgLimits.builder().build()));
        }
    }

    @Test
    void revisionMaxBytes_는_개정_하나의_크기이다() throws IOException {
        byte[] node = new byte[20];
        Arrays.fill(node, (byte) 0xa1);
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        hdr.writeBytes(node);
        hdr.writeBytes(node);
        hdr.writeBytes(new byte[20]);
        hdr.writeBytes(node);
        byte[] header = hdr.toByteArray();
        byte[] delta = "ABCDE".getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(header);
        body.writeBytes(delta);
        byte[] cg = new RawBundles.B().u32(body.size() + 4).bytes(body.toByteArray()).bytes(new byte[12]).done();
        ChangegroupReader.Visitor v = new ChangegroupReader.Visitor() {
            @Override
            public void segment(Segment s) {
                // ignored
            }

            @Override
            public void delta(DeltaEntry e) throws IOException {
                e.data().readAllBytes();
            }
        };
        new ChangegroupReader(new ByteArrayInputStream(cg), 1,
                ExchangeLimits.forPush(HgLimits.builder().revisionMaxBytes(5L).build())).read(v);
        assertThatThrownBy(() -> new ChangegroupReader(new ByteArrayInputStream(cg), 1,
                ExchangeLimits.forPush(HgLimits.builder().revisionMaxBytes(4L).build())).read(v))
                .isInstanceOfSatisfying(BundleException.class, e -> assertThat(e.reason()).isEqualTo(Reason.LIMIT));
        new ChangegroupReader(new ByteArrayInputStream(cg), 1, ExchangeLimits.forPush(HgLimits.builder().build())).read(v);
    }

    @Test
    void 푸시_한도는_읽기_한도에_더해_푼_뒤_크기와_개정_크기를_담고_읽기_쪽은_담지_않는다() {
        HgLimits l = HgLimits.builder().inflatedMaxBytes(10L).revisionMaxBytes(20L).partHeaderMaxBytes(1000).build();
        ExchangeLimits push = ExchangeLimits.forPush(l);
        assertThat(push.maxInflated()).isEqualTo(10L);
        assertThat(push.maxRevision()).isEqualTo(20L);
        assertThat(push.maxPartHeader()).isEqualTo(1000);
        ExchangeLimits read = ExchangeLimits.of(l);
        assertThat(read.maxInflated()).isEqualTo(Long.MAX_VALUE);
        assertThat(read.maxRevision()).isEqualTo(Long.MAX_VALUE);
        assertThat(read.maxPartHeader()).isEqualTo(1000);
    }
}
