# Agent instructions

These rules apply to every agent working in this repository, and to every brief an agent writes for another
agent or worker model.

## Commits

- Commit messages carry no `Co-Authored-By:` trailer and no other AI or tool attribution, for any model or tool.
  Decided by Deniz İrgin on 2026-12-17; the repository's history was rewritten the same day to remove earlier
  trailers.
- Never skip hooks (`--no-verify` or similar). Fix what a hook reports instead.
- Use conventional commit subjects: `feat(scope): ...`, `fix(scope): ...`, `docs: ...`, `chore: ...`, `test: ...`.

## Pull requests

- A pull request description may end with the line `🤖 Generated with [Claude Code](https://claude.com/claude-code)`.
- Open pull requests against `main`; never push directly to `main`.

## Documents

- State decisions neutrally in English, with who decided and when; do not quote chat messages.
- Never put a credential, token, password or brokered secret in a document, a fixture or a log, also not a
  test value that looks real. Tests use clearly synthetic sentinels.

## Where things are

- Design: `docs/design.md` ("design section N" in the ADRs refers to it). Vocabulary: `GLOSSARY.md`.
  Decisions: `docs/adr/`.
- Release steps, signing certificate renewal and the Marketplace setup: `RELEASING.md`.
