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

import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartParam;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * One temporary bundle2 file that collects the received data.
 *
 * <p>The file lives inside the repository directory, so it is on the same file system as the store. The changegroup of a
 * clone bundle and the changegroup of the following pull are written into it one after the other, so they are applied in a
 * single transaction. Must be closed; {@link #finish()} writes the end marker.
 */
final class Staging implements Closeable {
    final Path file;
    final Bundle2Writer writer;
    private boolean finished;

    Staging(Path file) throws IOException {
        this.file = file;
        this.writer = Bundle2Writer.create(new BufferedOutputStream(Files.newOutputStream(file), 1 << 16), Bundle2Writer.Compression.NONE);
    }

    /**
     * Copies the changegroups of a downloaded bundle file (bundle1 or bundle2) into the staging file.
     *
     * @param bundle the downloaded bundle
     * @param xl limits applied while reading it
     * @throws IOException if reading fails or the bundle has an unexpected part ({@code BAD_BUNDLE})
     * @implNote Other parts (phases, bookmarks, and so on) are dropped. Tree manifests, {@code stream2}, and
     *     {@code remote-changegroup} parts are rejected.
     */
    void addChangegroupsFrom(Path bundle, ExchangeLimits xl) throws IOException {
        try (InputStream in = Files.newInputStream(bundle); BundleReader r = BundleReader.open(in, xl)) {
            if (r.kind() == BundleReader.Kind.BUNDLE1) {
                try (OutputStream o = writer.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "01")))) {
                    r.bundle1Body().transferTo(o);
                }
                return;
            }
            Part p;
            while ((p = r.nextPart()) != null) {
                if (p.kind().equals("changegroup")) {
                    if (p.param("treemanifest") != null) {
                        throw new RemoteException(io.github.search5.hg4j.errors.HgErrorKind.BAD_BUNDLE, "treemanifest is not supported");
                    }
                    try (OutputStream o = writer.beginPart("CHANGEGROUP", new ArrayList<>(p.params()))) {
                        p.payload().transferTo(o);
                    }
                } else if (p.kind().equals("stream2") || p.kind().equals("remote-changegroup")) {
                    throw new RemoteException(io.github.search5.hg4j.errors.HgErrorKind.BAD_BUNDLE, "unexpected bundle part " + p.kind());
                }
            }
            r.verifyEnd();
        }
    }

    /** Writes the end marker and closes the writer; calling it again does nothing. */
    void finish() throws IOException {
        if (!finished) {
            finished = true;
            writer.finish();
            writer.close();
        }
    }

    @Override
    public void close() throws IOException {
        writer.close();
    }
}
