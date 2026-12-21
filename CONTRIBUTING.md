# Contributing

Thank you for your interest in hg4j. By contributing you agree that your contribution is licensed under the
Apache License 2.0 (see [LICENSE](LICENSE)).

## Building and testing

You need JDK 21. See [BUILD.md](BUILD.md) for the commands, the test groups (`test`, `heavyTest`, ...) and the
build rules (`-Xlint:all -Werror`, no Javadoc warnings). Some tests start the real `hg` program as a black box,
so Mercurial 7.2 must be on the path to run them all.

```
./gradlew --no-daemon test
./gradlew --no-daemon javadoc
```

## Do not copy the source of Mercurial

hg4j 1.2 is a clean-room work: its behavior comes from the documented behavior of Mercurial, the file formats, the
wire protocol and the output of the real `hg` program, **not from reading or translating the Python or C source of
Mercurial** (which is under the GPL). Please keep it that way:

- Do not copy, translate or closely follow code, comments or messages from the Mercurial source.
- Do not name functions of the Mercurial source in comments. Describe the behavior instead.
- If you have read the source of the part you want to change, say so in the pull request so that it can be reviewed.

## Tests first

A change comes with a test that fails before the change and passes after it. The expected values of behavior that
must match Mercurial come from the real `hg` (see `vectors/`: input and expected output recorded from the real `hg`), not from the code under test.

## Pull requests

- Keep a pull request to one subject.
- Public API (`io.github.search5.hg4j`, without `internal`) needs Javadoc. Classes under `internal` are not a
  supported API and may change.
- Add a line to [CHANGELOG.md](CHANGELOG.md) for a change that users can see.
