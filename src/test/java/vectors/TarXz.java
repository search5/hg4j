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
package vectors;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.tukaani.xz.XZInputStream;

/**
 * {@code .tar.xz} 를 폴더로 푸는 시험 도구(JDK 에 xz 가 없어 org.tukaani:xz 로 해제하고 tar 는 직접 읽는다).
 *
 * <p>지원: 일반 파일, 폴더, 하드 링크(1), 심볼릭 링크(2), pax 확장 머리(경로, 링크 경로, 크기), GNU 긴 이름.
 * 안전: 절대 경로, ".." 가 든 경로, 이미 있는 심볼릭 링크를 지나가는 쓰기는 {@link IOException} 으로 거절한다.
 * 심볼릭 링크의 대상 글은 그대로 만든다(끊어진 링크도 정답에 있다). 파일은 스트림으로 쓰므로 큰 항목도 메모리에 올리지 않는다.
 */
public final class TarXz {
    private static final int BLOCK = 512;

    private TarXz() {}

    /** 풀린 항목 수를 돌려준다. {@code dest} 는 이미 있는 폴더여야 한다. */
    public static int extract(Path archive, Path dest) throws IOException {
        try (InputStream in = new BufferedInputStream(new XZInputStream(Files.newInputStream(archive)), 1 << 16)) {
            return extract(in, dest);
        }
    }

    /** 이미 xz 가 풀린 tar 바이트 스트림을 푼다. */
    public static int extract(InputStream tar, Path dest) throws IOException {
        Path base = dest.toRealPath();
        byte[] header = new byte[BLOCK];
        int count = 0;
        String longName = null;
        String longLink = null;
        Map<String, String> pax = new HashMap<>();
        while (true) {
            if (!readFully(tar, header)) {
                return count;
            }
            if (isZero(header)) {
                return count;
            }
            char type = (char) (header[156] & 0xff);
            long size = size(header);
            String name = text(header, 0, 100);
            if (new String(header, 257, 5, StandardCharsets.ISO_8859_1).equals("ustar")) {
                String prefix = text(header, 345, 155);
                if (!prefix.isEmpty()) {
                    name = prefix + "/" + name;
                }
            }
            String link = text(header, 157, 100);
            int mode = (int) octal(header, 100, 8);

            if (type == 'x') {
                pax.putAll(parsePax(readBytes(tar, size)));
                skipPadding(tar, size);
                continue;
            }
            if (type == 'g') {
                skip(tar, size + padding(size));
                continue;
            }
            if (type == 'L' || type == 'K') {
                String v = trimNul(new String(readBytes(tar, size), StandardCharsets.UTF_8));
                skipPadding(tar, size);
                if (type == 'L') {
                    longName = v;
                } else {
                    longLink = v;
                }
                continue;
            }
            if (longName != null) {
                name = longName;
            }
            if (longLink != null) {
                link = longLink;
            }
            if (pax.containsKey("path")) {
                name = pax.get("path");
            }
            if (pax.containsKey("linkpath")) {
                link = pax.get("linkpath");
            }
            if (pax.containsKey("size")) {
                size = Long.parseLong(pax.get("size"));
            }
            longName = null;
            longLink = null;
            pax.clear();

            Path target = safeTarget(base, name);
            switch (type) {
                case '0', '\0', '7' -> {
                    Files.createDirectories(target.getParent());
                    try (OutputStream out = Files.newOutputStream(target)) {
                        copy(tar, out, size);
                    }
                    skip(tar, padding(size));
                    applyMode(target, mode, false);
                }
                case '5' -> {
                    Files.createDirectories(target);
                    skip(tar, size + padding(size));
                    applyMode(target, mode, true);
                }
                case '2' -> {
                    Files.createDirectories(target.getParent());
                    Files.createSymbolicLink(target, Path.of(link));
                    skip(tar, size + padding(size));
                }
                case '1' -> {
                    Path existing = safeTarget(base, link);
                    Files.createDirectories(target.getParent());
                    try {
                        Files.createLink(target, existing);
                    } catch (IOException | UnsupportedOperationException e) {
                        Files.copy(existing, target, StandardCopyOption.COPY_ATTRIBUTES);
                    }
                    skip(tar, size + padding(size));
                }
                default -> throw new IOException("지원하지 않는 tar 항목 종류 '" + type + "': " + name);
            }
            count++;
        }
    }

