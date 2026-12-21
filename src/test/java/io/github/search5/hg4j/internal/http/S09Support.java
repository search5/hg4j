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

/** Shared helpers for the S09 tests, including reading repository state through a real hg used as a black box. */
final class S09Support {
    private S09Support() {}

    /** The node list reported by {@code hg log}. */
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

    /** The lfs and largefiles entries among the repository requirements, sorted. */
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

    /** Sends one raw request and reads the response; the write side is shut down after sending so the server sees a short body as complete. */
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
                // The server may have answered first and closed the connection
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

    /** Appends the Host and Connection headers and the terminating blank line to a request line and headers that lack the final blank line. */
    private static String withHost(String head, int port) {
        return head + "\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n";
    }

    /** Lists stray files: temporary files whose names start with {@code tmp-}, and any file that does not look like an object. */
    static List<String> strays(Path objectsDir) throws IOException {
        // The server may delete a temporary file while the directory is being walked (NoSuchFileException), so such a walk is restarted from the beginning.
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
