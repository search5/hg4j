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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** S09 시험의 공통 도구: 실제 hg 블랙박스로 저장소 상태 읽기. */
final class S09Support {
    private S09Support() {}

    /** {@code hg log} 의 node 목록. */
    static List<String> log(Path home, Path repo) throws Exception {
        S06Scenes.Run r = S06Scenes.hg(S06Scenes.HG, home, null, List.of("--config", "storage.revlog.persistent-nodemap.slow-path=allow",
                "-R", repo.toString(), "log", "-T", "{node}\\n"), 60);
        List<String> out = new ArrayList<>();
        for (String s : r.out().split("\\s+")) {
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    /** requires 중 lfs, largefiles(정렬). */
    static List<String> requires(Path repo) throws IOException {
        List<String> out = new ArrayList<>();
        for (String n : List.of("requires", "store/requires")) {
            Path p = repo.resolve(".hg").resolve(n);
            if (Files.exists(p)) {
                for (String s : Files.readString(p).split("\\s+")) {
                    if (s.equals("lfs") || s.equals("largefiles")) {
                        out.add(s);
                    }
                }
            }
        }
        java.util.Collections.sort(out);
        return out;
    }

    static final String LFS_RC = "[web]\nallow-push = *\npush_ssl = false\n[extensions]\nlfs =\n[experimental]\nlfs.disableusercache = true\n"
            + "[format]\nuse-persistent-nodemap = false\n[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";

    static byte[] sha256Bytes(byte[] b) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(b);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String oid(byte[] content) {
        return java.util.HexFormat.of().formatHex(sha256Bytes(content));
    }

    static String sha1(byte[] content) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-1").digest(content));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 원시 요청 하나를 보내고(보낸 뒤 쓰기 쪽을 닫아 서버가 짧은 몸통을 끝으로 보게 한다) 응답을 읽는다. */
    static RawHttp.Response raw(int port, String head, byte[] body) throws IOException {
        try (java.net.Socket s = new java.net.Socket(java.net.InetAddress.getLoopbackAddress(), port)) {
            s.setSoTimeout(60000);
            try {
                s.getOutputStream().write(withHost(head, port).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                if (body != null) {
                    s.getOutputStream().write(body);
                }
                s.getOutputStream().flush();
                s.shutdownOutput();
            } catch (IOException e) {
                // 서버가 먼저 답하고 끊었을 수 있다
            }
            byte[] all;
            try {
                all = s.getInputStream().readAllBytes();
            } catch (IOException e) {
                all = new byte[0];
            }
            return RawHttp.parse(all);
        }
    }

    /** 요청 줄과 머리(끝의 빈 줄 없이) 뒤에 Host 와 Connection 과 빈 줄을 붙인다. */
    private static String withHost(String head, int port) {
        return head + "\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n";
    }

    /** 이름이 {@code tmp-} 로 시작하는 임시 파일이나 객체 모양이 아닌 파일. */
    static List<String> strays(Path objectsDir) throws IOException {
        // 서버가 임시 파일을 지우는 동안 순회하면 파일이 사라질 수 있으므로(NoSuchFileException) 그 경우는 처음부터 다시 훑는다.
        for (int attempt = 0; ; attempt++) {
            try {
                return straysOnce(objectsDir);
            } catch (java.io.UncheckedIOException e) {
                if (!(e.getCause() instanceof java.nio.file.NoSuchFileException) || attempt >= 50) {
                    throw e;
                }
            }
        }
    }

    private static List<String> straysOnce(Path objectsDir) throws IOException {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(objectsDir)) {
            return out;
        }
        try (java.util.stream.Stream<Path> w = Files.walk(objectsDir)) {
            for (Path p : (Iterable<Path>) w.filter(Files::isRegularFile)::iterator) {
                String rel = objectsDir.relativize(p).toString();
                if (!rel.matches("[0-9a-f]{2}/[0-9a-f]{62}")) {
                    out.add(rel);
                }
            }
        }
        return out;
    }

    static Path objectFile(Path repo, String oid) {
        return repo.resolve(".hg/store/lfs/objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2));
    }
}