    /** 이름이 {@code base} 안을 가리키는지 확인하고 전체 경로를 만든다. 이미 있는 링크를 지나가면 거절. */
    private static Path safeTarget(Path base, String name) throws IOException {
        if (name.startsWith("/") || name.isEmpty()) {
            throw new IOException("절대 경로나 빈 이름은 풀지 않음: '" + name + "'");
        }
        Path cur = base;
        for (String part : name.split("/")) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                throw new IOException("'..' 이 든 이름은 풀지 않음: " + name);
            }
            if (part.indexOf('\0') >= 0) {
                throw new IOException("NUL 이 든 이름: " + name);
            }
            if (Files.isSymbolicLink(cur)) {
                throw new IOException("심볼릭 링크를 지나가는 쓰기는 거절: " + name);
            }
            cur = cur.resolve(part);
        }
        if (cur.equals(base)) {
            return cur;
        }
        // 마지막 조각 앞까지 모두 링크가 아니어야 한다(마지막 조각이 이미 링크인 경우의 덮어쓰기도 거절)
        if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(cur)) {
            throw new IOException("이미 있는 심볼릭 링크 위에는 쓰지 않음: " + name);
        }
        return cur;
    }

    private static void applyMode(Path p, int mode, boolean dir) throws IOException {
        Set<PosixFilePermission> perms = EnumSet.noneOf(PosixFilePermission.class);
        PosixFilePermission[] all = {
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE
        };
        for (int i = 0; i < 9; i++) {
            if ((mode & (1 << (8 - i))) != 0) {
                perms.add(all[i]);
            }
        }
        // 시험이 복사하고 지울 수 있게 소유자 읽기, 쓰기(폴더는 실행도)는 항상 둔다
        perms.add(PosixFilePermission.OWNER_READ);
        perms.add(PosixFilePermission.OWNER_WRITE);
        if (dir) {
            perms.add(PosixFilePermission.OWNER_EXECUTE);
        }
        Files.setPosixFilePermissions(p, perms);
    }

    private static Map<String, String> parsePax(byte[] data) throws IOException {
        Map<String, String> out = new HashMap<>();
        int i = 0;
        while (i < data.length) {
            int sp = i;
            while (sp < data.length && data[sp] != ' ') {
                sp++;
            }
            int len = Integer.parseInt(new String(data, i, sp - i, StandardCharsets.US_ASCII));
            if (len <= 0 || i + len > data.length) {
                throw new IOException("pax 기록이 잘못됨");
            }
            String rec = new String(data, sp + 1, i + len - sp - 2, StandardCharsets.UTF_8);
            int eq = rec.indexOf('=');
            if (eq > 0) {
                out.put(rec.substring(0, eq), rec.substring(eq + 1));
            }
            i += len;
        }
        return out;
    }

    private static long size(byte[] h) {
        if ((h[124] & 0x80) != 0) { // base-256
            long v = h[124] & 0x7f;
            for (int i = 125; i < 136; i++) {
                v = (v << 8) | (h[i] & 0xff);
            }
            return v;
        }
        return octal(h, 124, 12);
    }

    private static long octal(byte[] h, int off, int len) {
        long v = 0;
        for (int i = off; i < off + len; i++) {
            int c = h[i] & 0xff;
            if (c == 0 || c == ' ') {
                if (v == 0 && c == ' ') {
                    continue;
                }
                break;
            }
            v = (v << 3) | (c - '0');
        }
        return v;
    }

    private static String text(byte[] h, int off, int len) {
        int end = off;
        while (end < off + len && h[end] != 0) {
            end++;
        }
        return new String(h, off, end - off, StandardCharsets.UTF_8);
    }

    private static String trimNul(String s) {
        int i = s.indexOf('\0');
        return i < 0 ? s : s.substring(0, i);
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) {
            if (x != 0) {
                return false;
            }
        }
        return true;
    }

    private static long padding(long size) {
        return (BLOCK - size % BLOCK) % BLOCK;
    }

    private static boolean readFully(InputStream in, byte[] buf) throws IOException {
        int n = 0;
        while (n < buf.length) {
            int r = in.read(buf, n, buf.length - n);
            if (r < 0) {
                if (n == 0) {
                    return false;
                }
                throw new IOException("tar 가 중간에 끊김");
            }
            n += r;
        }
        return true;
    }

    private static byte[] readBytes(InputStream in, long size) throws IOException {
        if (size > (1 << 20)) {
            throw new IOException("머리 항목이 너무 큼: " + size);
        }
        byte[] b = new byte[(int) size];
        int n = 0;
        while (n < b.length) {
            int r = in.read(b, n, b.length - n);
            if (r < 0) {
                throw new IOException("tar 가 중간에 끊김");
            }
            n += r;
        }
        return b;
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        skip(in, padding(size));
    }

    private static void skip(InputStream in, long n) throws IOException {
        byte[] sink = new byte[Math.toIntExact(Math.min(n, 1 << 14))];
        long left = n;
        while (left > 0) {
            int r = in.read(sink, 0, (int) Math.min(left, sink.length));
            if (r < 0) {
                throw new IOException("tar 가 중간에 끊김");
            }
            left -= r;
        }
    }

    private static void copy(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buf = new byte[1 << 16];
        long left = size;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(left, buf.length));
            if (r < 0) {
                throw new IOException("tar 가 중간에 끊김");
            }
            out.write(buf, 0, r);
            left -= r;
        }
    }

}
