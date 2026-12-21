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
package io.github.search5.hg4j;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

/** Implementation behind {@link HgCursor#of} and {@link HgCursor#empty}: serves an existing list under the {@link HgCursor} contract. */
final class ListCursor<T> implements HgCursor<T> {
    private final List<T> items;
    private boolean iterated;
    private boolean closed;

    ListCursor(List<T> items) {
        this.items = items;
    }

    @Override
    public Iterator<T> iterator() {
        if (iterated) {
            throw new IllegalStateException("iterator() may be called only once");
        }
        iterated = true;
        Iterator<T> it = items.iterator();
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return !closed && it.hasNext();
            }

            @Override
            public T next() {
                if (closed) {
                    throw new NoSuchElementException();
                }
                return it.next();
            }
        };
    }

    @Override
    public void close() {
        closed = true;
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
