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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Test helper that only reads a bundle to the end like the receiving side (accept of spec 12.1). The result is {@code ok} or {@code err KIND TEXT}. */
final class BundleAcceptor {
    private BundleAcceptor() {}

    static String accept(InputStream in, ExchangeLimits limits) {
        try {
            BundleReader r = BundleReader.open(in, limits);
            if (r.kind() == BundleReader.Kind.BUNDLE1) {
                readChangegroup(r.bundle1Body(), 1, limits);
                return "ok";
            }
            Part p;
            while ((p = r.nextPart()) != null) {
                switch (p.kind()) {
                    case "error:abort" -> {
                        byte[] m = p.param("message");
                        throw new BundleException(BundleException.Reason.REMOTE_ABORT,
                                m == null ? "" : new String(m, StandardCharsets.ISO_8859_1));
                    }
                    case "changegroup" -> {
                        byte[] v = p.param("version");
                        readChangegroup(p.payload(), ChangegroupReader.parseVersion(
                                v == null ? "01" : new String(v, StandardCharsets.ISO_8859_1)), limits);
                        if (p.param("treemanifest") != null) {
                            throw new BundleException(BundleException.Reason.FORMAT, "treemanifest");
                        }
                    }
                    default -> { }
                }
            }
            return "ok";
        } catch (BundleException e) {
            return "err " + name(e.reason()) + (e.detail().isEmpty() ? "" : " " + e.detail());
        } catch (IOException | RuntimeException e) {
            return "err unclassified " + e;
        } catch (Error e) {
            return "err error " + e;
        }
    }

    private static String name(BundleException.Reason r) {
        return switch (r) {
            case TRUNCATED -> "truncated";
            case FORMAT, LIMIT -> "format";
            case UNSUPPORTED_SPARAM -> "unsupported-sparam";
            case UNSUPPORTED_PART -> "unsupported-part";
            case UNSUPPORTED_PARAM -> "unsupported-param";
            case REMOTE_ABORT -> "remote-abort";
        };
    }

    private static void readChangegroup(InputStream in, int version, ExchangeLimits limits) throws IOException {
        new ChangegroupReader(in, version, limits).read(new ChangegroupReader.Visitor() {
            @Override
            public void segment(Segment s) { }

            @Override
            public void delta(DeltaEntry e) throws IOException {
                try (InputStream d = e.data()) {
                    d.transferTo(java.io.OutputStream.nullOutputStream());
                }
            }
        });
    }
}
