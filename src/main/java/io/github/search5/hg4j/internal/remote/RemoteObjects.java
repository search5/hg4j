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
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.lfs.LargefileDir;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.internal.lfs.ObjectStoreException;
import io.github.search5.hg4j.internal.query.ObjectFetch;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Fetches the LFS and largefile objects referenced by newly received revisions from the remote.
 *
 * <p>An object that cannot be fetched does not abort the pull; it is recorded in the result list. Only a deadline or a
 * cancellation stops everything.
 *
 * @implNote Object stores write the body to a temporary file, verify the SHA-256 and the length, and only then rename it into
 *     place; an object that cannot be verified is not left behind. A body longer than the declared size stops being read at
 *     that point. Object names are checked for form before they are used in a path or a request. LFS objects come from, in
 *     order: the URL given by the application, the {@code lfs.url} setting, and for an HTTP(S) source
 *     {@code <source>/.git/info/lfs}. An {@code http(s)} URL means the LFS batch API, a lower-case {@code file://} URL a local
 *     folder with the same {@code <2>/<62>} layout, a missing scheme or {@code null} means "not configured", and any other
 *     scheme fails with {@code CONFIG} ({@code lfs: unknown url scheme}, scheme case as written, as in Mercurial 7.2). A local
 *     folder is read only if the application's address policy allows local sources. The batch API is asked once per distinct
 *     oid, in chunks of 1000 objects, and its answer is read within the configured response buffer limit.
 */
final class RemoteObjects {
    private static final int BATCH = 1000;

    private RemoteObjects() {}

    /**
     * Fetches the wanted objects that the target repository does not have yet.
     *
     * @param p pull parameters (target repository, URL, policy, LFS URL)
     * @param peer connection to the remote, used for largefiles and, if it is an {@link HttpPeer}, for LFS downloads
     * @param wants the objects referenced by the received changesets
     * @param wd watchdog for deadline and cancellation
     * @return the number of objects and bytes fetched, and a failure entry for each object not fetched
     * @throws IOException {@code CANCELLED} or {@code TIMEOUT} stop the whole fetch, and so does an invalid LFS setting
     *     ({@code CONFIG}); other failures are reported per object
     */
    static ObjectFetch.Result fetch(RemotePull.Params p, Peer peer, List<ObjectFetch.Want> wants, Watchdog wd) throws IOException {
        List<ObjectFetch.Failure> failures = new ArrayList<>();
        long count = 0;
        long bytes = 0;
        List<ObjectFetch.Want> lfs = new ArrayList<>();
        for (ObjectFetch.Want w : wants) {
            // a name is not used in a path or request before its form is checked
            boolean wellFormed = w.id() != null && (w.largefile() ? LargefileDir.isHash(w.id()) : LfsPointer.isOid(w.id()));
            if (!wellFormed) {
                failures.add(new ObjectFetch.Failure(w, ObjectFetch.Reason.NOT_AVAILABLE));
                continue;
            }
            if (ObjectFetch.present(p.target.layout(), w)) {
                continue;
            }
            if (w.largefile()) {
                Result r = largefile(p, peer, w, wd);
                if (r.ok) {
                    count++;
                    bytes += r.bytes;
                } else {
                    failures.add(new ObjectFetch.Failure(w, r.reason));
                }
            } else {
                lfs.add(w);
            }
        }
        if (!lfs.isEmpty()) {
            Result[] out = new Result[lfs.size()];
            lfsObjects(p, peer, lfs, out, wd);
            for (int i = 0; i < out.length; i++) {
                if (out[i].ok) {
                    count++;
                    bytes += out[i].bytes;
                } else {
                    failures.add(new ObjectFetch.Failure(lfs.get(i), out[i].reason));
                }
            }
        }
        return new ObjectFetch.Result(count, bytes, failures);
    }

    private record Result(boolean ok, long bytes, ObjectFetch.Reason reason) {
        static Result done(long n) {
            return new Result(true, n, ObjectFetch.Reason.NO_SOURCE);
        }

        static Result fail(ObjectFetch.Reason r) {
            return new Result(false, 0, r);
        }
    }

    // ---- LFS ----

    /** Where objects come from: an HTTP(S) base URL, or a local folder ({@code file://}). */
    private sealed interface Source {
        record Http(String base) implements Source {}

        record Folder(Path dir) implements Source {}
    }

    private static final Pattern SCHEME = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]*):");

    /**
     * Chooses the object source: the URL given by the application, then {@code lfs.url} from the configuration, then, for an
     * HTTP(S) source, {@code <source>/.git/info/lfs}. A {@code null} scheme means "not configured", an unknown scheme fails
     * with {@code lfs: unknown url scheme: <s>} (the scheme exactly as given, as in Mercurial 7.2), and a value without a scheme
     * is not read as a URL but treated as not configured.
     */
    private static @Nullable Source lfsSource(RemotePull.Params p) throws IOException {
        if (p.lfsUrl != null && !p.lfsUrl.isBlank()) {
            Source given = classify(p.lfsUrl.strip(), localAllowed(p));
            if (given != null) {
                return given;
            }
        }
        String cfg = p.lfsUrlFromSource ? null : p.target.config().get("lfs", "url");
        if (cfg != null) {
            Source configured = classify(cfg.strip(), localAllowed(p));
            if (configured != null) {
                return configured;
            }
        }
        if (p.url.scheme().equals("http") || p.url.scheme().equals("https")) {
            RemoteUrl u = p.url;
            String base = u.scheme() + "://" + (u.host().indexOf(':') >= 0 ? "[" + u.host() + "]" : u.host())
                    + (u.port() == (u.scheme().equals("https") ? 443 : 80) ? "" : ":" + u.port())
                    + (u.path().endsWith("/") ? u.path() : u.path() + "/");
            return new Source.Http(base + ".git/info/lfs");
        }
        return null;
    }

    /** A {@code file://} object folder is read only if the application's address policy allows local sources, the same rule as for local sources. */
    private static boolean localAllowed(RemotePull.Params p) {
        return p.policy.allowLocalSources();
    }

    private static @Nullable Source classify(String url, boolean localAllowed) throws IOException {
        Matcher m = SCHEME.matcher(url);
        if (!m.find()) {
            return null;
        }
        String scheme = m.group(1);
        String lower = scheme.toLowerCase(Locale.ROOT);
        // only lower-case "file" is known; FILE: is an unknown scheme, as in both Mercurial versions observed
        switch (lower.equals("file") && !scheme.equals(lower) ? "" : lower) {
            case "http", "https" -> {
                return new Source.Http(url);
            }
            case "null" -> {
                return null;
            }
            case "file" -> {
                if (!localAllowed) {
                    throw new RemoteException(HgErrorKind.CONFIG, "lfs: local file urls are not allowed by the address policy");
                }
                return new Source.Folder(fileFolder(url.substring(m.end())));
            }
            default -> throw new RemoteException(HgErrorKind.CONFIG, "lfs: unknown url scheme: " + scheme);
        }
    }

    /**
     * Gets the folder from the text after {@code file:}. The authority must be empty or lower-case {@code localhost}; the path is
     * cut at an unencoded {@code #} or {@code ?} and percent-decoded once (a {@code %} not followed by two hexadecimal digits
     * stays literal). A relative or empty path is rejected with {@code CONFIG}.
     */
    private static Path fileFolder(String rest) throws RemoteException {
        int end = 0;
        while (end < rest.length() && rest.charAt(end) != '#' && rest.charAt(end) != '?') {
            end++;
        }
        String path = rest.substring(0, end);
        if (path.startsWith("//")) {
            int slash = path.indexOf('/', 2);
            String authority = path.substring(2, slash < 0 ? path.length() : slash);
            if (!authority.isEmpty() && !authority.equals("localhost")) {
                throw new RemoteException(HgErrorKind.CONFIG, "file:// URLs can only refer to localhost");
            }
            path = slash < 0 ? "" : path.substring(slash);
        }
        if (!path.startsWith("/")) {
            throw new RemoteException(HgErrorKind.CONFIG, "lfs: invalid file url");
        }
        try {
            return Path.of(percentDecode(path));
        } catch (java.nio.file.InvalidPathException e) {
            throw new RemoteException(HgErrorKind.CONFIG, "lfs: invalid file url");
        }
    }

    private static String percentDecode(String s) {
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        for (int i = 0; i < in.length; i++) {
            int hi = in[i] == '%' && i + 2 < in.length ? Character.digit((char) in[i + 1], 16) : -1;
            int lo = hi >= 0 ? Character.digit((char) in[i + 2], 16) : -1;
            if (lo >= 0) {
                out.write(hi * 16 + lo);
                i += 2;
            } else {
                out.write(in[i]);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** Returns {@code lfs.retry} (default 5): how often an object GET is retried after a 5xx, a connection reset while reading the body, or a read timeout. A value that is not an integer is a {@code CONFIG} error (as in Mercurial 7.2); a negative value counts as zero. */
    private static int retries(RemotePull.Params p) throws IOException {
        String v = p.target.config().get("lfs", "retry");
        if (v == null) {
            return 5;
        }
        try {
            return Math.max(0, Integer.parseInt(v.strip()));
        } catch (NumberFormatException e) {
            throw new RemoteException(HgErrorKind.CONFIG, "config error: lfs.retry is not a valid integer ('" + v + "')");
        }
    }

    private static void lfsObjects(RemotePull.Params p, Peer peer, List<ObjectFetch.Want> wants, Result[] out, Watchdog wd)
            throws IOException {
        Source source = lfsSource(p);
        for (int i = 0; i < out.length; i++) {
            out[i] = Result.fail(ObjectFetch.Reason.NO_SOURCE);
        }
        if (source == null) {
            return;
        }
        if (source instanceof Source.Folder f) {
            folderObjects(p, f.dir(), wants, out, wd);
            return;
        }
        String base = ((Source.Http) source).base();
        int retries = retries(p);
        HttpPeer http = peer instanceof HttpPeer h ? h : new HttpPeer(p.url, new AddressGuard(p.policy), wd, p.received, u -> null,
                p.target.environment().limits().connectTimeout(), p.target.environment().limits().readTimeout(),
                p.target.environment().limits().remoteResponseBufferMaxBytes(), RemoteSecurity.from(p.target.config()));
        try {
            // ask for the same oid only once
            Map<String, List<Integer>> byOid = new LinkedHashMap<>();
            for (int i = 0; i < wants.size(); i++) {
                String oid = wants.get(i).id();
                if (oid == null || !LfsPointer.isOid(oid)) {
                    out[i] = Result.fail(ObjectFetch.Reason.NOT_AVAILABLE);
                    continue;
                }
                byOid.computeIfAbsent(oid, k -> new ArrayList<>()).add(i);
            }
            List<String> oids = new ArrayList<>(byOid.keySet());
            for (int from = 0; from < oids.size(); from += BATCH) {
                wd.check();
                List<String> chunk = oids.subList(from, Math.min(oids.size(), from + BATCH));
                Map<String, Map<String, Object>> answers = batch(p, http, base, chunk, byOid, wants, wd);
                for (String oid : chunk) {
                    Map<String, Object> a = answers == null ? null : answers.get(oid);
                    Result r = a == null ? Result.fail(ObjectFetch.Reason.NOT_AVAILABLE) : download(p, http, oid, a,
                            wants.get(byOid.get(oid).get(0)).size(), wd, retries);
                    for (int idx : byOid.get(oid)) {
                        out[idx] = r;
                    }
                }
            }
        } finally {
            if (http != peer) {
                http.close();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Map<String, Map<String, Object>> batch(RemotePull.Params p, HttpPeer http, String base, List<String> oids,
            Map<String, List<Integer>> byOid, List<ObjectFetch.Want> wants, Watchdog wd) throws IOException {
        StringBuilder sb = new StringBuilder("{\"operation\":\"download\",\"transfers\":[\"basic\"],\"objects\":[");
        for (int i = 0; i < oids.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            long size = wants.get(byOid.get(oids.get(i)).get(0)).size();
            sb.append("{\"oid\":\"").append(oids.get(i)).append("\",\"size\":").append(Math.max(0, size)).append('}');
        }
        sb.append("]}");
        Map<String, String> headers = Map.of("Accept", "application/vnd.git-lfs+json", "Content-Type",
                "application/vnd.git-lfs+json", "User-Agent", "hg4j-lfs-client");
        String url = base.endsWith("/") ? base + "objects/batch" : base + "/objects/batch";
        long max = p.target.environment().limits().remoteResponseBufferMaxBytes();
        try (InputStream in = http.open("POST", url, headers, sb.toString().getBytes(StandardCharsets.UTF_8), true)) {
            Object json = MiniJson.parse(new String(HttpPeer.readBounded(in, max), StandardCharsets.UTF_8));
            if (!(json instanceof Map<?, ?> m) || !(m.get("objects") instanceof List<?> list)) {
                return null;
            }
            Map<String, Map<String, Object>> out = new LinkedHashMap<>();
            for (Object o : list) {
                if (o instanceof Map<?, ?> om && om.get("oid") instanceof String oid) {
                    out.put(oid, (Map<String, Object>) om);
                }
            }
            return out;
        } catch (RemoteException e) {
            if (e.kind() == HgErrorKind.CANCELLED || e.kind() == HgErrorKind.TIMEOUT) {
                throw e;
            }
            return null;
        } catch (IOException e) {
            // the answer could not be read (for example a body shorter than declared): the objects are missing, but the pull does not fail; deadline and cancellation are checked first
            wd.check();
            return null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Result download(RemotePull.Params p, HttpPeer http, String oid, Map<String, Object> a, long size, Watchdog wd,
            int retries) throws IOException {
        if (a.get("error") != null) {
            return Result.fail(ObjectFetch.Reason.MISSING_AT_SOURCE);
        }
        Object actions = a.get("actions");
        Object dl = actions instanceof Map<?, ?> am ? am.get("download") : null;
        if (!(dl instanceof Map<?, ?> dm) || !(dm.get("href") instanceof String href)) {
            return Result.fail(ObjectFetch.Reason.NOT_AVAILABLE);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (dm.get("header") instanceof Map<?, ?> hm) {
            for (Map.Entry<?, ?> e : hm.entrySet()) {
                if (e.getKey() instanceof String k && e.getValue() instanceof String v && safeHeader(k, v)) {
                    headers.put(k, v);
                }
            }
        }
        for (int attempt = 0;; attempt++) {
            try {
                return fetchOne(p, http, oid, href, headers, size, wd);
            } catch (ObjectStoreException e) {
                return Result.fail(ObjectFetch.Reason.MISMATCH); // a short but clean end and a content mismatch are not retried
            } catch (RemoteException e) {
                if (e.kind() == HgErrorKind.CANCELLED || e.kind() == HgErrorKind.TIMEOUT) {
                    throw e;
                }
                if (attempt < retries && e.serverFailure()) {
                    continue; // a transient server failure (5xx) is retried
                }
                return Result.fail(ObjectFetch.Reason.NOT_AVAILABLE); // any other HTTP status, or a failure before the response header
            } catch (BodyReadFailure e) {
                wd.check();
                if (attempt < retries && e.brokenConnection()) {
                    continue;
                }
                return Result.fail(ObjectFetch.Reason.DISCONNECTED); // the connection died while reading the body
            } catch (IOException e) {
                // an I/O error on the storing side (local folder) is not a transfer failure and is not retried
                wd.check();
                return Result.fail(ObjectFetch.Reason.MISMATCH);
            }
        }
    }

    /** Marks an I/O error raised while reading the remote body (a transfer failure), to tell it apart from a local storage error. */
    private static final class BodyReadFailure extends IOException {
        private static final long serialVersionUID = 1L;

        BodyReadFailure(IOException cause) {
            super(cause);
        }

        /** Whether the cause is a connection reset or a read timeout; a body that is short because of a clean end is not. */
        boolean brokenConnection() {
            for (Throwable t = getCause(); t != null; t = t.getCause() == t ? null : t.getCause()) {
                if (t instanceof java.net.SocketException || t instanceof java.net.SocketTimeoutException) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Wraps the remote body so that its read failures surface as {@link BodyReadFailure}. */
    private static final class RemoteBody extends java.io.FilterInputStream {
        RemoteBody(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            try {
                return super.read();
            } catch (IOException e) {
                throw new BodyReadFailure(e);
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                return super.read(b, off, len);
            } catch (IOException e) {
                throw new BodyReadFailure(e);
            }
        }
    }

    /** Downloads one LFS object with a GET and stores it; a read timeout inside this call closes only this stream. */
    private static Result fetchOne(RemotePull.Params p, HttpPeer http, String oid, String href, Map<String, String> headers, long size,
            Watchdog wd) throws IOException {
        LfsObjectDir dir = LfsObjectDir.of(p.target.layout());
        try (InputStream in = http.open("GET", href, headers, null, false)) {
            long expected = size >= 0 ? size : -1;
            Watchdog.Scope own = wd.ownReadLimit();
            try {
                return Result.done(dir.put(oid, new RemoteBody(in), expected, expected).length());
            } finally {
                own.close();
            }
        }
    }

    /** Reads objects from a {@code file://} folder with the same {@code <2>/<62>} layout; only a well-formed oid is used in a path. */
    private static void folderObjects(RemotePull.Params p, Path root, List<ObjectFetch.Want> wants, Result[] out, Watchdog wd)
            throws IOException {
        LfsObjectDir dir = LfsObjectDir.of(p.target.layout());
        for (int i = 0; i < wants.size(); i++) {
            wd.check();
            String oid = wants.get(i).id();
            if (oid == null || !LfsPointer.isOid(oid)) {
                out[i] = Result.fail(ObjectFetch.Reason.NOT_AVAILABLE);
                continue;
            }
            Path file = root.resolve(oid.substring(0, 2)).resolve(oid.substring(2));
            if (!Files.isRegularFile(file)) {
                out[i] = Result.fail(ObjectFetch.Reason.MISSING_AT_SOURCE);
                continue;
            }
            long size = wants.get(i).size();
            try (InputStream in = Files.newInputStream(file)) {
                long expected = size >= 0 ? size : -1;
                out[i] = Result.done(dir.put(oid, in, expected, expected).length());
            } catch (ObjectStoreException e) {
                out[i] = Result.fail(ObjectFetch.Reason.MISMATCH);
            } catch (IOException e) {
                wd.check();
                out[i] = Result.fail(ObjectFetch.Reason.NOT_AVAILABLE);
            }
        }
    }

    /** Whether a header from the server's batch answer may be sent: hop-by-hop and framing headers, malformed names or values, and anything the JDK refuses are dropped, so a remote answer cannot stop the pull. */
    private static boolean safeHeader(String k, String v) {
        String lk = k.toLowerCase(Locale.ROOT);
        if (lk.equals("host") || lk.equals("content-length") || lk.equals("connection") || lk.equals("upgrade") || lk.equals("expect")
                || lk.equals("transfer-encoding")) {
            return false;
        }
        if (!k.chars().allMatch(c -> c > 0x20 && c < 0x7f && c != ':') || !v.chars().noneMatch(c -> c < 0x20 || c == 0x7f)) {
            return false;
        }
        try {
            // drop what the JDK rejects as a header name or value (such as a name that is not a token)
            java.net.http.HttpRequest.newBuilder().header(k, v);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ---- largefiles ----

    /** Fetches one largefile with {@code statlfile} and {@code getlfile}; needs the {@code largefiles} capability. */
    private static Result largefile(RemotePull.Params p, Peer peer, ObjectFetch.Want w, Watchdog wd) throws IOException {
        String sha = w.id();
        if (sha == null || !LargefileDir.isHash(sha) || !peer.has("largefiles")) {
            return Result.fail(ObjectFetch.Reason.NO_SOURCE);
        }
        try {
            byte[] st = peer.call("statlfile", WireClient.args("sha", sha), 64);
            if (!new String(st, StandardCharsets.ISO_8859_1).strip().equals("0")) {
                return Result.fail(ObjectFetch.Reason.MISSING_AT_SOURCE);
            }
            try (InputStream in = peer.rawStream("getlfile", WireClient.args("sha", sha))) {
                // the answer is `<decimal length>\n<content>` over both HTTP and SSH
                ByteArrayOutputStream line = new ByteArrayOutputStream();
                int c;
                while ((c = in.read()) >= 0 && c != '\n' && line.size() < 24) {
                    line.write(c);
                }
                long len;
                try {
                    len = Long.parseLong(line.toString(StandardCharsets.ISO_8859_1).strip());
                } catch (NumberFormatException e) {
                    return Result.fail(ObjectFetch.Reason.NOT_AVAILABLE);
                }
                LargefileDir dir = LargefileDir.of(p.target.layout());
                return Result.done(dir.put(sha, new RemoteBody(in), len, len).length());
            }
        } catch (ObjectStoreException e) {
            return Result.fail(ObjectFetch.Reason.MISMATCH);
        } catch (RemoteException e) {
            if (e.kind() == HgErrorKind.CANCELLED || e.kind() == HgErrorKind.TIMEOUT) {
                throw e;
            }
            return Result.fail(ObjectFetch.Reason.NOT_AVAILABLE);
        } catch (BodyReadFailure e) {
            wd.check();
            return Result.fail(ObjectFetch.Reason.DISCONNECTED);
        } catch (IOException e) {
            wd.check();
            return Result.fail(ObjectFetch.Reason.NOT_AVAILABLE);
        }
    }
}
