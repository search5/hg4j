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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Raw HTTP client for tests: sends the request bytes unchanged and returns the status, headers, body (chunked decoding undone) and whether the response was truncated. */
final class RawHttp {
    /** Response. {@code truncated} is true when the chunked terminator is missing or the body is shorter than declared. */
    record Response(int status, Map<String, String> headers, byte[] body, boolean truncated) {
        String text() {
            return new String(body, StandardCharsets.ISO_8859_1);
        }

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    private RawHttp() {}

    static Response send(int port, String method, String path, List<String[]> headers, byte[] body) throws IOException {
        StringBuilder sb = new StringBuilder(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        sb.append("Host: 127.0.0.1:").append(port).append("\r\nConnection: close\r\n");
        boolean hasLen = false;
        for (String[] h : headers) {
            sb.append(h[0]).append(": ").append(h[1]).append("\r\n");
            hasLen |= h[0].equalsIgnoreCase("content-length") || h[0].equalsIgnoreCase("transfer-encoding");
        }
        if (body != null && !hasLen) {
            sb.append("Content-Length: ").append(body.length).append("\r\n");
        }
        sb.append("\r\n");
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.setSoTimeout(60000);
            try {
                s.getOutputStream().write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
                if (body != null) {
                    s.getOutputStream().write(body);
                }
                s.getOutputStream().flush();
            } catch (IOException e) {
                // the server may have answered and closed before receiving the whole body: read the reply that arrived
            }
            byte[] all;
            try {
                all = s.getInputStream().readAllBytes();
            } catch (IOException e) {
                all = new byte[0];
            }
            return parse(all);
        }
    }

    static Response get(int port, String path, String... headerPairs) throws IOException {
        java.util.ArrayList<String[]> h = new java.util.ArrayList<>();
        for (int i = 0; i < headerPairs.length; i += 2) {
            h.add(new String[] {headerPairs[i], headerPairs[i + 1]});
        }
        return send(port, "GET", path, h, null);
    }

    static Response parse(byte[] all) {
        int sep = -1;
        for (int i = 0; i + 3 < all.length; i++) {
            if (all[i] == '\r' && all[i + 1] == '\n' && all[i + 2] == '\r' && all[i + 3] == '\n') {
                sep = i;
                break;
            }
        }
        if (sep < 0) {
            return new Response(0, Map.of(), new byte[0], true);
        }
        String[] lines = new String(all, 0, sep, StandardCharsets.ISO_8859_1).split("\r\n");
        int status = Integer.parseInt(lines[0].split(" ")[1]);
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            headers.putIfAbsent(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT), lines[i].substring(c + 1).trim());
        }
        int pos = sep + 4;
        boolean truncated = false;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            truncated = true;
            while (pos < all.length) {
                int e = pos;
                while (e + 1 < all.length && !(all[e] == '\r' && all[e + 1] == '\n')) {
                    e++;
                }
                if (e + 1 >= all.length) {
                    break;
                }
                int n = Integer.parseInt(new String(all, pos, e - pos, StandardCharsets.ISO_8859_1).split(";")[0].trim(), 16);
                if (n == 0) {
                    truncated = false;
                    break;
                }
                if (e + 2 + n > all.length) {
                    body.write(all, e + 2, all.length - e - 2);
                    break;
                }
                body.write(all, e + 2, n);
                pos = e + 2 + n + 2;
            }
        } else {
            String cl = headers.get("content-length");
            int len = cl == null ? all.length - pos : Integer.parseInt(cl);
            int have = Math.min(len, all.length - pos);
            body.write(all, pos, have);
            truncated = have < len;
        }
        return new Response(status, headers, body.toByteArray(), truncated);
    }
}
