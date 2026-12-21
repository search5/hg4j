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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.exchange.BundleException.Reason;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;

/** 재감사 2차 ② 보강(S04): E-80 반복된 Compression 은 마지막 값, E-86 글 값의 UTF-8 바이트와 서로게이트 대체, 글자 경계 자르기. */
class ExchangeGapTest {
    private static BundleReader open(byte[] b) throws IOException {
        return BundleReader.open(new ByteArrayInputStream(b), ExchangeLimits.defaults());
    }

    private static byte[] zlib(byte[] raw) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try (DeflaterOutputStream d = new DeflaterOutputStream(o)) {
            d.write(raw);
        }
        return o.toByteArray();
    }

    /** 스트림 파라미터 줄 뒤에 부분 하나 없이 끝 표시(0)만 있는 bundle2. {@code gz} 면 뒤를 zlib 로 압축한다. */
    private static byte[] bundle(String params, boolean gz) throws IOException {
        byte[] tail = new RawBundles.B().u32(0).done();
        return new RawBundles.B().str("HG20").u32(params.length()).str(params).bytes(gz ? zlib(tail) : tail).done();
    }

    private static boolean reads(byte[] b) {
        try {
            BundleReader r = open(b);
            while (r.nextPart() != null) {
                // 끝까지
            }
            return true;
        } catch (BundleException e) {
            return false;
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void S04_E_80_Compression_이_여러_번_오면_마지막_값을_쓰고_거절하지_않는다() throws Exception {
        // hg 관찰: 마지막 값으로 읽는다
        assertThat(reads(bundle("Compression=UN Compression=GZ", true))).as("UN GZ 뒤는 zlib").isTrue();
        assertThat(reads(bundle("Compression=GZ compression=UN", false))).as("GZ un 뒤는 압축 없음").isTrue();
        assertThat(reads(bundle("Compression=GZ Compression=UN", false))).as("GZ UN 뒤는 압축 없음").isTrue();
        assertThat(reads(bundle("compression=UN Compression=GZ", true))).as("대소문자 달라도 같은 이름").isTrue();
        // 반대로 마지막 값과 맞지 않는 몸통은 읽지 못한다(앞 값을 쓰지 않는다는 증거)
        assertThat(reads(bundle("Compression=UN Compression=GZ", false))).isFalse();
        assertThat(reads(bundle("Compression=GZ Compression=UN", true))).isFalse();
        // 모르는 마지막 값은 거절
        assertThatThrownBy(() -> open(bundle("Compression=GZ Compression=XX", true))).isInstanceOfSatisfying(BundleException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.UNSUPPORTED_SPARAM));
    }

    private static String roundTrip(String value) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(bo, Compression.NONE)) {
            w.writePart("ERROR:ABORT", List.of(PartParam.mandatory("message", value)), new byte[0]);
            w.finish();
        }
        BundleReader r = open(bo.toByteArray());
        Part p = r.nextPart();
        return new String(p.param("message"), StandardCharsets.UTF_8);
    }

    @Test
    void S04_E_86_글_값은_UTF8_바이트_그대로이고_짝_없는_서로게이트는_물음표로_바뀐다() throws Exception {
        assertThat(roundTrip("한글 café end")).isEqualTo("한글 café end");
        assertThat(roundTrip("a\uD800b")).as("짝 없는 상위 서로게이트").isEqualTo("a?b");
        assertThat(roundTrip("a\uDC00b")).as("짝 없는 하위 서로게이트").isEqualTo("a?b");
        assertThat(roundTrip("a😀b")).as("짝 있는 서로게이트는 4바이트 글자").isEqualTo("a😀b");
    }

    @Test
    void S04_E_86_255_바이트를_넘으면_UTF8_글자_가운데에서_끊지_않고_글자_경계까지_물러난다() throws Exception {
        // 2바이트 글자(é): 254바이트 뒤에 2바이트 글자
        String two = "x".repeat(254) + "é";
        assertThat(roundTrip(two)).isEqualTo("x".repeat(254));
        // 3바이트 글자(가) 100개: 255 는 3 의 배수이므로 85 글자
        String three = "가".repeat(100);
        assertThat(roundTrip(three)).isEqualTo("가".repeat(85));
        // 4바이트 글자(😀): 253바이트 뒤에 4바이트 글자는 경계까지 물러나 253 바이트
        String four = "x".repeat(253) + "😀";
        assertThat(roundTrip(four)).isEqualTo("x".repeat(253));
        for (String s : new String[] {two, three, four}) {
            assertThat(roundTrip(s).getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(255);
            assertThat(roundTrip(s)).doesNotContain("�");
        }
    }

    /** zlib 흐름의 끝 표시 뒤 맺음(검사값)을 뺀 것: 마지막 블록 표시 없이 비운 상태에서 멈춘다. */
    private static byte[] zlibWithoutTrailer(byte[] raw) {
        java.util.zip.Deflater d = new java.util.zip.Deflater();
        d.setInput(raw);
        byte[] buf = new byte[256];
        int n = d.deflate(buf, 0, buf.length, java.util.zip.Deflater.SYNC_FLUSH);
        d.end();
        return java.util.Arrays.copyOf(buf, n);
    }

    @Test
    void S04_E_78_끝_표시를_읽은_뒤의_압축_꼬리_없음은_읽기에서는_받고_받는_경로의_verifyEnd_는_거절한다() throws Exception {
        byte[] tail = new RawBundles.B().u32(0).done();
        byte[] noTrailer = new RawBundles.B().str("HG20").u32(14).str("Compression=GZ").bytes(zlibWithoutTrailer(tail)).done();
        // 읽기(끝 표시까지)는 받는다: hg 의 ok-gz-no-trailer
        BundleReader r = open(noTrailer);
        assertThat(r.nextPart()).isNull();
        // 받는 경로가 적용 전에 부르는 verifyEnd 는 잘린 흐름으로 거절한다(S08 R-71, D-7: 의도적 차이)
        assertThatThrownBy(r::verifyEnd).isInstanceOf(IOException.class);
        // 온전한 흐름은 통과
        BundleReader ok = open(bundle("Compression=GZ", true));
        assertThat(ok.nextPart()).isNull();
        ok.verifyEnd();
    }
}
