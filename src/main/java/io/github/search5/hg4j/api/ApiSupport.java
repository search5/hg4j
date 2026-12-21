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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgCursorException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.model.LfsObjectRef;
import io.github.search5.hg4j.model.ObjectKind;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import org.jspecify.annotations.Nullable;

/** Package-private helpers shared by the public command implementations: error mapping, revision input resolution, lazy cursors. */
final class ApiSupport {
    private ApiSupport() {}

    /** Adds the changeset that tried to read the object to the entries of a missing-object error; other errors pass through unchanged. */
    static HgLookupException missingAt(HgLookupException e, byte @org.jspecify.annotations.Nullable [] changeset) {
        if (changeset == null || e.missingObjects().isEmpty()) {
            return e;
        }
        io.github.search5.hg4j.NodeId node = io.github.search5.hg4j.NodeId.fromBytes(changeset);
        return new HgLookupException(String.valueOf(e.getMessage()), e.missingObjects().stream()
                .map(o -> new LfsObjectRef(o.path(), o.oid(), o.size(), o.kind(), node)).toList());
    }

    /** A malformed pattern is a {@code USAGE} rejection; an exceeded limit is a {@code RESOURCE} limit error. */
    static HgException input(io.github.search5.hg4j.internal.common.HgInputException x) {
        return x.kind() == io.github.search5.hg4j.internal.common.HgInputException.Kind.RESOURCE
                ? new io.github.search5.hg4j.errors.HgLimitException(String.valueOf(x.getMessage()), HgErrorKind.RESOURCE, x)
                : new io.github.search5.hg4j.errors.HgRejectedException(String.valueOf(x.getMessage()), HgErrorKind.USAGE, x);
    }

    /** Maps an internal exception to a public one; the message never carries server paths. */
    static HgException map(Throwable t) {
        Throwable cause = t instanceof UncheckedIOException u ? u.getCause() : t;
        if (cause instanceof HgException h) {
            return h;
        }
        if (cause instanceof io.github.search5.hg4j.errors.HgInternalException i) {
            throw i; // already public: never wrapped a second time
        }
        if (cause instanceof HgCursorException c) {
            return c.failure(); // raised by a cursor read inside this call
        }
        if (cause instanceof io.github.search5.hg4j.internal.common.HgInputException x) {
            return input(x);
        }
        if (cause instanceof OutOfMemoryError) {
            // Even a real heap shortage is not exposed to the application as an OutOfMemoryError
            return new io.github.search5.hg4j.errors.HgLimitException("not enough memory to finish the request", HgErrorKind.RESOURCE);
        }
        if (cause instanceof QueryException q && q.kind() == HgErrorKind.RESOURCE) {
            return new io.github.search5.hg4j.errors.HgLimitException(q.getMessage(), HgErrorKind.RESOURCE);
        }
        if (cause instanceof QueryException q) {
            if (q.kind() == HgErrorKind.LFS_MISSING) {
                List<LfsObjectRef> refs = new ArrayList<>();
                for (QueryException.MissingObject m : q.missing()) {
                    refs.add(new LfsObjectRef(m.path(), m.oid(), m.size(), m.largefile() ? ObjectKind.LARGEFILE : ObjectKind.LFS, null));
                }
                return new HgLookupException(q.getMessage(), refs);
            }
            if (q.kind() == HgErrorKind.USAGE || q.kind() == HgErrorKind.PATH) {
                return new io.github.search5.hg4j.errors.HgRejectedException(q.getMessage(), q.kind());
            }
            return new HgLookupException(q.getMessage(), q.kind());
        }
        if (cause instanceof io.github.search5.hg4j.internal.txn.TxnException x) {
            if (LockStates.isLockedWithOwner(x)) {
                return LockStates.locked(x);
            }
            HgErrorKind k = x.kind();
            return switch (k) {
                case LOCKED, ABANDONED, ROLLBACK_INCOMPLETE, IO, CORRUPT, CONFIG ->
                    new HgRepositoryException(x.getMessage(), k, x.getCause());
                default -> new io.github.search5.hg4j.errors.HgRejectedException(x.getMessage(), k, x.getCause());
            };
        }
        if (cause instanceof RepoFormatException r) {
            HgErrorKind k = r.kind();
            if (k == HgErrorKind.CENSORED) {
                return new HgLookupException(r.getMessage(), k);
            }
            return new HgRepositoryException(r.getMessage(), k);
        }
        if (cause instanceof IOException) {
            return new HgRepositoryException("I/O error while reading the repository", HgErrorKind.IO, cause);
        }
        throw new io.github.search5.hg4j.errors.HgInternalException("unexpected error while reading the repository", cause);
    }

    /** Resolves a revision input in this scope; with no input, the working copy parent ({@code .}, the null node on a server). */
    static Query.Resolved resolve(Query q, @Nullable RevisionSelector selector) throws IOException {
        if (selector == null) {
            return q.resolve(".");
        }
        return switch (selector) {
            case RevisionSelector.Any a -> q.resolve(a.text());
            case RevisionSelector.Rev r -> q.resolveNumber(r.value());
            case RevisionSelector.Node n -> q.resolveNode(n.node().toBytes());
            case RevisionSelector.HexPrefix h -> q.resolvePrefix(h.hex());
            case RevisionSelector.Name n -> q.resolveName(n.name());
            case RevisionSelector.Tip t -> q.resolve("tip");
            case RevisionSelector.NullRevision n -> q.resolve("null");
            case RevisionSelector.WorkingParent w -> q.resolve(".");
        };
    }

