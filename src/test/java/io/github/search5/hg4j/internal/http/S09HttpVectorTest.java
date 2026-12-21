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

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.api.Hg;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S09 정답 {@code http.json.xz} 65장면(원시 요청 205단계; 기록만 하는 장면과 단계는 뺀다)을 시험용 최소 서블릿 컨테이너 위의 {@code HgHttpServer} 에 보내 견준다
 * (명세 12절: 상태, media type, JSON(href 의 호스트는 HOST, expires_at 은 형식만, error 는 code 만) 또는 본문 길이와 SHA-256,
 * 장면 뒤 객체 폴더, largefiles, 사용자 캐시, changeset 목록과 요구, 저장소 불변, 남는 임시 파일 없음). 한 장면만:
 * 환경 변수 {@code S09_ONLY=<이름 일부>}.
 *
 * <p>정답 처리(명세 L-5): {@code cache-get}, {@code cache-upload-batch} 는 hg 가 읽기에서 객체를 저장소로 링크한 결과를 기대하지만 이
 * 서버는 읽기에서 링크하지 않으므로 끝 상태의 저장소 객체에서 그 객체 하나를 뺀다.
 */
class S09HttpVectorTest {
    private static final String LINKED_BY_HG = "d5e5c877b5f66be85eadb8b0c1ae45c3d03f86cb1d2146f0d3a73d81acb19814";
    private static final Pattern TIME = Pattern.compile("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ");

    @Test
    void httpScenes() throws Exception {
        Map<String, Object> root = Json.map(Vectors.json("S09", "http.json.xz"));
        RepoBundle repos = Vectors.bundle("S09", "repos.tar.xz");
        String only = System.getenv("S09_ONLY");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            String name = Json.str(sc.get("name"));
            if (only != null && !name.contains(only)) {
                continue;
            }
            List<Object> all = Json.list(sc.get("steps"));
            if (all.stream().allMatch(x -> Boolean.TRUE.equals(Json.map(x).get("record")))) {
                continue; // 기록만 하는 장면(명세 재생기도 건너뛴다)
            }
            Path work = SafeFiles.newTempDir("s09-");
            try {
                Path repo = unpack(sc, repos, work);
                String before = S06Scenes.stateHash(repo);
                Map<String, Object> opts = new java.util.HashMap<>(Json.map(sc.get("opts")));
                if (Json.str(sc.get("src")).equals("hg")) {
                    opts.remove("userhdr"); // hg 는 X-Test-User 머리를 사용자로 보지 않는다: hg 정답 장면은 사용자 판정 없이 재생
                }
                try (Hg hg = Hg.open(repo); MiniContainer c = new MiniContainer(S06HttpVectorTest.servletFor(hg, opts))) {
                    List<Object> steps = Json.list(sc.get("steps"));
                    for (int i = 0; i < steps.size(); i++) {
                        Map<String, Object> step = Json.map(steps.get(i));
                        if (Boolean.TRUE.equals(step.get("record"))) {
                            continue;
                        }
                        total++;
                        String ident = name + "#" + i + " " + Json.str(step.get("m")) + " " + clip(Json.str(step.get("path")));
                        String detail;
                        try {
                            detail = step(c.port(), step);
                        } catch (Exception | AssertionError e) {
                            detail = "예외 " + e;
                        }
                        if (detail != null) {
                            failures.add(ident + " : " + detail);
                        }
                    }
                }
                if (Boolean.TRUE.equals(sc.get("unchanged"))) {
                    total++;
                    if (!before.equals(S06Scenes.stateHash(repo))) {
                        failures.add(name + " (저장소 불변) : repository changed");
                    }
                }
                Map<String, String> objs = objects(repo.resolve(".hg/store/lfs/objects"));
                total++;
                List<String> stray = objs.keySet().stream().filter(k -> k.startsWith("stray:")).toList();
                if (!stray.isEmpty()) {
                    failures.add(name + " (남는 파일) : " + stray);
                }
                if (sc.get("final") instanceof Map<?, ?> fm) {
                    Map<String, Object> fin = Json.map(fm);
                    for (Map.Entry<String, Object> e : fin.entrySet()) {
                        total++;
                        Object now = switch (e.getKey()) {
                            case "objects" -> objs;
                            case "largefiles" -> flat(repo.resolve(".hg/largefiles"));
                            case "usercache" -> objects(work.resolve("usercache"), true);
                            case "log" -> S09Support.log(work, repo);
                            case "requires" -> S09Support.requires(repo);
                            default -> null;
                        };
                        Object want = e.getValue();
                        if (e.getKey().equals("objects") && (name.equals("cache-get") || name.equals("cache-upload-batch"))) {
                            Map<String, Object> m = new TreeMap<>(Json.map(want));
                            m.remove(LINKED_BY_HG);
                            want = m;
                        }
                        if (!String.valueOf(now).equals(String.valueOf(sorted(want)))) {
                            failures.add(name + " (끝 상태 " + e.getKey() + ") : want " + clip(String.valueOf(sorted(want))) + " got "
                                    + clip(String.valueOf(now)));
                        }
                    }
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        System.out.println("S09 HTTP 정답: " + total + "건, 실패 " + failures.size());
        assertThat(failures).as("실패 %d/%d\n%s", failures.size(), total, String.join("\n", failures.stream().limit(30).toList()))
                .isEmpty();
    }

    private static Object sorted(Object v) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> t = new TreeMap<>();
            m.forEach((k, x) -> t.put(String.valueOf(k), x));
            return t;
        }
        return v;
    }

