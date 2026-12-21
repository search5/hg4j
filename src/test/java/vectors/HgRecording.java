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
 * Records and replays the observations of slow comparison tests that would otherwise run a real {@code hg} (as a black box) on
 * every run.
 *
 * <p>For each scene a test passes {@link #obtain} the scene name, the complete script given to hg, and the code that runs the
 * real hg. A recording is keyed by the scene name and the hg version string (the first line of {@code hg --version}, for example
 * {@code ... (version 7.2)} for the Python build and {@code ... (version 7.2.4)} for the Rust build). If the SHA-256 of the
 * script differs from the recorded one, the recording is considered outdated and the real hg runs instead. The mode is chosen
 * with environment variables.
 * <ul>
 *   <li>Default (replay): when a recording with a matching key exists, it is returned without calling hg. Only scenes without a
 *       recording, or whose script changed, run the real hg, and a notice is kept.
 *   <li>{@code HG4J_HG_LIVE=1}: runs every scene with the real hg and rewrites the recordings (when a test ran only some scenes,
 *       the other recordings are kept as they are).
 *   <li>{@code HG4J_HG_CHECK=1}: runs every scene with the real hg, compares the result with the recording, and collects any
 *       difference in {@link #mismatches()}; recordings are not modified.
 * </ul>
 * <p>Values must be representable as JSON: only {@code Map}, {@code List}, {@code String}, {@code Boolean} and {@code Long} are
 * used. A recording file is {@code src/test/resources/hg-recordings/<name>.jsonl.xz} with one scene per line. Replay and live
 * execution return values of the same shape, so a test needs only one set of comparison code.
 */
public final class HgRecording {
    public enum Mode { REPLAY, LIVE, CHECK }

    /** Code that runs the real hg and produces the observed values of a scene. */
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

    /** Opens (or returns the already opened) recording; {@code name} is the recording file name without extension and {@code hgBin} is the path of the real hg executable. */
    public static synchronized HgRecording open(String name, String hgBin) throws IOException {
        HgRecording r = OPEN.get(name + "\t" + hgBin);
        if (r == null) {
            r = new HgRecording(name, hgBin);
            r.load();
            OPEN.put(name + "\t" + hgBin, r);
        }
        return r;
    }

    /** Returns the lowercase hex SHA-256 of the script text, used to detect outdated recordings. */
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

    /** The version string (first line of {@code hg --version}) of the hg used in this run; without an hg binary it is taken from the environment variable HG4J_HG_VERSION, and otherwise guessed from the path (a path containing {@code rust} means the Rust build). */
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

    /** Returns whether any recording exists (a test skips itself when there is none and no hg either). */
    public synchronized boolean hasRecordings() {
        return !records.isEmpty();
    }

    /**
     * Returns the observed values of a scene: the recorded ones in replay mode when key and script hash match, otherwise the
     * result of {@code liveRun}. The script hash is the SHA-256 of everything given to hg (the complete shell script).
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
     * Writes the recording file in live (re-record) mode; in other modes it does nothing. If {@code pruneUntouched} is true,
     * recordings for this hg version that were not touched in this run are dropped, so pass true only after all scenes ran.
     * The file is written as XZ-compressed JSON lines, sorted by hg version and scene.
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
        opts.setDictSize(8 << 20); // keep the compressor's memory small so it works even in a small test JVM heap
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

    // ------------------------------------------------------------------ repository snapshots

    /**
     * Takes a snapshot of the parts of a repository created by the real hg that a reader uses (requires, bookmarks, hgrc, branch,
     * and the files under store other than undo files), as a map from path (relative to {@code .hg}) to base64 text. Caches,
     * the dirstate and the working copy are left out.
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

    /** The fncache is a set of entries and hg varies its line order between runs (observed); sorting the lines makes equal repositories yield equal values. */
    public static byte[] sortedFncache(byte[] bytes) {
        List<String> lines = new ArrayList<>(new String(bytes, StandardCharsets.ISO_8859_1).lines().toList());
        java.util.Collections.sort(lines);
        return (String.join("\n", lines) + "\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * Makes the persistent nodemap files of the Rust hg comparable between runs. The data file name {@code <base>-<uid>.nd}
     * contains a random hexadecimal uid that differs on every run, and the same uid is also stored in the docket files
     * ({@code <base>.n}, its backup {@code .n.bck} and the pending {@code .n.a}); the second byte of a docket is the uid length
     * and the uid follows the 34-byte header. The uid is replaced by a placeholder: the dockets are visited in key order, each
     * uid seen for the first time receives the next number ({@code 00000000, 00000001, ...}), and every data file named with
     * that uid is renamed accordingly, whatever its base name. (A pending docket left by a run that died can point to a different
     * uid, so two data files may remain.)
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

    /** Restores a snapshot taken by {@link #snapshotRepo} under {@code repo/.hg}; {@code repo} must be a new folder. */
    public static void restoreRepo(Map<String, Object> snapshot, Path repo) throws IOException {
        for (Map.Entry<String, Object> e : snapshot.entrySet()) {
            Path p = repo.resolve(".hg").resolve(e.getKey());
            Files.createDirectories(p.getParent());
            Files.write(p, Base64.getDecoder().decode((String) e.getValue()));
        }
    }

    // ------------------------------------------------------------------ JSON writing (keys sorted, so equal values give equal text)

    /** Encodes a value as canonical JSON text with map keys sorted, so equal values always produce identical text. */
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
