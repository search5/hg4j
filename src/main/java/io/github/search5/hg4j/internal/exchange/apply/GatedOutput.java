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
package io.github.search5.hg4j.internal.exchange.apply;

import io.github.search5.hg4j.internal.hooks.LimitedOutput;
import java.io.IOException;
import java.io.OutputStream;

/**
 * An output that discards what is written until it is opened.
 *
 * <p>The output of the {@code pretxnopen} hook of a bundle2 push must not reach the client, so it is discarded. Once the
 * transaction is open, {@link #open()} is called and later output goes to the target. If the target is a
 * {@link LimitedOutput}, its limit state is passed through.
 */
final class GatedOutput extends OutputStream implements LimitedOutput {
    private final OutputStream target;
    private volatile boolean open;

    GatedOutput(OutputStream target) {
        this.target = target;
    }

    /** Starts passing output to the target. */
    void open() {
        open = true;
    }

    @Override
    public void write(int b) throws IOException {
        if (open) {
            target.write(b);
        }
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        if (open) {
            target.write(b, off, len);
        }
    }

    @Override
    public void flush() throws IOException {
        if (open) {
            target.flush();
        }
    }

    @Override
    public boolean exceeded() {
        return target instanceof LimitedOutput l && l.exceeded();
    }
}