    private static String clip(String s) {
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }

    // ------------------------------------------------------------------ 장면 준비

    static Path unpack(Map<String, Object> sc, RepoBundle repos, Path work) throws IOException {
        String name = Json.str(sc.get("repo"));
        Path copy = repos.freshCopy(name);
        Path repo = work.resolve("r");
        Files.move(copy.resolve(name), repo);
        Path cache = work.resolve("usercache");
        Files.writeString(repo.resolve(".hg/hgrc"), Json.str(sc.get("hgrc")).replace("{usercache}", cache.toString()),
                StandardCharsets.UTF_8);
        for (Object d : Json.list(sc.get("damage"))) {
            List<Object> item = Json.list(d);
            String kind = Json.str(item.get(0));
            String oid = Json.str(item.get(1));
            Path base = kind.equals("cache") ? cache : repo.resolve(".hg/store/lfs/objects");
            Path p = base.resolve(oid.substring(0, 2)).resolve(oid.substring(2));
            if (kind.equals("delete")) {
                Files.delete(p);
                continue;
            }
            Files.createDirectories(p.getParent());
            Files.deleteIfExists(p);
            Files.write(p, kind.equals("corrupt") ? "damaged\n".getBytes(StandardCharsets.UTF_8)
                    : Base64.getDecoder().decode(Json.str(item.get(2))));
        }
        return repo;
    }

    private static Map<String, String> objects(Path top) throws IOException {
        return objects(top, false);
    }

    /** 객체 폴더의 {oid: 내용의 SHA-256}. 다른 모양은 {@code stray:상대경로}. 폴더가 없으면(사용자 캐시처럼) 빈 맵이다. {@code cache} 는 사용자 캐시를 읽는 호출임을 나타내며 결과에는 쓰이지 않는다. */
    private static Map<String, String> objects(Path top, boolean cache) throws IOException {
        Map<String, String> out = new TreeMap<>();
        if (!Files.isDirectory(top)) {
            return out;
        }
        try (Stream<Path> w = Files.walk(top)) {
            for (Path p : (Iterable<Path>) w.filter(Files::isRegularFile)::iterator) {
                String rel = top.relativize(p).toString();
                java.util.regex.Matcher m = Pattern.compile("([0-9a-f]{2})/([0-9a-f]{62})").matcher(rel);
                out.put(m.matches() ? m.group(1) + m.group(2) : "stray:" + rel, sha256(Files.readAllBytes(p)));
            }
        }
        return out;
    }

