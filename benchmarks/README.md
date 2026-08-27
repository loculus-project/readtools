# readtools validation benchmarks

The rig used to profile readtools' FASTQ validation path and to verify that the
hot-loop changes in this branch are behaviour-preserving. Results and analysis are in
[RESULTS.md](RESULTS.md).

Nothing here is wired into the Gradle build — `benchmarks/` is outside the configured
source sets, so it is neither compiled by `./gradlew build` nor scanned by spotless.
The harnesses are compiled on demand by the scripts.

## Why this exists

Loculus invokes readtools once per submitted entry, as a fresh process:

```
java -jar readtools.jar <mate1> <mate2> --format FASTQ
```

That step was one of the larger per-entry costs in its raw-reads pipeline, and it was
assumed to be dominated by JVM startup. It isn't — see RESULTS.md. Answering that
required separating four things that a plain `time java -jar ...` conflates:

1. JVM boot,
2. classloading and JIT warmup,
3. steady-state validation work,
4. gzip inflate.

The harnesses exist to pull those apart.

## Setup

**Build the jar to test.** readtools needs one dependency that is not on Maven Central:

```bash
git clone https://github.com/enasequence/webin-cli-validator.git
cd webin-cli-validator
APP_VERSION=2.15.1 ./gradlew publishToMavenLocal -Pgitlab_private_token=x
```

Then build readtools itself **with JDK 17** (the bundled Gradle 7.x cannot run on 21+):

```bash
JAVA_HOME=/path/to/jdk17 ./gradlew shadowJar   # -> build/libs/readtools-*-all.jar
```

> If the build fails resolving `webin-cli-validator:2.+`, pin it to `2.15.1` in
> `build.gradle`. The floating range is resolved against `maven.imagej.net`, which
> currently returns 503. That pin is a local build workaround and is deliberately not
> part of this branch.

**Get a reference jar** to compare against — the released artifact is the honest
baseline, since it is what actually runs in production:

```bash
curl -L -o readtools-reference.jar \
  https://github.com/loculus-project/readtools/releases/download/v1.0.0/readtools-2.15.1-all.jar
```

**Generate inputs** from any real paired library (a few hundred MB of source is plenty):

```bash
benchmarks/scripts/gen-testdata.sh SRRxxxxxxx_1.fastq.gz SRRxxxxxxx_2.fastq.gz /tmp/rtdata
benchmarks/scripts/gen-edgecases.sh /tmp/rtedge
```

## Running

```bash
# correctness first - byte-identical stdout+stderr AND exit status
benchmarks/scripts/check-equivalence.sh readtools-reference.jar build/libs/readtools-*-all.jar \
    /tmp/rtdata /tmp/rtedge

# then speed
benchmarks/scripts/run-benchmark.sh readtools-reference.jar build/libs/readtools-*-all.jar \
    /tmp/rtdata 4 0
```

## The harnesses

Each calls `ValidatorWrapper` directly, so it measures the validation call itself
rather than the CLI wrapper.

| harness | question it answers |
|---|---|
| `WarmLoop` | How much of a cold run is boot vs classload+JIT vs work? Revalidates one input N times and prints JVM uptime at `main` plus each iteration. |
| `WarmVaried` | Does the warm-up win survive *different* inputs, or is it just page cache? Rotates through distinct pairs. |
| `WarmCpu` | The A/B workhorse. Same as `WarmVaried` but reports per-iteration **CPU** time, and discards the first 6 iterations as warmup. |
| `WarmConcurrent` | Can one warm JVM serve concurrent validations, and are the results still correct? N threads, distinct inputs, prints per-validation cost and each result. |

## Methodology notes

These are the things that went wrong first and are worth not repeating.

- **Do not benchmark this with wall clock on a shared machine.** During development,
  two runs of the *same* jar differed by 2.3x because other JVMs were running. Use
  `WarmCpu`'s CPU-time numbers, and pin with `taskset`.
- **Discard the first iterations.** The cold iteration is ~2x the steady state; that
  gap *is* the JIT warmup result, but it will wreck an average.
- **Rotate distinct inputs when measuring warm-up**, otherwise page cache and branch
  prediction flatter the result. (In practice rotating made the measured win *larger*,
  not smaller — but that has to be shown, not assumed.)
- **Compare exit status as well as output.** Half of what this code does is reject
  files; a candidate that silently stops rejecting would otherwise look fine.
- **Profile with JFR**, not perf/async-profiler, if you are in a container without the
  required capabilities:
  `-XX:StartFlightRecording=settings=profile,filename=x.jfr,dumponexit=true`, then
  `jfr print --stack-depth 40 --events jdk.ExecutionSample x.jfr`. The default stack
  depth of 5 leaves ~45% of samples unattributable to a readtools frame.
- **JFR under-attributes native work.** `java.util.zip.Inflater` barely appears in
  execution samples, so the gzip cost has to be measured by differencing `.gz` against
  plain input rather than read off the profile.