    /** Normalizes the path ({@link #normalized}), then treats a {@code ..} component, an absolute path or a NUL byte like a missing path. */
    static byte[] checkedPath(@Nullable String text, @Nullable RepoPath raw, Query q, int rev) throws IOException {
        byte[] b;
        if (raw != null) {
            b = normalized(raw.bytes());
        } else if (text != null) {
            b = q.pathBytes(rev, new String(normalized(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    java.nio.charset.StandardCharsets.UTF_8));
        } else {
            b = new byte[0];
        }
        if (b.length > 0 && isBad(b)) {
            throw new QueryException(HgErrorKind.UNKNOWN, "no such file in the revision");
        }
        return b;
    }

    /** Converts path filter text to bytes: B decides first, then A; a revision picks the ISO-8859-1 form only when it has that form and not the UTF-8 form. */
    static List<byte[]> filterBytes(List<String> texts, Query qa, int a, Query qb, int b) throws IOException {
        List<byte[]> out = new java.util.ArrayList<>(texts.size());
        for (String text : texts) {
            byte[] utf8 = normalized(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String clean = new String(utf8, java.nio.charset.StandardCharsets.UTF_8);
            byte[] found = qb.pathBytes(b, clean);
            out.add(java.util.Arrays.equals(found, utf8) ? qa.pathBytes(a, clean) : found);
        }
        return out;
    }

    /**
     * Removes {@code .} components, repeated {@code /} and a trailing {@code /}, like Mercurial's command line. A path that starts
     * with {@code /} or would become empty is left as is so that a later check rejects it. {@code ..} is not touched (it is rejected).
     */
    static byte[] normalized(byte[] path) {
        if (path.length == 0 || path[0] == '/') {
            return path;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(path.length);
        int start = 0;
        for (int i = 0; i <= path.length; i++) {
            if (i < path.length && path[i] != '/') {
                continue;
            }
            int len = i - start;
            if (len > 0 && !(len == 1 && path[start] == '.')) {
                if (out.size() > 0) {
                    out.write('/');
                }
                out.write(path, start, len);
            }
            start = i + 1;
        }
        return out.size() == 0 ? path : out.toByteArray();
    }

    private static boolean isBad(byte[] b) {
        if (b[0] == '/') {
            return true;
        }
        int start = 0;
        for (int i = 0; i <= b.length; i++) {
            if (i < b.length && b[i] == 0) {
                return true;
            }
            if (i == b.length || b[i] == '/') {
                int len = i - start;
                boolean last = i == b.length;
                if (len == 0 && !last || len == 1 && b[start] == '.' || len == 2 && b[start] == '.' && b[start + 1] == '.') {
                    return true;
                }
                start = i + 1;
            }
        }
        return false;
    }

    static NodeId id(byte[] node) {
        return NodeId.fromBytes(node);
    }

    /** Wraps an iterator as a lazy cursor. A failure while reading is an {@link HgCursorException}; {@code onClose} runs once on close. */
    static <T> HgCursor<T> cursor(Iterator<T> it, Runnable onClose) {
        return new IterCursor<>(it, onClose);
    }

    private static final class IterCursor<T> implements HgCursor<T> {
        private final Iterator<T> it;
        private final Runnable onClose;
        private boolean closed;
        private boolean failed;

        IterCursor(Iterator<T> it, Runnable onClose) {
            this.it = it;
            this.onClose = onClose;
        }

        @Override
        public Iterator<T> iterator() {
            return new Iterator<>() {
                @Override
                public boolean hasNext() {
                    if (closed || failed) {
                        return false;
                    }
                    try {
                        return it.hasNext();
                    } catch (RuntimeException e) {
                        failed = true;
                        throw wrap(e);
                    } catch (OutOfMemoryError e) {
                        failed = true;
                        throw new HgCursorException(map(e));
                    }
                }

                @Override
                public T next() {
                    if (closed || failed) {
                        throw new NoSuchElementException();
                    }
                    try {
                        io.github.search5.hg4j.internal.query.HeapInjection.point("cursor.next");
                        return it.next();
                    } catch (NoSuchElementException e) {
                        throw e;
                    } catch (RuntimeException e) {
                        failed = true;
                        throw wrap(e);
                    } catch (OutOfMemoryError e) {
                        failed = true;
                        throw new HgCursorException(map(e));
                    }
                }
            };
        }

        private static RuntimeException wrap(RuntimeException e) {
            if (e instanceof HgCursorException h) {
                return h;
            }
            return new HgCursorException(map(e));
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                onClose.run();
            }
        }

        @Override
        public List<T> toBoundedList(int max) {
            List<T> out = new ArrayList<>();
            Iterator<T> i = iterator();
            while (out.size() < max && i.hasNext()) {
                out.add(i.next());
            }
            return out;
        }
    }
}
