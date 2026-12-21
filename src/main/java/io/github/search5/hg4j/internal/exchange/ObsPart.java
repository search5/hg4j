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
package io.github.search5.hg4j.internal.exchange;

import io.github.search5.hg4j.internal.query.ObsRelevance;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.write.ObsMarkerCodec;
import io.github.search5.hg4j.internal.write.ObsMarkerRefusedException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.List;

/**
 * Writes the mandatory {@code OBSMARKERS} part of a getbundle answer or a bundle file: the markers that are
 * relevant to the changesets the receiver will have, without markers that name a secret, archived or internal changeset.
 */
public final class ObsPart {
    private ObsPart() {}

    /**
     * Writes the part, or nothing when no marker is relevant.
     *
     * @param w the bundle2 writer
     * @param obsstore the {@code obsstore} file of the repository
     * @param cl the changelog
     * @param phases the phase of every revision of {@code cl}
     * @param a the revisions the receiver will have
     * @param version the marker format version to write, 0 or 1; markers that version cannot hold stay behind
     * @throws IOException on a read or write failure
     */
    public static void write(Bundle2Writer w, Path obsstore, Revlog cl, byte[] phases, BitSet a, int version) throws IOException {
        ObsRelevance.Selection sel = ObsRelevance.relevantTo(obsstore, cl, phases, a);
        if (sel.count() == 0) {
            return;
        }
        try (OutputStream o = w.beginPart("OBSMARKERS", List.of())) {
            o.write(version);
            sel.forEach(m -> {
                try {
                    if (version == 0 && !ObsMarkerCodec.expressibleV0(m)) {
                        return;
                    }
                    o.write(version == 1 ? ObsMarkerCodec.encodeV1(m) : ObsMarkerCodec.encodeV0(m));
                } catch (ObsMarkerRefusedException e) {
                    // a marker that the chosen version cannot hold stays behind
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
