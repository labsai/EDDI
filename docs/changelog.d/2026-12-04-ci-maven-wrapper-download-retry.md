## CI: cache the Maven wrapper distribution and retry its download (2026-12-04)

**Repo / branch:** EDDI, `ci/maven-wrapper-download-retry`

**What changed:** on 2026-12-04, `Build & Test`, `Integration Tests` and `CodeQL Analysis` failed before compiling anything, with `wget: Failed to fetch https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.10.1/apache-maven-3.10.1-bin.zip`. That happened on `main` (run 47411231432) and in merge-queue runs (47386811784, 47387708341), and each queue failure removed a PR from the queue. The download comes from `mvnw`, which fetches the pinned Maven distribution with a single quiet `wget` and no retry. The `~/.m2/repository` cache does not help, because the wrapper installs the distribution under `~/.m2/wrapper/dists`.

Every job that runs the wrapper now runs two steps between setting up the JDK and its first Maven call:

- **Cache the Maven wrapper distribution**: `actions/cache`, at the commit the workflows already pin, over `~/.m2/wrapper/dists`, keyed on the hash of `.mvn/wrapper/maven-wrapper.properties`. Changing the Maven version or its checksum changes the key.
- **Install the Maven wrapper distribution**: runs the new [`.mvn/wrapper/ci-install-distribution.sh`](../../.mvn/wrapper/ci-install-distribution.sh). It calls `mvnw --version` up to five times, waiting 15, 30, 60 and 120 seconds between attempts, with a 300-second timeout on each. When the cache restored the distribution, the first attempt succeeds without a download.

The jobs are the seven in `ci.yml` (Maven Cache, Build & Test, Integration Tests, Coverage Gate, CodeQL Analysis, SBOM, Build Image), the weekly `codeql.yml`, both jobs of `cluster-e2e-nightly.yml`, and `loadtest-db-ops.yml`. In Maven Cache the steps run only on a cache miss, like the rest of that job. In `codeql.yml` they run only for the Java matrix leg.

**Design decisions:**

- The script retries the wrapper itself instead of downloading the archive separately. The wrapper computes the install directory from a hash of the URL, checks the archive against `distributionSha256Sum` and moves it into place. A separate `curl` download would have to reproduce all three and could drift from them on a wrapper upgrade. The supply-chain check therefore stays exactly where it was.
- The script runs the wrapper with `MVNW_VERBOSE=true`. This makes `wget` print the actual error (HTTP status, DNS, reset) that the quiet default hides behind "Failed to fetch". The failed runs did not show why the request failed, so the next failure will.
- The distribution has its own small cache (`maven-wrapper-v1-…`) instead of being added to the `maven-v1-…` repository cache. A cache's path list is part of its identity, so adding a path would have invalidated the repository cache everywhere and required every restore and save step to change together. The distribution is the same whichever job installs it, so the single-writer rule that the repository cache follows is not needed here.
- The script lives under `.mvn/`, which the `code` and `backend` change filters and the auto-approve protected paths already cover. It is called with `bash`, so its file mode does not matter.

**Verification:** run locally in Git Bash with `MAVEN_USER_HOME` pointed at an empty directory, the script installed Maven 3.10.1, and a second run downloaded nothing. With `MVNW_REPOURL=http://127.0.0.1:9`, it retried three times and exited 1 with an `::error::` annotation. PyYAML parses all four workflows, and in every job that calls the wrapper, the install step comes after `setup-java` and before the first `./mvnw`. This PR's own CI run is the real test.
