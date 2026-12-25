# Releasing

Versions are published from tags: `git tag v0.1.0 && git push origin v0.1.0`.

- **Maven Central**: the [Release workflow](.github/workflows/release.yml) sets the version from the
  tag, runs the tests, signs every artifact and publishes `io.github.rustlanglatam:*`. The examples
  module is not published.
- **JitPack**: nothing to run. The first request for a tag builds it from [`jitpack.yml`](jitpack.yml).

## One-time setup for Maven Central

1. Sign in to <https://central.sonatype.com> **with the RustLangLatam GitHub account**. The
   namespace `io.github.rustlanglatam` is then verified automatically (check it under *Namespaces*).
2. *Account → Generate User Token*. Save the username and password it shows.
3. Create a signing key and publish its public part (Central checks signatures against key servers):

   ```bash
   gpg --quick-gen-key "RustLangLatam <rust.lang.latam@gmail.com>" rsa4096 sign 3y
   gpg --list-secret-keys --keyid-format long          # the id after "rsa4096/"
   gpg --keyserver keyserver.ubuntu.com --send-keys <KEY_ID>
   gpg --armor --export-secret-keys <KEY_ID>            # paste into MAVEN_GPG_PRIVATE_KEY
   ```

4. In the repository, *Settings → Secrets and variables → Actions*, add:

   | Secret | Value |
   |--------|-------|
   | `CENTRAL_TOKEN_USERNAME` | token username from step 2 |
   | `CENTRAL_TOKEN_PASSWORD` | token password from step 2 |
   | `MAVEN_GPG_PRIVATE_KEY` | armored private key from step 3 |
   | `MAVEN_GPG_PASSPHRASE` | its passphrase |

A version published on Central cannot be deleted or replaced: a broken release is fixed with a new
version.

## Checking a release locally

The bundle Central would receive can be built without publishing anything:

```bash
mvn versions:set -DnewVersion=0.1.0 -DgenerateBackupPoms=false
mvn -Prelease -DskipTests -Dgpg.skip deploy   # fails at upload without credentials;
unzip -l target/central-publishing/central-bundle.zip   # the bundle is already there
mvn versions:revert   # or restore the pom.xml files
```