    private static Map<String, String> flat(Path top) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> w = Files.list(top)) {
            for (Path p : (Iterable<Path>) w.filter(Files::isRegularFile)::iterator) {
                if (!p.getFileName().toString().equals("dirstate")) {
                    out.put(p.getFileName().toString(), sha256(Files.readAllBytes(p)));
                }
            }
        }
        return out;
    }

    static String sha256(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ 한 단계

    private static String step(int port, Map<String, Object> step) throws Exception {
        List<String[]> headers = new ArrayList<>();
        for (Object h : Json.list(step.get("headers"))) {
            List<Object> kv = Json.list(h);
            headers.add(new String[] {Json.str(kv.get(0)), Json.str(kv.get(1))});
        }
        byte[] body = step.get("body") == null ? null : Base64.getDecoder().decode(Json.str(step.get("body")));
        if (body != null && Json.str(step.get("path")).contains("cmd=unbundle")) {
            body = withReplycaps(body);
        }
        RawHttp.Response r = RawHttp.send(port, Json.str(step.get("m")), Json.str(step.get("path")), headers, body);
        Map<String, Object> want = Json.map(step.get("expect"));
        if (System.getenv("S09_DEBUG") != null) {
            System.out.println("S09 " + Json.str(step.get("m")) + " " + clip(Json.str(step.get("path"))) + " -> " + r.status() + " "
                    + new String(r.body(), 0, Math.min(r.body().length, 300), StandardCharsets.ISO_8859_1).replace("\n", "\\n"));
        }
        Object st = want.get("status");
        List<Long> ok = new ArrayList<>();
        if (st instanceof List<?> l) {
            l.forEach(x -> ok.add(((Number) x).longValue()));
        } else if (st != null) {
            ok.add(((Number) st).longValue());
        }
        if (!ok.isEmpty() && !ok.contains((long) r.status())) {
            return "status want " + ok + " got " + r.status() + " " + new String(r.body(), 0, Math.min(r.body().length, 100),
                    StandardCharsets.ISO_8859_1).replace("\n", "\\n");
        }
        if (r.truncated() && !Json.str(step.get("m")).equals("HEAD")) {
            return "truncated response";
        }
        if (r.status() == 200) {
            String ct = r.header("content-type");
            ct = ct == null ? "" : ct.split(";")[0];
            if (want.get("ct") != null) {
                String media = switch (ct) {
                    case "application/mercurial-0.1" -> "0.1";
                    case "application/vnd.git-lfs+json" -> "lfs-json";
                    case "application/octet-stream" -> "octet";
                    default -> ct;
                };
                String wantCt = Json.str(want.get("ct"));
                if (!wantCt.equals(media) && !wantCt.equals(ct)) {
                    return "ct want " + wantCt + " got " + ct;
                }
            }
            if (want.get("json") != null) {
                Object got = Json.parse(new String(r.body(), StandardCharsets.UTF_8));
                normalize(got, port);
                if (!sorted(want.get("json")).toString().equals(deepSorted(got).toString())
                        && !deepSorted(want.get("json")).toString().equals(deepSorted(got).toString())) {
                    return "json want " + deepSorted(want.get("json")) + " got " + deepSorted(got);
                }
            }
            if (want.get("length") != null && Json.num(want.get("length")) != r.body().length) {
                return "length want " + Json.num(want.get("length")) + " got " + r.body().length;
            }
            if (want.get("sha") != null && !Json.str(want.get("sha")).equals(sha256(r.body()))) {
                return "sha mismatch";
            }
        } else if (r.status() == 201 && want.get("length") != null && Json.num(want.get("length")) != r.body().length) {
            return "length want " + Json.num(want.get("length")) + " got " + r.body().length;
        }
        return null;
    }

    /**
     * 정답의 unbundle 몸통은 생성기가 만든 bundle2 로 {@code replycaps} 파트가 없다(hg 는 적용한 뒤 응답에서 실패해 변경이 남는다).
     * S07 D-1 은 {@code replycaps} 없는 bundle2 를 거절하므로 맨 앞에 파트를 더해 재생한다(변경이 적용되는지가 이 정답이 보려는
     * 것이다; 명세 12절의 "unbundle 단계의 응답은 보지 않는다").
     */
    static byte[] withReplycaps(byte[] bundle) {
        if (bundle.length < 8 || bundle[0] != 'H' || bundle[1] != 'G' || bundle[2] != '2' || bundle[3] != '0') {
            return bundle;
        }
        byte[] caps = "HG20\nchangegroup=01,02\nerror=abort,unsupportedcontent,pushraced,pushkey\npushkey\n".getBytes(StandardCharsets.US_ASCII);
        java.io.ByteArrayOutputStream part = new java.io.ByteArrayOutputStream();
        byte[] type = "replycaps".getBytes(StandardCharsets.US_ASCII);
        java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
        head.write(type.length);
        head.writeBytes(type);
        head.writeBytes(java.nio.ByteBuffer.allocate(4).putInt(250).array());
        head.write(0);
        head.write(0);
        part.writeBytes(java.nio.ByteBuffer.allocate(4).putInt(head.size()).array());
        part.writeBytes(head.toByteArray());
        part.writeBytes(java.nio.ByteBuffer.allocate(4).putInt(caps.length).array());
        part.writeBytes(caps);
        part.writeBytes(new byte[4]);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(bundle, 0, 8);
        out.writeBytes(part.toByteArray());
        out.write(bundle, 8, bundle.length - 8);
        return out.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static void normalize(Object j, int port) {
        if (!(j instanceof Map<?, ?> top) || !(top.get("objects") instanceof List<?> objs)) {
            return;
        }
        for (Object o : objs) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (m.get("actions") instanceof Map<?, ?> acts) {
                for (Object a : acts.values()) {
                    Map<String, Object> am = (Map<String, Object>) a;
                    am.put("href", String.valueOf(am.get("href")).replace("127.0.0.1:" + port, "HOST"));
                    if (am.get("expires_at") instanceof String s && TIME.matcher(s).matches()) {
                        am.put("expires_at", "TIME");
                    }
                }
            }
            if (m.get("error") instanceof Map<?, ?> e) {
                m.put("error", Map.of("code", e.get("code")));
            }
        }
    }

    @SuppressWarnings("unchecked")
    static Object deepSorted(Object v) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> t = new TreeMap<>();
            m.forEach((k, x) -> t.put(String.valueOf(k), deepSorted(x)));
            return t;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            l.forEach(x -> out.add(deepSorted(x)));
            return out;
        }
        return v;
    }
}
