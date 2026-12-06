## CI: cache the Maven wrapper distribution and retry its download (2026-12-04)

**Repo / branch:** EDDI, `ci/maven-wrapper-download-retry`

**What changed:** on 2026-12-04, `Build & Test`, `Integration Tests` and `CodeQL Analysis` failed before compiling anything, with `wget: Failed to fetch https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.10.1/apache-maven-3.10.1-bin.zip`. That happened on `main` (run 47411231432) and in merge-queue runs (47386811784, 47387708341), and each queue failure removed a PR from the queue. The download comes from `mvnw`, which fetches the pinned Maven distribution with a single quiet `wget` and no retry. The `~/.m2/repository` cache does not help, because the wrapper installs the distribution under `~/.m2/wrapper/dists`.

Every job that runs the wrapper now runs three steps between setting up the JDK and its first Maven call:

- **Restore the Maven wrapper distribution**: `actions/cache/restore`, at the commit the workflows already pin, of `~/.m2/wrapper/ci-zip`, keyed `maven-wrapper-zip-v1-…` on the hash of `.mvn/wrapper/maven-wrapper.properties`. Only the downloaded zip is cached, never the extracted Maven.
- **Install the Maven wrapper distribution**: runs the new [`.mvn/wrapper/ci-install-distribution.sh`](../../.mvn/wrapper/ci-install-distribution.sh). It checks the zip's SHA-256 against `distributionSha256Sum` from the checked-out properties file and fails the job if that property is missing. A cached zip that does not match is deleted and downloaded again. A download is retried up to five times with `curl`, waiting 15, 30, 60 and 120 seconds between attempts, with a 300-second limit on each; a download that does not match the checksum fails the job at once. The script then deletes whatever is in the Maven home that `mvnw` will use (`~/.m2/wrapper/dists/<name>/<hash>`), unpacks the verified zip there, and runs `mvnw --version`, requiring `mvnw` to report that it found that directory. If Maven does not start, the directory is removed and the job fails.
- **Save the Maven wrapper distribution**: `actions/cache/save`, only on a miss, straight after the install step, so the cache receives a zip the script has just verified and nothing a later build step (`npm ci` in Build Image, for one) could have changed.

The jobs are the seven in `ci.yml` (Maven Cache, Build & Test, Integration Tests, Coverage Gate, CodeQL Analysis, SBOM, Build Image), the weekly `codeql.yml`, both jobs of `cluster-e2e-nightly.yml`, and `loadtest-db-ops.yml`. In Maven Cache the steps run only on a cache miss, like the rest of that job. In `codeql.yml` they run only for the Java matrix leg.

**Design decisions:**

- **The zip is cached, not the extracted directory.** `mvnw` runs an existing Maven home straight away and checks `distributionSha256Sum` only when it downloads, and it deletes the zip after unpacking, so a cached `~/.m2/wrapper/dists` would have run unverified. The first version of this PR cached exactly that; the merge-gate review and CodeRabbit caught it (a tampered or broken restored directory would have been executed, or retried forever without repair). A checksum of the extracted tree stored in the cache would be as easy to tamper with as the tree, so the script verifies the one artifact `distributionSha256Sum` describes, on every run, and never keeps the extracted directory.
- **What is verified, exactly:** the zip that Maven is unpacked from, against the checksum in the checked-out `.mvn/wrapper/maven-wrapper.properties`, in every job, before unpacking. The Maven home is rebuilt from it in every job. Nothing read from the cache is trusted.
- **The script computes the install path that `mvnw` uses**, with `mvnw`'s own `hash_string` function read from `mvnw`, and the same `MVNW_REPOURL` rewrite. If a wrapper upgrade changes the layout, `mvnw` would not report the directory as found and the job fails with a message saying so, rather than quietly downloading a second, unretried copy.
- **The script logs the real failure.** `curl --show-error` prints the HTTP status, DNS or connection error, which the wrapper's quiet `wget` hid behind "Failed to fetch".
- **The distribution has its own small cache** (`maven-wrapper-zip-v1-…`) instead of being added to the `maven-v1-…` repository cache. A cache's path list is part of its identity, so adding a path would have invalidated the repository cache everywhere and required every restore and save step to change together. Any job may save it on a miss because what it saves was verified the moment before; the key is immutable once written, and a bad entry could only cost a fresh download, since every run checks it.
- The script lives under `.mvn/`, which the `code` and `backend` change filters and the auto-approve protected paths already cover. It is called with `bash`, so its file mode does not matter.

**Verification:** run locally in Git Bash with `MAVEN_USER_HOME` pointed at a scratch directory and the script in a scratch copy of `mvnw` and `.mvn/`:

- empty home: downloaded the zip, verified it, installed Maven 3.10.1, and `mvnw` reported the directory as found. A second run used the cached zip and downloaded nothing.
- a planted Maven home whose `bin/mvn` prints a marker: replaced, and the marker never printed. With the delete line disabled, the marker printed, so the check does what it claims.
- a planted Maven home whose `bin/mvn` exits 1 (the "unusable restored directory" case): replaced, and the job passed.
- a corrupted cached zip: warned, deleted, downloaded again, and the new zip matches the checksum.
- a wrong `distributionSha256Sum`: the download was rejected and the job exited 1 without retrying, leaving no zip and no Maven home. A missing `distributionSha256Sum` exits 1 before downloading.
- `MVNW_REPOURL=http://127.0.0.1:9`: three attempts, then exit 1 with an `::error::` annotation.
- Maven that cannot start (`JAVA_HOME` pointing nowhere): the Maven home was removed and the job exited 1. The next run rebuilt it and passed.
- the removal of the existing Maven home failing (a `rm` stub that refuses that path): the job exits 1 with an `::error::` instead of unpacking into the surviving directory. The script does not use `errexit`, so the removal now has an explicit `|| fail` and a check that the directory is gone.

PyYAML parses all four workflows, step ids are unique per job, and in every job that calls the wrapper the restore, install and save steps come after `setup-java` and before the first `./mvnw`. This PR's own CI run is the real test.
