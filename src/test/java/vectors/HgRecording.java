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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZInputStream;
import org.tukaani.xz.XZOutputStream;

/**
 * 실제 hg(블랙박스)를 매번 부르는 느린 대조 시험을 위한 정답 녹화와 재생.
 *
 * <p>시험은 장면마다 {@link #obtain} 에 (장면 이름, hg 에 시킨 대본 전체, 실제 hg 를 돌리는 코드)를 준다. 녹화의 키는 장면 이름과 hg 버전
 * 글(첫 줄 {@code hg --version}; 예 Python 판 {@code ... (version 7.2)}, Rust 판 {@code ... (version 7.2.4)})이고, 대본의 SHA-256 이 녹화와 다르면 낡은 녹화로 보고 실제 hg 로 돌린다. 모드는 환경 변수로 고른다.
 * <ul>
 *   <li>기본(재생): 키가 맞는 녹화가 있으면 hg 를 부르지 않고 녹화를 돌려준다. 녹화가 없거나 대본이 바뀐 장면만 실제 hg 로 돌리고 알림을 남긴다.
 *   <li>{@code HG4J_HG_LIVE=1}: 모든 장면을 실제 hg 로 돌려 녹화를 다시 쓴다(고른 장면만 돌린 시험이면 나머지 녹화는 그대로 둔다).
 *   <li>{@code HG4J_HG_CHECK=1}: 모든 장면을 실제 hg 로 돌려 녹화와 견주고 다르면 {@link #mismatches()} 에 모은다(녹화는 바꾸지 않는다).
 * </ul>
 * 값은 JSON 으로 쓸 수 있는 Map, List, String, Boolean, Long 만 쓴다. 녹화 파일은 {@code src/test/resources/hg-recordings/<이름>.jsonl.xz}
 * (한 줄에 장면 하나)이다. 재생과 실제 실행이 같은 값 모양을 돌려주므로 비교 코드는 시험이 한 벌만 갖는다.
 */
public final class HgRecording {
    public enum Mode { REPLAY, LIVE, CHECK }

    /** 실제 hg 를 돌려 장면의 관찰 값을 만드는 코드. */
    @FunctionalInterface
    public interface Live {
        Map<String, Object> run() throws Exception;
    }

    private static final String DIR = "hg-recordings";
    private static final Map<String, HgRecording> OPEN = new LinkedHashMap<>();

    private final String name;
    private final String hgBin;
    private final Path file;
    private String version;
    private final Map<String, Record> records = new LinkedHashMap<>();
    private final Set<String> touched = new HashSet<>();
    private final List<String> notices = new ArrayList<>();
    private final List<String> mismatches = new ArrayList<>();
    private int replayed;
    private int live;

    private record Record(String scene, String script, String hg, Map<String, Object> data) {
        String key() {
            return scene + "\t" + hg;
        }
    }

    private HgRecording(String name, String hgBin) {
        this.name = name;
        this.hgBin = hgBin;
        this.file = Path.of("src/test/resources", DIR, name + ".jsonl.xz");
    }

    public static Mode mode() {
        if ("1".equals(System.getenv("HG4J_HG_LIVE"))) {
            return Mode.LIVE;
        }
        return "1".equals(System.getenv("HG4J_HG_CHECK")) ? Mode.CHECK : Mode.REPLAY;
    }

    /** 이름은 녹화 파일 이름(확장자 없이), hgBin 은 실제 hg 실행 파일 경로. */
    public static synchronized HgRecording open(String name, String hgBin) throws IOException {
        HgRecording r = OPEN.get(name + "\t" + hgBin);
        if (r == null) {
            r = new HgRecording(name, hgBin);
            r.load();
            OPEN.put(name + "\t" + hgBin, r);
        }
        return r;
    }

