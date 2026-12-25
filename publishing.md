# Publishing

This checkout publishes its five modules to Maven Central under `hr.hrg`:

| module                        | coordinate                           | what it is                                                                  |
| ----------------------------- | ------------------------------------ | --------------------------------------------------------------------------- |
| `maven-get-deps-api`          | `hr.hrg:maven-get-deps-api`          | the API, incl. the `ClasspathLock`                                          |
| `maven-get-deps-maven`        | `hr.hrg:maven-get-deps-maven`        | the Maven-resolver implementation                                           |
| `maven-get-deps-mimic`        | `hr.hrg:maven-get-deps-mimic`        | the offline mimic implementation                                            |
| `maven-get-deps-cli`          | `hr.hrg:maven-get-deps-cli`          | the CLI; Central gets the thin jar — the shaded runnable jar is a local build, deliberately unpublished |
| `maven-get-deps-maven-plugin` | `hr.hrg:get-deps-maven-plugin`       | the Maven plugin — goal `get-deps`: coordinates, classpath, classpath locks |

**1.0.6 is the latest version on Central** (published 2026-12-25: classpath-lock generation, wyhash 1.2.0,
release 22). The Git tags `v1.1.x` are **not** Maven releases — the Central line is `1.0.x`. The source of truth
for what is published is
`https://repo1.maven.org/maven2/hr/hrg/maven-get-deps-api/maven-metadata.xml`, not the tag list. The next release
bumps to `1.0.7` — it carries the `get-deps` goal's classpath-lock parameters (`lockFile`, `lockSiblings`,
`lockRoot`), which the published 1.0.6 does not have.

The general pattern this follows (the same one `D:\wrk\core\wyhash` uses) is documented in
`D:\wrk\core\maven-publishing.md`.

## Before the next release

1. **JDK 22 or newer.** The reactor compiles at release 22, because `hr.hrg:wyhash:1.2.0` (from its own checkout
   `D:\wrk\core\wyhash`) is compiled at 22 and its `Wyhash64` API names `java.lang.foreign.MemorySegment`.
   This machine has JDK 25 at `C:\Program Files\Java\jdk-25`; the `java` on `PATH` may be an older JDK (here: 1.8).
2. **A Maven 3.9.x.** `mvn` on `PATH` is `mvnd` 1.0.0-m4 (works, with a noisy `Environment mismatch` WARN);
   the regular installation is `D:\programs\mvn\bin\mvn.cmd`.
3. **The Central token** in `~/.m2/settings.xml`, under a server with id **`central`**. The publisher is configured
   with `publishingServerId=central`.
4. **A GPG key and `MAVEN_GPG_PASSPHRASE`.** Signing is always on under `-Ppublish` (this repo has one pom and the
   profile is the only release path — there is no wyhash-style `gpg.skip` guard, deliberately). The profile passes
   `--pinentry-mode loopback`, so the plugin reads the environment passphrase instead of opening a prompt a batch
   build cannot answer. **This route needs `maven-gpg-plugin` 3.2.0 or newer** — the profile pins **3.2.7**, the
   same version as wyhash. On 3.1.0 the environment variable is never read (the `passphraseEnvName` parameter,
   default `MAVEN_GPG_PASSPHRASE`, arrived in 3.2.0) and signing falls back to asking the agent, which fails in a
   batch build.
5. **Run the test suite first** (`mvn test`); the release command itself skips tests.
6. **Bump the version** with `versions:set` — quote the `-D` arguments in PowerShell, or it splits them
   (`-DnewVersion=1.0.6` unquoted produced `Unknown lifecycle phase ".0.6"`):

   ```text
   mvn org.codehaus.mojo:versions-maven-plugin:2.16.2:set '-DnewVersion=1.0.7' '-DgenerateBackupPoms=false'
   ```

   Then tag the released commit — the tag and the Maven version are separate carriers; keep them in step.

## The release command

```text
$env:MAVEN_GPG_PASSPHRASE = '<your passphrase>'
mvn -Ppublish -DskipTests deploy
```

`-Ppublish` adds `maven-source-plugin` 3.3.0, `maven-javadoc-plugin` 3.6.3, `maven-gpg-plugin` 3.2.7 (signing at
`verify` and at `deploy`) and the `central-publishing-maven-plugin` 0.7.0. The publisher runs via
`<extensions>true</extensions>` — it replaces the deploy plugin's upload path, which is why this pom needs **no
`distributionManagement`** — uses the `central` server for credentials, and publishes automatically
(`autoPublish=true`, `waitUntil=published`).

Two coordinate traps. The cli module on Central is the **thin** jar: the standalone shaded jar (classifier
`cli`) comes from the `executable` profile, which has no activation and is deliberately not part of the release —
the tool runs as a Maven goal instead, so the shaded jar is a local convenience (`mvn -Pexecutable package`),
never published. And the plugin module's directory is `maven-get-deps-maven-plugin` but its artifactId is
`get-deps-maven-plugin`: the goal runs as `mvn hr.hrg:get-deps-maven-plugin:<version>:get-deps`, not under the
directory name.

## Rehearsals (no upload)

Build everything a release builds — jars, sources, javadoc — without signing or uploading:

```text
mvn -Ppublish package -DskipTests
```

Sign without uploading (the publisher acts at `deploy`, never at `verify`):

```text
$env:MAVEN_GPG_PASSPHRASE = '<your passphrase>'
mvn -Ppublish verify -DskipTests
```

A wrong passphrase fails here with `gpg: signing failed: Bad passphrase` and writes no `.asc` files — the cheapest
way to confirm the environment wiring before the real run. (Verified 2026-12-25 with a placeholder value while the
3.1.0 → 3.2.7 wiring was being confirmed: the `Bad passphrase` error is the environment variable reaching gpg.)

## Common failures

| symptom                                                                  | cause                                                                                     |
| ------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------- |
| `gpg: signing failed: Bad passphrase`                                    | `MAVEN_GPG_PASSPHRASE` is wrong                                                           |
| signing hangs, or `Operation cancelled`                                  | the variable is unset, or the plugin is older than 3.2.0 and never reads it               |
| `401` / `Unauthorized` from the publisher                                | missing or expired token under the `central` server id                                    |
| `deploy` uploaded nothing                                                | `-Ppublish` was missing, or the publisher extension failed to load                        |
| `Non-parseable POM ... in comment after two dashes (--)`                 | a `--` (e.g. a literal `--pinentry-mode`) sits inside an XML comment; XML forbids it      |
| `cannot access java.lang.foreign.MemorySegment`                          | the reactor was compiled below release 22 against wyhash 1.2.0                            |

## After publishing

Check `https://repo1.maven.org/maven2/hr/hrg/maven-get-deps-api/maven-metadata.xml` — `<release>` should name the
new version. Do not republish a version Central already has; bump instead.