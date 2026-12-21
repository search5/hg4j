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

import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OperationKind;
import io.github.search5.hg4j.internal.lfs.BatchRequest;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.internal.lfs.LfsStore;
import io.github.search5.hg4j.internal.lfs.ObjectDir;
import io.github.search5.hg4j.internal.lfs.ObjectState;
import io.github.search5.hg4j.internal.lfs.ObjectStoreException;
import io.github.search5.hg4j.internal.push.PreTransactionGate;
import io.github.search5.hg4j.internal.push.PushOrigin;
import io.github.search5.hg4j.internal.query.OpenRepo;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Serves the LFS HTTP endpoints: batch (read), object {@code GET} (read) and object {@code PUT} (write).
 *
 * <p>Classification, permission, read-only mode and request authorization have already been done by {@link HttpWire}.
 *
 * @apiNote Error responses are empty and never carry server paths, exception names or stack traces; details go to the log.
 *     A shortage of heap is answered {@code 503} with {@code Retry-After: 1}, any other unexpected failure {@code 500}, unless
 *     the response is already committed, in which case the failure is rethrown so that the container drops the connection.
 *     Objects that exist only in secret changesets are reported as absent. The instance has no state and is thread safe.
 * @implNote Objects are always streamed and neither an object nor a request body is collected on the heap. Batch verifies the
 *     SHA-256 of each object while reading it, once per distinct oid. {@code GET} opens the file once, verifies it, then rewinds
 *     the same channel and sends it. {@code PUT} streams into a temporary file. The batch response is written while the
 *     objects are checked; the stream is deliberately not closed on failure, because closing would make a truncated JSON
 *     document look like a normal end.
 */
