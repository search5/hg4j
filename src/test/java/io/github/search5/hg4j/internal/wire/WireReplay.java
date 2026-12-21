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
package io.github.search5.hg4j.internal.wire;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.exchange.WireCanon;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;

/**
 * Replay harness for the recorded S05 server expectations (test-only). Unpacks the repository of a recorded scene as a fresh copy (hgrc, files,
 * links), feeds each step's request (command, arguments, body) to {@link WireServer} without a transport, and compares the response kind and
 * bytes in the way of specification section 18. The S06 and S09 serving units use this class as is, or hand the request object of
 * {@link #request} to transport-layer tests.
 */
public final class WireReplay {
    private static final HexFormat HEX = HexFormat.of();

    private WireReplay() {}

    /** The directory where one scene was unpacked. */
    public record Scene(Path work, Path repo, Map<String, Object> scene) {}

    /** A response: its kind (lower-case name) and body. */
    public record Got(String kind, byte[] data) {}

    /** Unpacks the scene repository into a temporary directory (appends hgrc; files are base64 text, links are symbolic links). */
    public static Scene unpack(Map<String, Object> sc, RepoBundle repos) throws IOException {
        Path work = SafeFiles.newTempDir("s05-");
        String name = Json.str(sc.get("repo"));
        Path copy = repos.freshCopy(name);
        Path repo = work.resolve("r");
        Files.move(copy.resolve(name), repo);
        Files.writeString(repo.resolve(".hg/hgrc"), "\n" + Json.str(sc.get("hgrc")) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        if (sc.get("files") != null) {
            for (Map.Entry<String, Object> e : Json.map(sc.get("files")).entrySet()) {
                Path p = repo.resolve(e.getKey());
                Files.createDirectories(p.getParent());
                Files.write(p, Base64.getDecoder().decode(Json.str(e.getValue())));
            }
        }
        if (sc.get("links") != null) {
            for (Map.Entry<String, Object> e : Json.map(sc.get("links")).entrySet()) {
                Path p = repo.resolve(e.getKey());
                Files.createDirectories(p.getParent());
                Files.createSymbolicLink(p, Path.of(Json.str(e.getValue())));
            }
        }
        return new Scene(work, repo, sc);
    }

    public static OpenRepo open(Path repo) throws IOException {
        return OpenRepo.open(repo, HgEnvironment.builder().build());
    }

    /** Opens the repository with an environment whose limits were set by the application. */
    public static OpenRepo open(Path repo, io.github.search5.hg4j.HgLimits limits) throws IOException {
        return OpenRepo.open(repo, HgEnvironment.builder().limits(limits).build());
    }

    /** Turns a recorded step into a request object (argument values are hex, the body is base64). */
    public static WireRequest request(Map<String, Object> step, String transport) {
        WireRequest.Transport t = transport.equals("ssh") ? WireRequest.Transport.SSH : WireRequest.Transport.HTTP;
        WireRequest r = WireRequest.of(Json.str(step.get("cmd")), t);
        for (Object o : Json.list(step.get("args"))) {
            List<Object> kv = Json.list(o);
            r.arg(Json.str(kv.get(0)), HEX.parseHex(Json.str(kv.get(1))));
        }
        if (step.get("body") != null) {
            r.body(new ByteArrayInputStream(Base64.getDecoder().decode(Json.str(step.get("body")))));
        }
        if (step.get("protocaps") != null) {
            r.peerCaps(Arrays.asList(Json.str(step.get("protocaps")).trim().split("\\s+")));
        }
        return r;
    }

    public static Got call(WireServer server, Map<String, Object> step, String transport) throws IOException {
        try (WireResponse resp = server.execute(request(step, transport))) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            resp.writeTo(b);
            return new Got(resp.kind().name().toLowerCase(java.util.Locale.ROOT), b.toByteArray());
        }
    }

    private static Object canon(String cmd, String kind, byte[] data, boolean raw) throws IOException {
        if (raw) {
            return List.of(new String(data, StandardCharsets.ISO_8859_1));
        }
        if (cmd.equals("stream_out") && kind.equals("rawstream")) {
            return WireCanon.streamOut(data);
        }
        if (kind.equals("stream") && (cmd.equals("getbundle") || cmd.equals("changegroup") || cmd.equals("changegroupsubset"))) {
            return WireCanon.bundle(data);
        }
        if (kind.equals("rawstream") && cmd.equals("unbundle")) {
            return WireCanon.bundle(data);
        }
        if (kind.equals("fail") || kind.equals("unknown")) {
            return List.of();
        }
        return List.of(new String(data, StandardCharsets.ISO_8859_1));
    }

    private static String shortOf(byte[] d) {
        String s = new String(d, 0, Math.min(d.length, 160), StandardCharsets.ISO_8859_1).replace("\n", "\\n");
        return s + (d.length > 160 ? "...(" + d.length + ")" : "");
    }

    /** Compares a response with the recorded one. Returns an empty string when they match, otherwise the reason. */
    public static String compare(Map<String, Object> step, String transport, Got got) throws IOException {
        String cmd = Json.str(step.get("cmd"));
        String wk = Json.str(step.get("kind"));
        byte[] want = Base64.getDecoder().decode(Json.str(step.get("data")));
        byte[] data = got.data();
        if (wk.equals("fail")) {
            return got.kind().equals("fail") || got.kind().equals("err") ? ""
                    : "want fail got " + got.kind() + " " + shortOf(data);
        }
        if (!wk.equals(got.kind())) {
            return "want kind " + wk + " got " + got.kind() + " " + shortOf(data) + " (want " + shortOf(want) + ")";
        }
        if (transport.equals("ssh") && wk.equals("push")) {
            data = firstLine(data);
            want = firstLine(want);
        }
        boolean raw = Boolean.TRUE.equals(step.get("raw"));
        Object w;
        Object g;
        try {
            w = canon(cmd, wk, want, raw);
            g = canon(cmd, got.kind(), data, raw);
        } catch (IOException | RuntimeException e) {
            return "unreadable: " + e + " " + shortOf(data);
        }
        if (w.equals(g)) {
            return "";
        }
        if (step.get("alt") != null) {
            for (Object a : Json.list(step.get("alt"))) {
                if (Arrays.equals(data, Base64.getDecoder().decode(Json.str(a)))) {
                    return "";
                }
            }
        }
        return firstDiff(w, g, want, data);
    }

    private static byte[] firstLine(byte[] d) {
        for (int i = 0; i < d.length; i++) {
            if (d[i] == '\n') {
                return Arrays.copyOf(d, i);
            }
        }
        return d;
    }

    private static String firstDiff(Object w, Object g, byte[] want, byte[] data) {
        if (w instanceof List<?> a && g instanceof List<?> b) {
            for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
                if (!a.get(i).equals(b.get(i))) {
                    return "line " + i + ": want " + clip(a.get(i)) + " got " + clip(b.get(i));
                }
            }
            return "length want " + a.size() + " got " + b.size();
        }
        return "want " + shortOf(want) + " got " + shortOf(data);
    }

    private static String clip(Object o) {
        String s = String.valueOf(o).replace("\n", "\\n");
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
