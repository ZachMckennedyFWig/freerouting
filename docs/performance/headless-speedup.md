# Headless speed-up: profiling results, Rust/GPU feasibility, and changes

This page records why headless Freerouting runs are slow, what was changed to make them faster, how
the changes were verified, and whether rewriting parts in Rust (or on a GPU) is worth it. The goal
is faster routing for a command-line caller (the KiCad MCP server), which needs no GUI, REST API or
MCP endpoint. Changes the MCP server should make are in
[`docs/integrations/kicad-mcp-server.md`](../integrations/kicad-mcp-server.md).

## Where the time goes

### Across the benchmark corpus (v2.6.0 nightly results)

Phase share of wall time, from `scripts/benchmark/results/benchmarks.json`:

| Tier | Boards | Optimizer | Autorouter | Fanout | Other (start-up, I/O, statistics) |
|---|---:|---:|---:|---:|---:|
| A (simple 2-layer) | 452 | 67% | 8% | 3% | 22% |
| B (routine 2–4 layer) | 527 | 51% | 7% | 1% | 41% |
| C (complex) | 141 | 51% | 5% | 1% | 43% |

### On a real board from the KiCad MCP server

`BC_Player/route/top.dsn` has 4 layers, 357 components and 1,071 SMD pins. It was profiled with
JFR (`scripts/perf/jfr_inclusive.py`) over fanout and three autoroute passes:

| Inclusive CPU | Code |
|---:|---|
| 83% | `MazeSearchEngine.findConnection`: the maze search, one connection at a time |
| 37% | `AutorouteEngine.completeExpansionRoom`: building free-space rooms |
| 22% | `ShapeSearchTree` overlap queries (`MinAreaTree.collectOverlapsUnlocked`: 16% self) |
| 10% | `HoleSpacing` (hole-to-hole checks for every via candidate) |
| 9% | fanout |
| 2% | board statistics / hashing |

The optimizer is the same engine: 87% of optimizer CPU is
`BatchAutorouter.autoroutePassesForOptimizingItem` (re-routing one item at a time). The engine
allocates about 0.5 GB/s (`IntOctagon`, `IntPoint`, `Line`, `FloatPoint`...), and GC pauses are
negligible. The time is spent in pointer-chasing over the board's object graph.

### Fixed cost of every CLI run

Before this change, a headless run on a small board took about 6.3 s of process wall time for 3 s
of routing. The difference was:

* `Thread.sleep(1000)` in `AnalyticsBootstrap`. `Freerouting.main` always passed
  `synchronousDelay=true`, although the Javadoc says the delay is skipped in CLI mode.
* A synthetic CPU benchmark (`RuntimeEnvironment.measureCpuScore`, ~0.3 s) run at every start, only
  for logs and telemetry.
* The version check: creating an HTTPS client on the main thread, then a GitHub API call.
* At exit, the analytics job summary recomputes the board statistics (a full-board clearance check)
  and then waits up to 1.5 s for delivery.
* JVM start-up and class loading of the 66 MB JAR.

## Is a Rust (or GPU) rewrite the best use of effort?

**Not as a partial port, and not on a GPU.** The reasons are measurable:

1. **No isolated kernel is big enough.** The hottest method takes 16% of CPU, and it is a tree walk
   over Java objects that the rest of the engine mutates thousands of times per second. Moving it to
   native code means mirroring the search tree in native memory and syncing every insert and
   delete. Each query does only microseconds of work, so the JNI/FFM call and marshalling of shapes
   would cost as much as the query saves. The largest self-contained kernel
   (`FastPlaneConnectivityGrid`, plane fracture analysis) is about 5–15% on plane-heavy boards. Even
   an infinitely fast replacement would save at most that.
2. **The engine is one tightly coupled unit.** Maze search, expansion rooms, doors, drills, the
   shape search tree, exact integer/rational geometry, push-and-shove insertion, the trace tightener
   and the optimizer all work on the same mutable `RoutingBoard`. That is roughly 70k lines
   (`autoroute` + `board` + `geometry`). A Rust speed-up therefore means porting the whole engine and
   then re-establishing result parity, which this project has spent years tuning (see the parity
   rules in `AGENTS.md`).
