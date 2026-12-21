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

import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.archive.ArchiveNames;
import io.github.search5.hg4j.internal.query.Archiver;
import io.github.search5.hg4j.internal.query.Query;
import io.github.search5.hg4j.model.ArchiveResult;
import io.github.search5.hg4j.query.ArchiveFormat;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Implementation of {@code hg.archive()}: delegates to the internal {@link Archiver}.
 *
 * @implNote The default format and prefix are derived from the destination name.
 */
final class ArchiveCommands {
    private ArchiveCommands() {}

    static final class Archive implements ArchiveCommand {
        private final HgImpl hg;
        private @Nullable RevisionSelector revision;
        private @Nullable ArchiveFormat format;
        private @Nullable Path destination;
        private @Nullable OutputStream output;
        private @Nullable String prefix;
        private boolean meta = true;
        private final List<String> includes = new ArrayList<>();
        private final List<String> excludes = new ArrayList<>();
        private @Nullable Duration timeout;
        private @Nullable HgProgressMonitor monitor;

        Archive(HgImpl hg) {
            this.hg = hg;
        }

        @Override
        public ArchiveCommand setRevision(RevisionSelector revision) {
            this.revision = revision;
            return this;
        }

        @Override
        public ArchiveCommand setRevision(NodeId revision) {
            this.revision = revision == null ? null : new RevisionSelector.Node(revision);
            return this;
        }

        @Override
        public ArchiveCommand setFormat(ArchiveFormat format) {
            this.format = format;
            return this;
        }

        @Override
        public ArchiveCommand setDestination(Path destination) {
            this.destination = destination;
            this.output = null;
            return this;
        }

        @Override
        public ArchiveCommand setOutput(OutputStream out) {
            this.output = out;
            this.destination = null;
            return this;
        }

        @Override
        public ArchiveCommand setPrefix(@Nullable String prefix) {
            this.prefix = prefix;
            return this;
        }

        @Override
        public ArchiveCommand setMeta(boolean meta) {
            this.meta = meta;
            return this;
        }

        @Override
        public ArchiveCommand addInclude(String pattern) {
            includes.add(pattern);
            return this;
        }

        @Override
        public ArchiveCommand addExclude(String pattern) {
            excludes.add(pattern);
            return this;
        }

        @Override
        public ArchiveCommand setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        @Override
        public ArchiveCommand setProgressMonitor(@Nullable HgProgressMonitor monitor) {
            this.monitor = monitor;
            return this;
        }

        /** The destination name with the format's own suffix removed once (case-insensitive; {@code uzip} and {@code files} have none). */
        private static String stripSuffix(String name, ArchiveFormat f) {
            String[] suffixes = switch (f) {
                case FILES, UZIP -> new String[0];
                case TAR -> new String[] {".tar"};
                case TGZ -> new String[] {".tar.gz", ".tgz"};
                case TBZ2 -> new String[] {".tar.bz2", ".tbz2"};
                case TXZ -> new String[] {".tar.xz", ".txz"};
                case ZIP -> new String[] {".zip"};
            };
            for (String s : suffixes) {
                if (name.toLowerCase(Locale.ROOT).endsWith(s)) {
                    return name.substring(0, name.length() - s.length());
                }
            }
            return name;
        }

        private static @Nullable ArchiveFormat fromName(String name) {
            String n = name.toLowerCase(Locale.ROOT);
            if (n.endsWith(".tar.gz") || n.endsWith(".tgz")) {
                return ArchiveFormat.TGZ;
            }
            if (n.endsWith(".tar.bz2") || n.endsWith(".tbz2")) {
                return ArchiveFormat.TBZ2;
            }
            if (n.endsWith(".tar.xz") || n.endsWith(".txz")) {
                return ArchiveFormat.TXZ;
            }
            if (n.endsWith(".tar")) {
                return ArchiveFormat.TAR;
            }
            if (n.endsWith(".zip")) {
                return ArchiveFormat.ZIP;
            }
            return null;
        }

