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
package io.github.search5.hg4j.internal.lfs;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * 시험용 저장소 만들기: 정답 저장소 {@code plain}(파일 {@code a} 하나)의 filelog 개정을 LFS 포인터 개정으로 바꾼다. 개정 표시
 * {@code 0x2000} 을 켜고 저장 글을 포인터로 갈아 끼우며 요구 {@code lfs} 를 더한다. 그 개정의 node 는 바뀌지 않는다(LFS 읽기 층은
 * node 를 검사하지 않는다, S01 F-24). 객체 파일은 만들지 않는다.
 */
public final class LfsFixture {
    private LfsFixture() {}

    /** 저장소 폴더를 {@code parent} 아래 {@code name} 으로 만든다. 경로 {@code a} 가 포인터 파일이다. */
    public static Path pointerRepo(Path parent, String name, LfsPointer pointer) throws IOException {
        return rawRepo(parent, name, pointer.toBytes());
    }

    /** 위와 같되 저장 글을 그대로 준다(읽을 수 없는 포인터를 만들 때). */
    public static Path rawRepo(Path parent, String name, byte[] text) throws IOException {
        Path copy = Vectors.bundle("S09", "repos.tar.xz").freshCopy("plain");
        Path repo = parent.resolve(name);
        Files.move(copy.resolve("plain"), repo);
        SafeFiles.deleteTree(copy);
        Files.writeString(repo.resolve(".hg/store/requires"), "lfs\n", StandardCharsets.ISO_8859_1, StandardOpenOption.APPEND);
        Path index = repo.resolve(".hg/store/data/a.i");
        byte[] old = Files.readAllBytes(index);
        byte[] out = new byte[64 + 1 + text.length];
        System.arraycopy(old, 0, out, 0, 64);
        out[6] = 0x20;
        out[7] = 0;
        ByteBuffer.wrap(out).putInt(8, 1 + text.length).putInt(12, text.length);
        out[64] = 'u';
        System.arraycopy(text, 0, out, 65, text.length);
        Files.write(index, out);
        return repo;
    }

    /** 결정적인 의사 난수 바이트 {@code length} 개를 흘려 주는 입력(같은 인자면 같은 바이트). */
    public static InputStream generated(long length, long seed) {
        return new InputStream() {
            long served;
            long state = seed * 0x9E3779B97F4A7C15L + 1;
            final byte[] block = new byte[8];
            int at = 8;

            private int next() {
                if (at == 8) {
                    state ^= state << 13;
                    state ^= state >>> 7;
                    state ^= state << 17;
                    ByteBuffer.wrap(block).putLong(0, state);
                    at = 0;
                }
                return block[at++] & 0xff;
            }

            @Override
            public int read() {
                return served++ < length ? next() : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (served >= length) {
                    return -1;
                }
                int n = (int) Math.min(len, length - served);
                for (int i = 0; i < n; i++) {
                    b[off + i] = (byte) next();
                }
                served += n;
                return n;
            }
        };
    }
}