3. **The algorithm has no data parallelism for a GPU.** Each connection is a best-first search with
   a priority queue over irregular free-space rooms, which are built on demand from the current
   board. The next connection depends on the copper the previous one inserted. GPU routers exist,
   but they are grid-based Lee/PathFinder designs: a different router with different quality, not a
   port of this one.

**What a Rust rewrite would take.** A standalone Rust router that reads DSN and writes SES would fit
the MCP server's use (it needs only the CLI). Expected gains come from a data-oriented design:
arena-allocated geometry instead of 0.5 GB/s of short-lived objects, a structure-of-arrays spatial
index, and `rayon` for the optimizer's independent candidates. A 2–3× single-thread gain plus
parallel optimizer scaling is plausible. The cost is a multi-month port of the ~70k-line engine, plus
a parity harness comparing SES output and DRC on the benchmark corpus. Without the existing tuning,
quality on hard boards would regress at first. The measured ceiling of the cheaper options below
should be used up before starting that project.

**What gives the most speed per hour of work, in order:**

1. Use v2.6 instead of v2.5 (3–4× per pass on the real board, with better completion).
2. Do not run redundant parallel copies of a deterministic computation (the MCP server's best-of-N).
   Spend those cores on the optimizer, which is deterministic at any thread count.
3. Remove the fixed start-up and exit cost (about 2 s per run).
4. Optimize the engine's hot loops in place, keeping output byte-identical (−13% per autoroute pass so far).

## Changes in this build

There are two groups of changes. The first group keeps the routing result **byte-identical**: the
same `.ses` file (SHA-256) as the unchanged build, on every benchmark board, at every thread count
tested. The second group changes results on purpose (see
[Optimizer: every improvement of a pass](#optimizer-every-improvement-of-a-pass)).

| Change | Where | Effect |
|---|---|---|
| No 1 s analytics start-up sleep and no version check in headless batch runs (`-de` given, GUI off) | `Freerouting.java` | −1.0 s per run |
| CPU score measured lazily in headless batch runs | `GlobalSettingsBootstrap` | −0.3 s per run |
| Analytics job summary (statistics + 1.5 s flush) only when analytics are enabled | `CliRunner`, `FRAnalytics.isEnabled()` | −0.1–1.5 s per run |
| Direct-dispatch octagon/box intersection for tree walks; octagon bounds inlined into tree nodes | `ShapeTree`, `MinAreaTree`, `ShapeSearchTree45Degree` | autoroute pass −13% with the two rows below (−9% before the bounds were inlined) |
| Same-layer / ignored-object test before the obstacle test in room completion | `ShapeSearchTree45Degree.completeShapeUnlocked` | (in the −13%) |
| Incomplete expansion rooms in an insertion-ordered set (O(1) removal, same order) | `AutorouteEngine` | (in the −13%) |
| Fanout: unconnected-set walk for a TRACE-only value done only when TRACE is on | `BatchFanout` | fanout −3% |
| Optimizer: baseline board serialized once per pass, each candidate only deserializes it | `RoutingBoard.prepareCopies/copyOf`, `BatchOptimizer` | removes a lock all optimizer workers queued on |

Rejected after measurement:

* Retaining the autoroute database between connections (`-Dfreerouting.benchmark.retain_autoroute_database=true`):
  pass 1 is 1.5× faster on `top.dsn`, but leaves 173 instead of 130 connections unrouted.
* Replacing the maze `TreeSet` with a heap, and caching `Padstacks.getMaxDrillRadius()`: neither
  can be shown to be result-identical (duplicate handling; mutable drill radii) for gains of 1–3%.

## Results

All runs were on the reference machine (Ryzen 7 3700X, 8 cores / 16 threads, JDK 26). Another
Freerouting job was running at the same time, so the absolute times carry some noise.

### Code changes only (`scripts/perf/bench.py`, 14 boards, 4 workers, router and optimizer on 1 thread)

| Board | Base (s) | This build (s) | Speed-up | `.ses` |
|---|---:|---:|---:|---|
| DAC2020_bm01 | 328.3 | 309.1 | 1.06× | identical |
| rgb-led-v2 | 13.6 | 10.7 | 1.27× | identical |
| SmartLaserMiniShield | 13.7 | 10.7 | 1.28× | identical |
| RASPmini | 17.0 | 19.8 | 0.86× (noise) | identical |
| bldc-gimbal | 35.0 | 31.9 | 1.10× | identical |
| two-shift-registers | 16.7 | 12.0 | 1.39× | identical |
| linklayer_contact | 32.2 | 27.2 | 1.18× | identical |
| stm32-lpc | 61.6 | 61.2 | 1.01× | identical |
| 1-Wire_Wing | 18.8 | 16.0 | 1.17× | identical |
| I2C_Servo | 20.4 | 15.7 | 1.31× | identical |
| AmpOne | 54.7 | 49.7 | 1.10× | identical |
| arduino-led-driver | 114.8 | 103.3 | 1.11× | identical |
| guitar_fret | 72.7 | 66.3 | 1.10× | identical |
| Curryboard | 129.2 | 119.6 | 1.08× | identical |
| **Total** | **928.6** | **853.1** | **1.09× (geo-mean 1.14×)** | **14/14 identical, 0 unrouted, 0 DRC** |

### Large real board (`top.dsn`, fanout + 1 autoroute pass, paired runs with `scripts/perf/ab.sh`)

| | Fanout | Autoroute pass 1 | `.ses` |
|---|---:|---:|---|
| v2.5.0 (what the MCP server used) | 83.5 s | 245 s | (different router) |
| v2.6 unchanged | 23.4 s | 72.4 s | `49f944b8…` |
| This build | 22.3 s | 62.8 s (−13%) | `49f944b8…` (identical) |

### Settings and JVM options on top of the code changes

| Measure | Before | After | `.ses` |
|---|---:|---:|---|
| Small board (SmartLaserMiniShield), process wall time, start-up fixes | 6.3 s | 4.1 s | identical |
| Same, plus AOT cache (`-XX:AOTCache`) | 4.1 s | 3.4 s | identical |
| bldc-gimbal optimizer stage, 1 → 8 optimizer threads | 13.4 s | 5.1 s | identical |
| `top.dsn` pass, `-XX:+UseParallelGC -XX:+UseCompactObjectHeaders` | 75.9 s | 72.4 s | identical |
| `top.dsn` fanout, 1 vs 4 concurrent Freerouting processes | 20 s | 31 s | identical |

The last row shows why the MCP server's parallel best-of-N attempts, which here are identical
deterministic runs, slow every attempt down.

## Optimizer: every improvement of a pass

The optimizer evaluates every candidate item of a pass in parallel, each on its own copy of the
board, and applied only the single best one. On the benchmark boards a pass finds 10–160 improving
candidates, so almost all of that parallel work was discarded, and each further pass re-evaluated
the same items to find one more.

Now a pass applies every improving candidate, best first. Each candidate's evaluation records what
it changed on its copy (a `BoardDiff`: the items removed, the traces and vias inserted). The pass
applies that change to the real board when the items it removes are still unchanged there. It then
keeps it only if the board's via count, length and incomplete connections still improved, and the
new items have no more clearance violations than on the copy; otherwise it undoes it. The best
candidate is re-routed in place if its own change no longer applies, as the single winner always
was. The others are then left out, because a second routing per candidate is what made the first
version of this change slower on large boards.

Because one such pass gets further than several single-winner passes did, the default optimizer
pass count is now `1` (`--router.optimizer.max_passes=N` for more). The pass gives the same result
for any optimizer thread count (identical `.ses` with 1 and 8 threads).

Measured on the 14 boards of `scripts/perf/boards.txt`, 2 jobs at a time with 4 threads each:
previous build with its defaults vs. this build with its defaults.

| Board | Optimizer s (old → new) | Vias (old → new) | Trace mm (old → new) | Total s (old → new) |
|---|---|---|---|---|
| DAC2020_bm01 | 62.0 → 67.7 | 138 → 126 | 4731 → 4676 | 174.9 → 185.5 |
| rgb-led-v2 | 1.2 → 1.0 | 3 → 3 | 791 → 791 | 5.8 → 5.6 |
| SmartLaserMiniShield | 0.6 → 0.5 | 9 → 8 | 930 → 931 | 5.2 → 5.3 |
| RASPmini | 2.7 → 1.2 | 3 → 4 | 1034 → 1017 | 6.9 → 5.8 |
| bldc-gimbal | 5.8 → 2.0 | 29 → 23 | 724 → 711 | 10.9 → 7.3 |
| two-shift-registers | 1.6 → 1.1 | 1 → 2 | 657 → 653 | 5.3 → 5.0 |
| linklayer_contact | 6.3 → 1.8 | 18 → 19 | 728 → 732 | 10.6 → 6.9 |
| stm32-lpc | 10.4 → 6.6 | 52 → 43 | 530 → 515 | 19.7 → 16.4 |
| 1-Wire_Wing | 2.8 → 1.5 | 17 → 18 | 390 → 376 | 9.0 → 7.4 |
| I2C_Servo | 2.8 → 3.1 | 38 → 28 | 900 → 894 | 8.8 → 9.1 |
| AmpOne | 7.4 → 8.8 | 54 → 39 | 2059 → 2039 | 24.4 → 26.8 |
| arduino-led-driver | 19.9 → 22.0 | 118 → 107 | 1904 → 1852 | 53.5 → 57.1 |
| guitar_fret | 17.3 → 3.6 | 56 → 51 | 783 → 781 | 34.5 → 23.8 |
| Curryboard | 19.6 → 20.7 | 124 → 119 | 1929 → 1921 | 70.5 → 72.2 |

All 14 boards stay at 0 unrouted connections and 0 clearance violations. Over the set: 11% fewer
vias, total time unchanged (1.01×, geometric mean 1.12× faster). The optimizer stage is 2–5×
faster on most small and medium boards. On the large boards it takes about as long as before, for
a better result.

## Tried and not kept

**Speculative parallel autorouting** (on the local branch `experiment/speculative-routing`). Worker
threads route the next connections of a pass on private copies of the board, recording each
route's changes. The main thread applies a route when it still fits the real board: the items it
removes are unchanged, the connection starts from the same connected set, there are no new
clearance violations, and the route still connects. Conflicting connections are re-queued; the
rest are routed normally. The scheme is deterministic and safe, and quality was equal or slightly
better. But on real boards 40–60% of routes conflict with the routes accepted before them, and
the slowest connections dominate each pass (the 10 slowest are 52–69% of a pass on `top.dsn`), so
every round waits on them. Measured with 8 threads: `top.dsn` pass 1 took 77–99 s vs 58 s
sequential, Curryboard 53 s vs 47.5 s, arduino-led-driver 50 s vs 28 s.

**Skipping searches that cannot end differently.** A connection whose search failed without
changing the board is not searched again while nothing changed in the area it explored. On
`top.dsn` most failures are insert failures that leave partial copper and rip neighbours, so this
applied to only 4–13 connections per pass: no measurable gain.

**Where the time on a large board goes.** On `top.dsn` the maze search is 97% of autoroute time.
The slowest connections are pins that are boxed in: the search explores most of the board before
ripping a neighbour becomes the cheaper option. Later passes retry the same 15–20 hard connections,
each ripping a neighbour that then needs re-routing. Fewer passes (`--router.autorouter.max_passes`)
is the remaining lever, at some cost in completion.

## Reproducing

```bash
# build
./gradlew executableJar
# whole board set, baseline vs candidate, same settings and worker count
python scripts/perf/bench.py run --jar base.jar --label base --out logs/perf/base.json --workers 4 -- --router.max_threads=1 --router.optimizer.max_threads=1
python scripts/perf/bench.py run --jar build/libs/freerouting-current-executable.jar --label cand --out logs/perf/cand.json --workers 4 -- --router.max_threads=1 --router.optimizer.max_threads=1
python scripts/perf/bench.py compare logs/perf/base.json logs/perf/cand.json
# one board, both JARs started together (same machine load)
bash scripts/perf/ab.sh base.jar cand.jar board.dsn logs/perf/ab --router.autorouter.max_passes=1 --router.optimizer.enabled=false
# where the CPU goes
java -XX:StartFlightRecording=filename=run.jfr,settings=profile -jar ...
python scripts/perf/jfr_inclusive.py run.jfr --top 60
```

The board set is `scripts/perf/boards.txt`: 2–4 layer PCBench boards that v2.6.0 routes cleanly,
spread over the tier A–C wall-time distribution.
