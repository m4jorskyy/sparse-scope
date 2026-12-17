# SparseScope

[![Latest Release](https://img.shields.io/github/v/release/m4jorskyy/sparse-scope?label=Download%20Latest)](https://github.com/m4jorskyy/sparse-scope/releases/latest)
[![Build & Test](https://github.com/m4jorskyy/sparse-scope/actions/workflows/build.yml/badge.svg)](https://github.com/m4jorskyy/sparse-scope/actions/workflows/build.yml)

**SparseScope** is a JetBrains IDE plugin (IntelliJ IDEA, GoLand, WebStorm, PyCharm, Rider, PhpStorm, CLion — **2024.3+**) for cloning Git repositories with `sparse-checkout` (`--cone` mode), browsing excluded folders, searching them with `Ctrl+F` / `Cmd+F`, and adding or removing directories safely inside the IDE.

## Download & Install

- **Direct download (latest `.zip`):** https://github.com/m4jorskyy/sparse-scope/releases/latest/download/sparse-scope.zip
- **All releases & changelogs:** https://github.com/m4jorskyy/sparse-scope/releases

### Installing in any JetBrains IDE
1. Download [`sparse-scope.zip`](https://github.com/m4jorskyy/sparse-scope/releases/latest/download/sparse-scope.zip) (do **not** unzip it).
2. Open **Settings / Preferences -> Plugins -> ⚙️ (gear icon) -> Install Plugin from Disk...**
3. Select the downloaded `.zip` archive and restart the IDE if prompted.

## Features

- **2-Step Sparse Clone**, accessible from everywhere you normally clone:
  - **Project Switcher dropdown** (*Open... -> Clone Repository... -> Clone with SparseScope...*)
  - **Clone Repository dialog (`Repository URL`)**: switch *Version control* to **Git (SparseScope)** or click **SparseScope** right below *Repository URL* in the left sidebar
  - **Git menu** (*Git -> Clone with SparseScope...*), *File -> New*, and *Welcome Screen*
  1. Downloads metadata with `--no-checkout --sparse --filter=blob:none` by default (automatically falls back if the remote server does not support `--filter`), with collapsible *Advanced Options* for partial-clone filter (`blob:none` / `tree:0` / full), remote branch lookup (`git ls-remote`), and `--depth`.
  2. Opens a folder picker with live `Ctrl+F` / `Cmd+F` search so you choose initial directories before checkout and project import. Canceling automatically cleans up the target directory.
- **Dedicated `SparseScope` Tool Window**:
  - Displays the full folder hierarchy from `HEAD` (`git ls-tree -r -d -z`, cached by `HEAD^{tree}` SHA) with clear visual distinction between checked-out and excluded folders.
  - Instant `Ctrl+F` / `Cmd+F` path search — including **multi-folder search** separated by spaces, commas (`,`), or semicolons (`;`) with one-click **Select matches**, match highlighting, *Compact Middle Paths*, quick status filters (`All` / `Checked-out` / `Excluded`), and a 250-node auto-expand cap for large monorepos (up to ~50k folders).
  - **Hybrid add/remove workflow**: 1-click inline `+` button (or context menu / `Ctrl+Enter`) for immediate folder addition, plus tri-state checkboxes + **Apply** bar for batched additions and removals.
  - **Automatic `--cone` sibling expansion**: unchecking a child of an included parent automatically replaces the parent rule with the remaining sibling folders.
  - **Dirty-file removal safety**: inspects `git status --porcelain=v1 -z -uall` before excluding folders, warns with the list of uncommitted files, and never deletes untracked/ignored files.
  - Works in normal Git repos (*Enable Sparse Checkout...*), detects legacy `non-cone` repos safely, and supports multi-root Git projects.

## Build & Run from Source

Requires JDK 21+ (or a bundled JetBrains Runtime).

```bash
# Run unit and real-Git integration tests
./gradlew test

# Launch a sandboxed JetBrains IDE with SparseScope installed
./gradlew runIde

# Build an installable plugin ZIP (build/distributions/sparse-scope-*.zip)
./gradlew buildPlugin
```

To build locally against an installed JetBrains IDE without downloading an IDE distribution:

```bash
./gradlew test buildPlugin -PlocalIdePath="/Applications/IntelliJ IDEA.app"
```

### Creating a New Release

Push a semver tag `vX.Y.Z` to trigger the automated GitHub Release workflow:

```bash
git tag v0.2.0
git push origin v0.2.0
```

## License

[MIT](LICENSE)