public final class LfsHttpEndpoint implements LfsEndpoint {
    static final String LFS_JSON = "application/vnd.git-lfs+json";
    private static final DateTimeFormatter EXPIRES = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);
    private static final int BUFFER = 64 << 10;
    /** Upper bound of the body that is read and discarded before a refusal is sent, so that a slow client cannot hold the response. */
    private static final long DRAIN_MAX = 1 << 20;
    private static final System.Logger LOG = System.getLogger("io.github.search5.hg4j.lfs");

    /** The shared instance; the endpoint has no state. */
    public static final LfsHttpEndpoint INSTANCE = new LfsHttpEndpoint();

    private LfsHttpEndpoint() {}

    @Override
    public void serve(Call call) throws IOException {
        HttpServletResponse res = call.response();
        try {
            io.github.search5.hg4j.internal.query.HeapInjection.point("lfs.serve");
            if (call.batch()) {
                batch(call);
            } else {
                object(call);
            }
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            if (res.isCommitted()) {
                if (e instanceof IOException io) {
                    throw io;
                }
                throw new IOException("response aborted");
            }
            LOG.log(System.Logger.Level.WARNING, "LFS request failed", e);
            res.resetBuffer();
            if (e instanceof OutOfMemoryError) {
                // heap shortage: 503 with Retry-After: 1 and an empty body
                res.setHeader("Retry-After", "1");
                empty(res, 503);
            } else {
                empty(res, 500);
            }
        }
    }

    private static void empty(HttpServletResponse res, int status) throws IOException {
        res.setStatus(status);
        res.setContentLength(0);
        res.getOutputStream().flush();
    }

    private static LfsStore store(OpenRepo repo) throws IOException {
        return LfsStore.of(repo.layout(), repo.config(), repo.environment().environmentVariables());
    }

    // ---- batch ----

    /** The verdict for one object. A non-null {@code ioMessage} means the object file could not be read. {@code overBudget} marks an object left unchecked because the batch verification limit was reached. */
    private record Verdict(ObjectState state, @Nullable String ioMessage, boolean overBudget) {
        Verdict(ObjectState state, @Nullable String ioMessage) {
            this(state, ioMessage, false);
        }

        boolean ioError() {
            return ioMessage != null;
        }
    }

    /**
     * Answers a batch request.
     *
     * @implNote Status mapping before the body is read: not {@code POST} gives 405, a {@code Content-Type} other than
     *     {@code application/vnd.git-lfs+json} gives 415, an {@code Accept} that is not exactly that type gives 406, a declared
     *     length above {@code HgLimits.lfsBatchBodyMaxBytes} gives 413. A rejected or oversized body gives the rejection's
     *     status after at most 1 MiB is discarded; a body that cannot be read gives 400. Per object: a download action for an
     *     intact object, error 404 for an absent one, 422 for a corrupt one, 500 when the file cannot be read; for an upload
     *     only objects that are not intact get an upload action. Once the sum of the sizes of objects to verify would exceed
     *     {@code HgLimits.lfsBatchVerifyMaxBytes}, the remaining objects get error 429. The action links expire after ten
     *     minutes and carry the client's {@code Basic} authorization on to the object request.
     */
    private void batch(Call call) throws IOException {
        HttpServletRequest req = call.request();
        HttpServletResponse res = call.response();
        if (!"POST".equals(req.getMethod())) {
            empty(res, 405);
            return;
        }
        String ct = req.getHeader("Content-Type");
        String media = ct == null ? "" : ct.split(";", 2)[0].trim();
        if (!media.equalsIgnoreCase(LFS_JSON)) {
            empty(res, 415);
            return;
        }
        if (!LFS_JSON.equals(req.getHeader("Accept"))) {
            empty(res, 406);
            return;
        }
        HgLimits limits = call.repo().environment().limits();
        long max = limits.lfsBatchBodyMaxBytes();
        long declared = HttpWire.declaredLength(req);
        if (declared > max) {
            empty(res, 413);
            return;
        }
        BatchRequest parsed;
        InputStream in = new RequestBody(req.getInputStream());
        try {
            parsed = BatchRequest.parse(in, max);
        } catch (BatchRequest.Rejected r) {
            drain(in, Math.min(max, DRAIN_MAX));
            empty(res, r.status());
            return;
        } catch (ClientAbort e) {
            empty(res, 400);
            return;
        }
        LfsStore store = store(call.repo());
        String hrefBase = origin(req) + prefix(req) + "/.hg/lfs/objects/";
        String auth = req.getHeader("Authorization");
        String header = "{\"Accept\":\"application/vnd.git-lfs\""
                + (auth != null && auth.startsWith("Basic ") ? ",\"Authorization\":" + quote(auth) : "") + "}";
        String expires = EXPIRES.format(Instant.now().plus(10, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS));
        res.setStatus(200);
        res.setContentType(LFS_JSON);
        // not closed on failure: closing would send a truncated JSON document as a normal end
        OutputStream out = new BufferedOutputStream(res.getOutputStream(), BUFFER);
        {
            out.write("{\"transfer\":\"basic\",\"objects\":[".getBytes(StandardCharsets.US_ASCII));
            Map<String, Verdict> seen = new HashMap<>();
            var secret = io.github.search5.hg4j.internal.query.SecretObjects.lfs(call.repo());
            Long verifyMax = limits.lfsBatchVerifyMaxBytes();
            long verified = 0;
            boolean first = true;
            for (BatchRequest.Item item : parsed.objects()) {
                Verdict v = seen.get(item.oid());
                if (v == null) {
                    long cost = 0;
                    boolean concealed = secret.hidden(item.oid());
                    if (verifyMax != null && !concealed) {
                        Path found = store.find(item.oid());
                        cost = found == null ? 0 : Files.size(found);
                    }
                    if (concealed) {
                        v = new Verdict(ObjectState.ABSENT, (String) null); // an object known only from secret changesets is answered as absent
                    } else if (verifyMax != null && verified + cost > verifyMax) {
                        v = new Verdict(ObjectState.ABSENT, null, true); // over the hash verification budget
                    } else {
                        verified += cost;
                        try {
                            v = new Verdict(store.state(item.oid()), (String) null);
                        } catch (IOException e) {
                            v = new Verdict(ObjectState.ABSENT, ioMessage(e));
                        }
                    }
                    seen.put(item.oid(), v);
                }
                StringBuilder sb = new StringBuilder(first ? "" : ",");
                first = false;
                sb.append("{\"oid\":\"").append(item.oid()).append("\",\"size\":").append(item.size());
                String action = "{\"href\":" + quote(hrefBase + item.oid()) + ",\"expires_at\":\"" + expires + "\",\"header\":" + header + "}";
                if (v.overBudget()) {
                    sb.append(",\"error\":{\"code\":429,\"message\":\"The batch verification limit was exceeded\"}");
                } else if (v.ioError()) {
                    sb.append(",\"error\":{\"code\":500,\"message\":").append(quote(java.util.Objects.requireNonNull(v.ioMessage()))).append('}');
                } else if (parsed.upload()) {
                    if (v.state() != ObjectState.OK) {
                        sb.append(",\"actions\":{\"upload\":").append(action).append('}');
                    }
                } else {
                    switch (v.state()) {
                        case OK -> sb.append(",\"actions\":{\"download\":").append(action).append('}');
                        case ABSENT -> sb.append(",\"error\":{\"code\":404,\"message\":\"The object does not exist\"}");
                        case CORRUPT -> sb.append(",\"error\":{\"code\":422,\"message\":\"The object is corrupt\"}");
                        default -> { }
                    }
                }
                sb.append('}');
                out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                io.github.search5.hg4j.internal.query.HeapInjection.point("lfs.batch");
            }
            out.write("]}".getBytes(StandardCharsets.US_ASCII));
            out.close();
        }
    }

    /** The text for an unreadable object in a batch answer: the operating system text, as Mercurial gives it, for a permission problem; a generic text for any other cause so that internals are not exposed. */
    private static String ioMessage(IOException e) {
        return e instanceof java.nio.file.AccessDeniedException ? "Permission denied" : "The object could not be read";
    }

    /**
     * The scheme of the request and its {@code Host} header, used to build the action links.
     *
     * @apiNote The header is used as it comes, as Mercurial does; checking for an allowed host is left to the application (a
     *     proxy, the container or a filter).
     */
    private static String origin(HttpServletRequest req) {
        String host = req.getHeader("Host");
        if (host == null || host.isEmpty()) {
            host = req.getServerName() + ":" + req.getServerPort();
        }
        return req.getScheme() + "://" + host;
    }

    /** The repository address prefix of the request path (with the context, without repeated or trailing slashes): the five pieces of the batch path are removed. */
    private static String prefix(HttpServletRequest req) {
        java.util.List<String> pieces = new java.util.ArrayList<>();
        for (String p : req.getRequestURI().split("/")) {
            if (!p.isEmpty()) {
                pieces.add(p);
            }
        }
        int keep = Math.max(0, pieces.size() - 5);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keep; i++) {
            sb.append('/').append(pieces.get(i));
        }
        return sb.toString();
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                default -> {
                    if (c < 0x20 || c == 0x7f) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static void drain(InputStream in, long cap) {
        try {
            byte[] buf = new byte[BUFFER];
            long total = 0;
            int n;
            while (total < cap && (n = in.read(buf)) >= 0) {
                total += n;
            }
        } catch (IOException e) {
            // unreadable: stop there
        }
    }

    // ---- objects ----

    /** Dispatches an object request: {@code GET} or {@code PUT}; any other method is 405 and a malformed oid is 400. */
    private void object(Call call) throws IOException {
        HttpServletRequest req = call.request();
        HttpServletResponse res = call.response();
        String oid = call.oid();
        if (oid == null || !LfsPointer.isOid(oid)) {
            empty(res, 400);
            return;
        }
        switch (req.getMethod()) {
            case "GET" -> get(call, oid);
            case "PUT" -> put(call, oid);
            default -> empty(res, 405);
        }
    }

    /** Sends an object. Status mapping: 404 for an absent object or one known only from secret changesets, 422 for a corrupt one, 500 for any other state. */
    private void get(Call call, String oid) throws IOException {
        HttpServletResponse res = call.response();
        if (io.github.search5.hg4j.internal.query.SecretObjects.lfs(call.repo()).hidden(oid)) {
            empty(res, 404);
            return;
        }
        try (LfsStore.Opened o = store(call.repo()).open(oid)) {
            switch (o.state()) {
                case ABSENT -> empty(res, 404);
                case CORRUPT -> empty(res, 422);
                case OK -> send(res, o.channel(), o.size());
                default -> empty(res, 500);
            }
        }
    }

    /** Sends {@code size} bytes of the already verified file from its start. When the file became shorter the remainder is not padded; the response is aborted with an {@link IOException}. */
    private static void send(HttpServletResponse res, @Nullable FileChannel ch, long size) throws IOException {
        if (ch == null) {
            empty(res, 500);
            return;
        }
        io.github.search5.hg4j.internal.query.HeapInjection.point("lfs.get");
        res.setStatus(200);
        res.setContentType("application/octet-stream");
        res.setContentLengthLong(size);
        OutputStream out = res.getOutputStream();
        ByteBuffer buf = ByteBuffer.allocate(BUFFER);
        long sent = 0;
        while (sent < size) {
            buf.clear();
            buf.limit((int) Math.min(BUFFER, size - sent));
            int n = ch.read(buf);
            if (n < 0) {
                throw new IOException("the object became shorter while it was sent");
            }
            out.write(buf.array(), 0, n);
            sent += n;
        }
        out.flush();
    }

    /** Marks an I/O error that occurred while reading the request body, to tell it from a disk write error (the former is the client's problem). */
    private static final class ClientAbort extends IOException {
        private static final long serialVersionUID = 1L;

        ClientAbort(IOException cause) {
            super("request body could not be read", cause);
        }
    }

    private static final class RequestBody extends FilterInputStream {
        RequestBody(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            try {
                return in.read();
            } catch (IOException e) {
                throw new ClientAbort(e);
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                return in.read(b, off, len);
            } catch (IOException e) {
                throw new ClientAbort(e);
            }
        }
    }

    /**
     * Stores an uploaded object.
     *
     * @implNote Status mapping: 411 when neither a length nor chunked encoding is given, 413 when the declared or actual size
     *     exceeds {@code HgLimits.uploadObjectMaxBytes}, 403 when the {@code preTransaction} hook rejects, 422 when the
     *     contents do not match the oid, 400 for a truncated or unreadable body, 201 when a new object was created and 200 when
     *     it already existed. The size limit is checked before anything is read.
     */
    private void put(Call call, String oid) throws IOException {
        HttpServletRequest req = call.request();
        HttpServletResponse res = call.response();
        String te = req.getHeader("Transfer-Encoding");
        boolean chunked = te != null && te.toLowerCase(Locale.ROOT).contains("chunked");
        long length = chunked ? -1 : HttpWire.declaredLength(req);
        if (!chunked && length < 0) {
            empty(res, 411);
            return;
        }
        Long limit = call.repo().environment().limits().uploadObjectMaxBytes();
        long max = limit == null ? -1 : limit;
        if (max >= 0 && length > max) {
            empty(res, 413);
            return;
        }
        String url = new PushOrigin("http", req.getRemoteAddr() == null ? "" : req.getRemoteAddr(), call.user()).hookUrl();
        if (PreTransactionGate.rejected(call.repo(), call.hooks(), OperationKind.LFS_UPLOAD, url)) {
            empty(res, 403);
            return;
        }
        ObjectDir.PutResult r;
        try {
            r = store(call.repo()).put(oid, new RequestBody(req.getInputStream()), length, max);
        } catch (ObjectStoreException e) {
            empty(res, switch (e.reason()) {
                case MISMATCH -> 422;
                case TOO_LARGE -> 413;
                case TRUNCATED -> 400;
            });
            return;
        } catch (ClientAbort e) {
            empty(res, 400);
            return;
        }
        res.setStatus(r.created() ? 201 : 200);
        res.setContentType("text/plain; charset=utf-8");
        res.setContentLength(0);
        res.getOutputStream().flush();
    }
}
