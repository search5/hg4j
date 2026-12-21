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
package io.github.search5.hg4j.internal.revlog;

import com.github.luben.zstd.Zstd;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;

/** 시험용 revlog 판 1 쓰기 도구: 읽기 규칙을 손으로 만든 입력으로 확인한다(구현의 쓰기가 아니다). */
final class TestRevlogWriter {
    enum Chunk { ZLIB, ZSTD, UNCOMPRESSED_U, RAW_ZERO, EMPTY }

    private record Rev(int p1, int p2, int link, int flags, int base, byte[] stored, int fullLen, byte[] node) {}

    private final boolean inline;
    private final boolean generalDelta;
    private final int headerFlagsExtra;
    private final List<Rev> revs = new ArrayList<>();
    private final List<byte[]> texts = new ArrayList<>();

    TestRevlogWriter(boolean inline, boolean generalDelta) {
        this(inline, generalDelta, 0);
    }

    TestRevlogWriter(boolean inline, boolean generalDelta, int headerFlagsExtra) {
        this.inline = inline;
        this.generalDelta = generalDelta;
        this.headerFlagsExtra = headerFlagsExtra;
    }

    static byte[] chunk(byte[] text, Chunk kind) {
        switch (kind) {
            case EMPTY:
                return new byte[0];
            case UNCOMPRESSED_U: {
                byte[] r = new byte[text.length + 1];
                r[0] = 'u';
                System.arraycopy(text, 0, r, 1, text.length);
                return r;
            }
            case RAW_ZERO:
                if (text.length == 0 || text[0] != 0) {
                    throw new IllegalArgumentException("0x00 조각은 내용이 0 으로 시작해야 한다");
                }
                return text.clone();
            case ZSTD:
                return Zstd.compress(text);
            default: {
                Deflater d = new Deflater(6);
                d.setInput(text);
                d.finish();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                while (!d.finished()) {
                    out.write(buf, 0, d.deflate(buf));
                }
                d.end();
                return out.toByteArray();
            }
        }
    }

    /** 조각 하나로 된 delta(바탕의 [start,end) 를 data 로 바꿈) 바이트. */
    static byte[] delta(int start, int end, byte[] data) {
        ByteBuffer b = ByteBuffer.allocate(12 + data.length);
        b.putInt(start).putInt(end).putInt(data.length).put(data);
        return b.array();
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }

    byte[] node(int rev) {
        return revs.get(rev).node;
    }

    /** 전체 글로 더한다. */
    int addFull(byte[] text, int p1, int p2, int flags, Chunk kind) {
        return add(text, p1, p2, flags, revs.size(), chunk(text, kind));
    }

    /** delta 로 더한다: {@code stored} 는 delta 바이트를 이미 조각으로 만든 것, {@code base} 는 색인 칸에 쓸 값. */
    int addDelta(byte[] fullText, int p1, int p2, int base, byte[] stored) {
        return add(fullText, p1, p2, 0, base, stored);
    }

    int add(byte[] fullText, int p1, int p2, int flags, int base, byte[] stored) {
        byte[] n1 = p1 < 0 || p1 >= revs.size() ? new byte[20] : revs.get(p1).node;
        byte[] n2 = p2 < 0 || p2 >= revs.size() ? new byte[20] : revs.get(p2).node;
        revs.add(new Rev(p1, p2, revs.size(), flags, base, stored, fullText.length, NodeHash.of(n1, n2, fullText)));
        texts.add(fullText);
        return revs.size() - 1;
    }

    /** 노드를 일부러 틀리게 바꾼다(검증 시험용). */
    void corruptNode(int rev) {
        Rev r = revs.get(rev);
        byte[] n = r.node.clone();
        n[5] ^= 0x55;
        revs.set(rev, new Rev(r.p1, r.p2, r.link, r.flags, r.base, r.stored, r.fullLen, n));
    }

    void write(Path index, Path data) throws IOException {
        ByteArrayOutputStream idx = new ByteArrayOutputStream();
        ByteArrayOutputStream dat = new ByteArrayOutputStream();
        long pos = 0;
        for (int i = 0; i < revs.size(); i++) {
            Rev r = revs.get(i);
            ByteBuffer e = ByteBuffer.allocate(64);
            long offsetFlags = (pos << 16) | r.flags;
            e.putLong(offsetFlags);
            e.putInt(r.stored.length).putInt(r.fullLen).putInt(r.base).putInt(r.link).putInt(r.p1).putInt(r.p2);
            e.put(r.node);
            byte[] entry = e.array();
            if (i == 0) {
                int header = ((inline ? 1 : 0) | (generalDelta ? 2 : 0) | headerFlagsExtra) << 16 | 1;
                ByteBuffer.wrap(entry).putInt(0, header);
            }
            idx.writeBytes(entry);
            if (inline) {
                idx.writeBytes(r.stored);
            } else {
                dat.writeBytes(r.stored);
            }
            pos += r.stored.length;
        }
        Files.write(index, idx.toByteArray());
        if (!inline) {
            Files.write(data, dat.toByteArray());
        }
    }
}