        @Override
        public ArchiveResult call() throws HgLookupException, HgRejectedException, HgRepositoryException, HgLimitException,
                HgCancelledException {
            if (destination == null && output == null) {
                throw new IllegalArgumentException("a destination or an output stream is required");
            }
            if (output != null && format == null) {
                throw new IllegalArgumentException("a stream destination needs an explicit format");
            }
            if (format == ArchiveFormat.FILES && destination == null) {
                throw new IllegalArgumentException("the FILES format needs a destination folder");
            }
            RunGuard guard = new RunGuard(timeout, monitor);
            byte[] node = null;
            try {
                guard.task("archive", 0);
                guard.check();
                Query q = hg.query();
                int rev = ApiSupport.resolve(q, revision).rev();
                if (rev < 0) {
                    throw new HgRejectedException("no working directory: please specify a revision", HgErrorKind.USAGE);
                }
                node = q.state().revlog().node(rev);
                String destName = null;
                Path dest = destination;
                if (dest != null) {
                    Path fn = dest.getFileName();
                    destName = ArchiveNames.expand(fn == null ? "" : fn.toString(), node, rev);
                    dest = dest.resolveSibling(destName);
                }
                ArchiveFormat fmt = format;
                if (fmt == null) {
                    fmt = fromName(destName);
                    if (fmt == null) {
                        throw new HgRejectedException("unknown archive type", HgErrorKind.USAGE);
                    }
                }
                String pre = prefix == null ? null : ArchiveNames.expand(prefix, node, rev);
                if (pre == null && destName != null && fmt != ArchiveFormat.FILES) {
                    pre = stripSuffix(destName, fmt);
                }
                boolean wantMeta = meta && hg.config().getBoolean("ui", "archivemeta", true);
                Archiver.Request req = new Archiver.Request(fmt.name().toLowerCase(Locale.ROOT), pre, includes, excludes, wantMeta);
                long count;
                if (fmt == ArchiveFormat.FILES) {
                    if (dest == null) {
                        throw new IllegalArgumentException("the FILES format needs a destination folder");
                    }
                    count = Archiver.writeFiles(q, rev, req, dest, bytes -> {
                        if (guard.tripped()) {
                            throw new RunGuard.Abort(guard.cancelled());
                        }
                        guard.update(bytes);
                    });
                } else if (output != null) {
                    count = Archiver.write(q, rev, req, guard.guarded(new CallerStream(output)));
                } else {
                    count = writeFile(q, rev, req, dest, guard);
                }
                return new ArchiveResult(count);
            } catch (IllegalArgumentException e) {
                throw new HgRejectedException(e.getMessage(), HgErrorKind.USAGE);
            } catch (CallerFailure e) {
                throw new HgRepositoryException("cannot write to the output", HgErrorKind.IO, e.getCause());
            } catch (RunGuard.Abort e) {
                throw (HgCancelledException) guard.adapt(e.cancelled);
            } catch (HgException e) {
                throw rethrow(guard.adapt(e));
            } catch (IOException | RuntimeException e) {
                if (e instanceof IllegalStateException) {
                    throw (IllegalStateException) e;
                }
                if (e.getCause() instanceof RunGuard.Abort a) {
                    throw (HgCancelledException) guard.adapt(a.cancelled);
                }
                if (e.getCause() instanceof CallerFailure c) {
                    throw new HgRepositoryException("cannot write to the output", HgErrorKind.IO, c.getCause());
                }
                HgException mapped = ApiSupport.map(e);
                throw rethrow(mapped instanceof HgLookupException l ? ApiSupport.missingAt(l, node) : mapped);
            } finally {
                guard.finish();
            }
        }

        private static long writeFile(Query q, int rev, Archiver.Request req, Path dest, RunGuard guard) throws IOException {
            LazyFile file = new LazyFile(dest);
            try (OutputStream o = guard.guarded(file)) {
                return Archiver.write(q, rev, req, o);
            } catch (IOException | RuntimeException e) {
                // Once writing started (even over a pre-existing file) remove the partial result; devices and pipes are left alone
                if (file.out != null && Files.isRegularFile(dest)) {
                    try {
                        Files.deleteIfExists(dest);
                    } catch (IOException ignore) {
                        // If it cannot be removed it stays
                    }
                }
                throw e;
            }
        }

        private HgLookupException rethrow(HgException e)
                throws HgLookupException, HgRejectedException, HgRepositoryException, HgCancelledException, HgLimitException {
            if (e instanceof HgCancelledException c) {
                throw c;
            }
            if (e instanceof HgLimitException l) {
                throw l;
            }
            if (e instanceof HgLookupException l) {
                throw l;
            }
            if (e instanceof HgRejectedException r) {
                throw r;
            }
            if (e instanceof HgRepositoryException r) {
                throw r;
            }
            throw new HgRepositoryException(e.getMessage(), HgErrorKind.IO, e);
        }
    }

    /** Opens the file on first write, so a rejection during checks creates nothing at the destination. */
    private static final class LazyFile extends OutputStream {
        private final Path path;
        private OutputStream out;

        LazyFile(Path path) {
            this.path = path;
        }

        private OutputStream open() throws IOException {
            if (out == null) {
                out = new java.io.BufferedOutputStream(Files.newOutputStream(path), 1 << 16);
            }
            return out;
        }

        @Override
        public void write(int b) throws IOException {
            open().write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            open().write(b, off, len);
        }

        @Override
        public void close() throws IOException {
            if (out != null) {
                out.close();
            }
        }
    }

    /** Wraps the caller's stream to tell its errors apart; never closes it. */
    private static final class CallerStream extends OutputStream {
        private final OutputStream out;

        CallerStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            try {
                out.write(b);
            } catch (IOException e) {
                throw new CallerFailure(e);
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            try {
                out.write(b, off, len);
            } catch (IOException e) {
                throw new CallerFailure(e);
            }
        }

        @Override
        public void flush() throws IOException {
            try {
                out.flush();
            } catch (IOException e) {
                throw new CallerFailure(e);
            }
        }

        @Override
        public void close() {
            // never closes the caller's stream
        }
    }

    private static final class CallerFailure extends IOException {
        private static final long serialVersionUID = 1L;

        CallerFailure(IOException cause) {
            super(cause);
        }
    }
}