    public static String sha256(String script) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(script.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public boolean hgAvailable() {
        return Files.isExecutable(Path.of(hgBin));
    }

    /** 이 실행에서 쓰는 hg 의 버전 글(첫 줄). hg 가 없으면 환경 변수 HG4J_HG_VERSION, 없으면 경로로 어림한 값. */
    public synchronized String version() {
        if (version == null) {
            String v = null;
            if (hgAvailable()) {
                try {
                    Process p = new ProcessBuilder(hgBin, "--version").redirectErrorStream(true).start();
                    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    p.waitFor(30, TimeUnit.SECONDS);
                    v = out.lines().findFirst().orElse(null);
                } catch (IOException | InterruptedException e) {
                    v = null;
                }
            }
            if (v == null) {
                v = System.getenv("HG4J_HG_VERSION");
            }
            if (v == null) {
                v = hgBin.contains("rust") ? "Mercurial Distributed SCM (version 7.2.4)" : "Mercurial Distributed SCM (version 7.2)";
            }
            version = v;
        }
        return version;
    }

    /** 녹화가 하나라도 있는가(없고 hg 도 없으면 시험이 건너뛴다). */
    public synchronized boolean hasRecordings() {
        return !records.isEmpty();
    }

    /**
     * 장면의 관찰 값을 얻는다. 대본 해시는 hg 에 시킨 모든 것(셸 대본 전체)의 SHA-256 이다.
     */
    public synchronized Map<String, Object> obtain(String scene, String script, Live liveRun) throws Exception {
        String hash = sha256(script);
        String v = version();
        Record rec = records.get(scene + "\t" + v);
        Mode mode = mode();
        touched.add(scene + "\t" + v);
        if (mode == Mode.REPLAY) {
            if (rec != null && rec.script().equals(hash)) {
                replayed++;
                return rec.data();
            }
            notices.add("알림: 장면 " + scene + " 은 " + (rec == null ? "녹화가 없어" : "대본이 바뀌어") + " 실제 hg(" + v + ")로 돌렸다");
            System.err.println(notices.get(notices.size() - 1));
            if (!hgAvailable()) {
                throw new AssertionError("장면 " + scene + ": 녹화가 없거나 낡았고 hg 도 없음 (" + hgBin + ")");
            }
        } else if (!hgAvailable()) {
            throw new AssertionError("모드 " + mode + " 에는 실제 hg 가 필요함: " + hgBin);
        }
        Map<String, Object> got = liveRun.run();
        live++;
        if (mode == Mode.CHECK) {
            if (rec == null || !rec.script().equals(hash)) {
                notices.add("알림: 장면 " + scene + " 은 " + (rec == null ? "녹화가 없어" : "대본이 바뀌어") + " 견주지 못했다");
            } else if (!encode(got).equals(encode(rec.data()))) {
                mismatches.add(scene + ": 녹화와 실제 hg(" + v + ") 가 다름 " + firstDiff(encode(rec.data()), encode(got)));
            }
        } else if (mode == Mode.LIVE) {
            records.put(scene + "\t" + v, new Record(scene, hash, v, got));
        }
        return got;
    }

    public synchronized List<String> notices() {
        return List.copyOf(notices);
    }

    public synchronized List<String> mismatches() {
        return List.copyOf(mismatches);
    }

    public synchronized String summary() {
        return "녹화 " + name + " 모드 " + mode() + " hg " + version() + " 재생 " + replayed + " 실제 " + live + " 알림 " + notices.size() + " 다름 " + mismatches.size();
    }

    /**
     * 재녹화 모드에서 파일을 쓴다. pruneUntouched 가 참이면 이번에 돌지 않은(이 hg 버전의) 녹화는 지운다(전체 장면을 돌았을 때만 참으로).
     * 다른 모드에서는 아무것도 하지 않는다.
     */
    public synchronized void flush(boolean pruneUntouched) throws IOException {
        if (mode() != Mode.LIVE) {
            return;
        }
        String v = version();
        if (pruneUntouched) {
            records.keySet().removeIf(k -> k.endsWith("\t" + v) && !touched.contains(k));
        }
        Files.createDirectories(file.getParent());
        StringBuilder sb = new StringBuilder();
        List<Record> sorted = new ArrayList<>(records.values());
        sorted.sort((a, b) -> a.hg().equals(b.hg()) ? a.scene().compareTo(b.scene()) : a.hg().compareTo(b.hg()));
        for (Record r : sorted) {
            Map<String, Object> line = new TreeMap<>();
            line.put("scene", r.scene());
            line.put("script", r.script());
            line.put("hg", r.hg());
            line.put("data", r.data());
            sb.append(encode(line)).append('\n');
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        LZMA2Options opts = new LZMA2Options(6);
        opts.setDictSize(8 << 20); // 시험 JVM 힙이 작아도 압축기가 죽지 않게
        try (OutputStream out = Files.newOutputStream(tmp);
                XZOutputStream xz = new XZOutputStream(out, opts)) {
            xz.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private void load() throws IOException {
        byte[] raw = null;
        if (Files.isRegularFile(file)) {
            raw = Files.readAllBytes(file);
        } else {
            try (InputStream in = HgRecording.class.getClassLoader().getResourceAsStream(DIR + "/" + name + ".jsonl.xz")) {
                if (in != null) {
                    raw = in.readAllBytes();
                }
            }
        }
        if (raw == null) {
            return;
        }
        String text;
        try (XZInputStream xz = new XZInputStream(new java.io.ByteArrayInputStream(raw))) {
            text = new String(xz.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (Object o : Json.parseLines(text)) {
            Map<String, Object> m = Json.map(o);
            Record r = new Record(Json.str(m.get("scene")), Json.str(m.get("script")), Json.str(m.get("hg")), Json.map(m.get("data")));
            records.put(r.key(), r);
        }
    }

    // ------------------------------------------------------------------ 저장소 사진

    /**
     * 실제 hg 가 만든 저장소 중 읽는 쪽이 쓰는 것(requires, bookmarks, hgrc, store 아래 undo 가 아닌 파일)을 {경로: base64} 로 뜬다.
     * 캐시, dirstate, 작업 사본은 뺀다.
     */
    public static Map<String, Object> snapshotRepo(Path repo) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        Path hg = repo.resolve(".hg");
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile)::iterator) {
                String rel = hg.relativize(p).toString().replace('\\', '/');
                boolean keep = rel.equals("requires") || rel.equals("bookmarks") || rel.equals("hgrc") || rel.equals("branch")
                        || rel.startsWith("store/") && !rel.startsWith("store/undo");
                if (keep) {
                    byte[] bytes = Files.readAllBytes(p);
                    if (rel.equals("store/fncache")) {
                        bytes = sortedFncache(bytes);
                    }
                    files.put(rel, bytes);
                }
            }
        }
        Map<String, Object> out = new TreeMap<>();
        normalizeNodemapUid(files).forEach((k, v) -> out.put(k, Base64.getEncoder().encodeToString(v)));
        return out;
    }

    /** fncache 는 항목 집합이고 줄 순서는 hg 가 실행마다 바꾼다(관찰): 정렬해 같은 저장소가 같은 값이 되게 한다. */
    public static byte[] sortedFncache(byte[] bytes) {
        List<String> lines = new ArrayList<>(new String(bytes, StandardCharsets.ISO_8859_1).lines().toList());
        java.util.Collections.sort(lines);
        return (String.join("\n", lines) + "\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * Rust hg 의 지속 nodemap 은 데이터 파일 이름 {@code <기준>-<uid>.nd} 의 uid(실행마다 무작위 16진)가 docket({@code <기준>.n}, 그 백업 {@code .n.bck},
     * 보류 {@code .n.a})에도 적힌다(docket 의 두 번째 바이트가 uid 길이, 헤더 34바이트 뒤에 uid). 같은 저장소가 같은 값이 되게 uid 를 자리표시자로
     * 바꾼다: docket 을 키 순서로 훑으며 처음 보는 uid 마다 {@code 00000000, 00000001, ...} 를 주고, 같은 uid 를 쓰는 데이터 파일 이름은 기준 이름과 상관없이 모두 바꾼다
     * (죽은 실행이 남긴 보류 docket 은 다른 uid 를 가리켜 데이터 파일이 둘 남을 수 있다).
     */
    public static Map<String, byte[]> normalizeNodemapUid(Map<String, byte[]> files) {
        Map<String, byte[]> out = new TreeMap<>(files);
        Map<String, String> assigned = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> e : new TreeMap<>(files).entrySet()) {
            String rel = e.getKey();
            byte[] d = e.getValue();
            int dot = rel.lastIndexOf(".n");
            String tail = dot < 0 ? "" : rel.substring(dot);
            if (!(tail.equals(".n") || tail.equals(".n.bck") || tail.equals(".n.a")) || d.length < 2 + 8 * 4 || d[0] != 1) {
                continue;
            }
            int uidLen = d[1] & 0xff;
            int at = 2 + 8 * 4;
            if (uidLen == 0 || d.length < at + uidLen) {
                continue;
            }
            String uid = new String(d, at, uidLen, StandardCharsets.ISO_8859_1);
            if (!uid.matches("[0-9a-f]+")) {
                continue;
            }
            String zero = assigned.computeIfAbsent(uid, u -> String.format("%0" + uidLen + "x", assigned.size()));
            String suffix = "-" + uid + ".nd";
            for (String data : files.keySet().stream().filter(k -> k.endsWith(suffix) && out.containsKey(k)).toList()) {
                out.put(data.substring(0, data.length() - suffix.length()) + "-" + zero + ".nd", out.remove(data));
            }
            byte[] nd2 = d.clone();
            System.arraycopy(zero.getBytes(StandardCharsets.ISO_8859_1), 0, nd2, at, uidLen);
            out.put(rel, nd2);
        }
        return out;
    }

    /** {@link #snapshotRepo} 로 뜬 것을 repo/.hg 아래에 되살린다(repo 는 새 폴더). */
    public static void restoreRepo(Map<String, Object> snapshot, Path repo) throws IOException {
        for (Map.Entry<String, Object> e : snapshot.entrySet()) {
            Path p = repo.resolve(".hg").resolve(e.getKey());
            Files.createDirectories(p.getParent());
            Files.write(p, Base64.getDecoder().decode((String) e.getValue()));
        }
    }

    // ------------------------------------------------------------------ JSON 쓰기(키 정렬: 같은 값은 같은 글)

    public static String encode(Object v) {
        StringBuilder sb = new StringBuilder();
        write(sb, v);
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String s) {
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20 || c == 0x7f || c == 0x2028 || c == 0x2029) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            sb.append('"');
        } else if (v instanceof Boolean || v instanceof Number) {
            sb.append(v);
        } else if (v instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : new TreeMap<String, Object>(cast(m)).entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                write(sb, e.getKey());
                sb.append(':');
                write(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof Iterable<?> it) {
            sb.append('[');
            boolean first = true;
            for (Object o : it) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                write(sb, o);
            }
            sb.append(']');
        } else {
            throw new IllegalArgumentException("JSON 으로 쓸 수 없는 값 " + v.getClass());
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    private static String firstDiff(String a, String b) {
        int i = 0;
        while (i < a.length() && i < b.length() && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        int s = Math.max(0, i - 40);
        return "녹화 …" + a.substring(s, Math.min(a.length(), i + 80)) + " / 실제 …" + b.substring(s, Math.min(b.length(), i + 80));
    }
}
