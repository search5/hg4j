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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** 시험용으로 bundle2 바이트를 손으로 쌓는 도구(제품의 쓰기 층과 독립). */
final class RawBundles {
    private RawBundles() {}

    static final class B {
        final ByteArrayOutputStream o = new ByteArrayOutputStream();

        B u8(int v) {
            o.write(v);
            return this;
        }

        B u32(long v) {
            o.write((int) (v >>> 24));
            o.write((int) (v >>> 16));
            o.write((int) (v >>> 8));
            o.write((int) v);
            return this;
        }

        B str(String s) {
            o.writeBytes(s.getBytes(StandardCharsets.ISO_8859_1));
            return this;
        }

        B bytes(byte[] b) {
            o.writeBytes(b);
            return this;
        }

        byte[] done() {
            return o.toByteArray();
        }
    }

    /** 파트 머리(길이 칸 포함). params: {키, 값} 쌍, 앞 mandatory 개가 필수 칸. */
    static byte[] partHeader(String name, long id, int mandatory, String[]... params) {
        B h = new B().u8(name.length()).str(name).u32(id).u8(mandatory).u8(params.length - mandatory);
        for (String[] p : params) {
            h.u8(p[0].length()).u8(p[1].length());
        }
        for (String[] p : params) {
            h.str(p[0]).str(p[1]);
        }
        byte[] hb = h.done();
        return new B().u32(hb.length).bytes(hb).done();
    }

    /** 조각 하나(길이 칸 포함). */
    static byte[] chunk(byte[] data) {
        return new B().u32(data.length).bytes(data).done();
    }

    static byte[] chunk(String s) {
        return chunk(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    /** 파트 하나: 머리, 조각들(길이 칸을 이미 붙인 것), payload 끝. */
    static byte[] part(String name, long id, int mandatory, String[][] params, byte[]... chunks) {
        B b = new B().bytes(partHeader(name, id, mandatory, params));
        for (byte[] c : chunks) {
            b.bytes(c);
        }
        return b.u32(0).done();
    }

    /** bundle2 하나: 머리, stream 파라미터, 파트들, 끝 표시. */
    static byte[] bundle2(String sparams, byte[]... parts) {
        B b = new B().str("HG20").u32(sparams.length()).str(sparams);
        for (byte[] p : parts) {
            b.bytes(p);
        }
        return b.u32(0).done();
    }
}
