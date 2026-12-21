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
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Receives a stream bundle file (a bundle2 holding exactly one {@code STREAM2} part).
 *
 * <p>Clone bundles and {@code unbundle} share the same validation ({@link StreamStage}) and the same installation
 * ({@link StreamInstall}). Must be closed, which deletes the temporary directory.
 *
 * @implNote The repository is modified only after the whole file has been unpacked and validated in a scratch directory.
 */
public final class StreamBundleFile implements Closeable {
    private final StreamStage stage;

    private StreamBundleFile(StreamStage stage) {
        this.stage = stage;
    }

    /**
     * Tells whether a file is a bundle2 whose first part is {@code STREAM2}.
     *
     * @param file the bundle file
     * @param limits limits applied while reading the header
     * @return {@code true} for a stream bundle; {@code false} otherwise, also for an unreadable file (the error is normally
     *     reported by the apply path)
     */
    public static boolean isStreamBundle(Path file, ExchangeLimits limits) {
        try (InputStream in = Files.newInputStream(file); BundleReader r = BundleReader.open(in, limits)) {
            if (r.kind() != BundleReader.Kind.BUNDLE2) {
                return false;
            }
            Part first = r.nextPart();
            return first != null && first.kind().equals("stream2");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Unpacks and validates a stream bundle in a scratch directory under the repository directory.
     *
     * @param file the stream bundle file
     * @param hgDir the {@code .hg} directory of the receiving repository
     * @param limits limits applied while reading
     * @param cancelled polled during the work; {@code true} cancels
     * @return the staged bundle; closing it deletes the scratch directory
     * @throws IOException if the file is not a valid stream bundle ({@code BAD_BUNDLE}), a limit is exceeded, or reading
     *     fails; the scratch directory is removed on failure
     */
    public static StreamBundleFile stage(Path file, Path hgDir, ExchangeLimits limits, BooleanSupplier cancelled) throws IOException {
        try (Watchdog wd = new Watchdog(0, 0, cancelled)) {
            Path dir = newStageDir(hgDir);
            boolean done = false;
            try {
                StreamBundleFile f = new StreamBundleFile(read(file, dir, limits, wd));
                done = true;
                return f;
            } finally {
                if (!done) {
                    io.github.search5.hg4j.internal.txn.Recovery.discardScratch(dir);
                }
            }
        }
    }

    /**
     * Makes all received changesets {@code secret}. Call before {@link #install}.
     *
     * @throws IOException if the replacement phase file cannot be written
     */
    public void asSecret() throws IOException {
        stage.markAllSecret();
    }

    /**
     * Installs the staged data into the repository inside an open transaction.
     *
     * @param tx the open transaction
     * @return the nodes of the received changesets
     * @throws IOException if the repository is not empty ({@code USAGE}, as in Mercurial) or installation fails
     */
    public List<byte[]> install(Transaction tx) throws IOException {
        if (StreamInstall.changelogCount(tx.layout()) != 0) {
            throw new TxnException(HgErrorKind.USAGE, "cannot apply stream clone to non empty repository");
        }
        return StreamInstall.install(tx, stage);
    }

    @Override
    public void close() throws IOException {
        stage.close();
    }

    /** Returns a new scratch directory under {@code hgDir} for unpacking; {@link StreamStage#close} removes it. */
    static Path newStageDir(Path hgDir) throws IOException {
        return io.github.search5.hg4j.internal.txn.Recovery.newScratch(hgDir, "stream");
    }

    /** Unpacks the {@code STREAM2} part of the file into {@code dir}; any other part is rejected with {@code BAD_BUNDLE}, since a stream bundle holds only this one. */
    static StreamStage read(Path file, Path dir, ExchangeLimits limits, Watchdog wd) throws IOException {
        StreamStage stage = null;
        boolean done = false;
        try (InputStream in = Files.newInputStream(file); BundleReader r = BundleReader.open(in, limits)) {
            Part part = r.nextPart();
            if (part == null || !part.kind().equals("stream2")) {
                throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream bundle has no stream part");
            }
            stage = StreamStage.receive(dir, part, wd);
            if (r.nextPart() != null) {
                throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream bundle has parts after the stream part");
            }
            r.verifyEnd();
            done = true;
            return stage;
        } finally {
            if (!done && stage != null) {
                stage.close();
            }
        }
    }
}
