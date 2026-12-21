# Security policy

## Supported versions

Security fixes are made for the latest release of hg4j. Older versions are not patched.

## Reporting a vulnerability

Please do **not** open a public issue for a vulnerability.

Report it privately with GitHub's "Report a vulnerability" button on the
[Security tab](https://github.com/search5/hg4j/security/advisories/new) of this repository.
Include the version, a description of the problem, and a way to reproduce it (a small repository or request is best).

You will get an answer as soon as the maintainer can read the report. A fix and an advisory are published together.
Please give us a reasonable time to fix the problem before you make it public.

<!-- Draft note: turn on "Private vulnerability reporting" in Settings > Code security, or the link above does not work. To also accept e-mail, add the address here. -->

## What counts

hg4j serves repositories over HTTP and SSH. Problems in the handling of requests (permission checks, path handling,
resource limits, credential handling) are in scope. See [the security model](manual/docs/security.md) for the
assumptions of the library and the checklist for a server application.
