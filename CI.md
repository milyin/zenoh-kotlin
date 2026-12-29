# CI in zenoh-kotlin

What CI here checks, and how it stays current with the rest of the stack. For
releases see [PUBLISHING.md](PUBLISHING.md); for building against zenoh-flat-jni
source yourself, [README.md](README.md#where-the-native-library-comes-from).

## Contents

- [What CI runs](#what-ci-runs)
- [How the source is resolved](#how-the-source-is-resolved)
- [The pin](#the-pin)
- [Lockfile synchronization](#lockfile-synchronization)
- [Moving the pin by hand](#moving-the-pin-by-hand)
- [What publishing uses](#what-publishing-uses)

## What CI runs

One job per platform, and one command that matters:

```bash
./gradlew jvmTest --info -PuseLocalJni=true
```

That property makes the build resolve `zenoh-flat-jni` from **source** rather
than from Maven Central: `settings.gradle.kts` fetches the commit this
repository's `Cargo.lock` pins, includes it as a composite build, and Gradle
drives cargo for its native library. So the same command reproduces a CI run on
any machine, and CI checks out nothing but this repository.

Nothing else Rust runs here. Formatting, clippy and the native build belong to
zenoh-flat-jni's own CI, which runs them on three platforms for the very commit
pinned here; repeating them from this repository would only add ways for two
toolchains to disagree.

## How the source is resolved

`settings.gradle.kts` decides where `zenoh-flat-jni` comes from before any
project is configured, because a composite build has to be declared at settings
time. In order:

| | | |
| --- | --- | --- |
| `-PlocalJniDir=<path>` | that directory, as it is | `Cargo.toml` not read |
| `-PuseLocalJni=true` | whatever `Cargo.toml` says | `git` → the `Cargo.lock` commit; `path` → that directory |
| neither | Maven snapshot (older callback API) | no composite build |

The middle row is the Rust-shaped one: the manifest is the switch, exactly as it
would be for a Cargo build.

- **`git`** (the committed form) resolves to the commit `Cargo.lock` records. If
  there is no lockfile, or none mentioning zenoh-flat-jni, Gradle runs `cargo
  generate-lockfile` to produce one — the same resolution a `cargo build` here
  would do, needing the network but no compiler. The commit is then fetched into
  `.zenoh-flat-jni/` (gitignored), shallow, and only when that directory is not
  already at it. `-PlocalJniCommit=<sha>` overrides the commit without touching
  the lockfile; it has to be a full 40-character hash, because that is what a
  remote can be asked to fetch.
- **`path`** is honoured with or without the property — it is a deliberate local
  edit, and Cargo would honour it too:

  ```toml
  zenoh-flat-jni = { path = "../zenoh-flat-jni" }
  ```

  Don't commit that form: the lockfile then pins no commit, and the sync below
  cannot resolve a sibling directory on a runner. `git checkout Cargo.toml` when
  you are done — and `Cargo.lock` too, if you ran Cargo while it was set.

## The pin

The root crate records one Git revision for the SDK source build. Gradle
reads its `Cargo.lock`, fetches the commit from
[the JNI fork](https://github.com/milyin/zenoh-flat-jni) and builds the
included project with its own lock. The SDK and generated callback
signatures must move together. No compatible Maven release is assumed.

## Lockfile synchronization

Upstream lockfile synchronization follows the JNI main branch. This fork
sets an explicit `rev` in `Cargo.toml` so refreshing transitive dependencies
keeps the selected JNI commit. The native build uses the JNI checkout's
`Cargo.lock`. Verify both locks when updating.

## Moving the pin by hand

Set `rev` to the new full commit in `Cargo.toml`. From the SDK root, run

```bash
cargo metadata --format-version 1 > /dev/null
cargo metadata --locked --format-version 1 > /dev/null
./gradlew jvmTest -PuseLocalJni=true -Prelease=true
git -C .zenoh-flat-jni rev-parse HEAD
```

Check the fetched commit against the manifest and lock. Commit the
manifest and lock together after testing both source selections.

## What publishing uses

The following describes the upstream publication process. The development
port in this fork is for source builds only.

A **release** does not use any of this. It resolves
`org.eclipse.zenoh:zenoh-flat-jni:$zenohFlatJniVersion` from Maven Central like
any other consumer; the pin, the lockfile and the composite build play no part.
There, `zenohFlatJniVersion` says which **release** the SDK is published against
and `Cargo.lock` says which **commit** it is tested against, and moving one does
not move the other.

A **snapshot** makes them the same commit, by construction. It has to satisfy
two things at once — it must publish even if zenoh-flat-jni's CI has never run,
and the dependency it names must exist and be the code it compiled against — and
the only construction that does both is to publish what it depends on:

```text
Cargo.lock pin ──> build zenoh-flat-jni from that commit
                   publish it as 1.9.0-kotlin-SNAPSHOT
                                   |
                                   v
                   build the SDK against that coordinate
                   publish zenoh-kotlin:<version>-SNAPSHOT
```

So on `main`, the pin drives the publication as well as the tests, and
`gradle.properties` names our own copy rather than a zenoh-flat-jni release.
The mechanics — the qualifier, the commit stamp that decides whether the copy
needs rebuilding, what the pairing does and does not guarantee — are in
[PUBLISHING.md](PUBLISHING.md#the-snapshot-publication).

Either way a publication must avoid the composite build: the artifact would be
built from source on the builder's disk while the POM still claimed a resolved
version, so `build.gradle.kts` fails any `publish*` task while an included build
is present. See
[PUBLISHING.md](PUBLISHING.md#building-against-zenoh-flat-jni-source).
