# BrewShot — Release Notes ☕📸

## Unreleased

- **A safety limit with a typing error no longer goes back to the default in silence** (plan
  d6c4b15c). `-Dbrewshot.maxImageDimension=8l92`, zero or a negative number was read as if nothing
  had been set. Every `brewshot.*` limit now has to be a positive whole number
  (`brewshot.maxInboxMessages` up to 2147483646, as before); capture, GIF
  recording, `diff` and `verify` refuse anything else by its name with exit code 2, before Chrome is
  looked for.
  A program that uses BrewShot as a library gets an `IllegalArgumentException` from the launch, or
  from the GIF writer for its three limits.
  Two inputs on one command line are refused as well: before, the last one won without a word. A switch
  that takes no value counts here too: `--reduced-motion=true page.html` was read as two inputs and
  happened to work; write `--reduced-motion page.html`. The same goes for `--artifact-sha256 false
  page.html`; write `--artifact-sha256=false page.html`. And
  `--clip-padding` needs `--clip-selector` or `--clip-js`; without one it was ignored.

- **CLI dimensions and masks.** BrewShot now rejects extra separators in
  `--size 640x480x` and `diff --mask 0,0,8,9,` with exit code 2 before
  capturing a page or reading the images.

- **Producer-receipt follow-ups** (plan 8822ec44). Capture now accepts attached
  `--artifact-sha256=true` and `=false`; a bare flag still enables, repeated flags
  use the last value, and invalid attached values refuse before browser work.
  Disabling needs no JSON and preserves legacy receipt-free sidecars. A missing
  required receipt refuses publication while retaining the output and prior
  sidecar. The GIF sink's scalar overload shares its bulk counting/hash path;
  direct scalar, failed-write, close and overflow controls cover that boundary.
  SHA-256 remains an opt-in image-derived equality fingerprint, with no anonymity
  or redaction guarantee. A value-taking capture option now consumes a following
  `--artifact-sha256=...` token whole as its value; generic normalization previously
  split off the attached suffix. This change left the other boolean flags and the manifest fields alone.

- **Bounded predicate waits** (plan 2459e652). `waitFor` now spends one monotonic
  outer budget across WebSocket sends, responses and retry pauses, while keeping
  any shorter command timeout. True returned after expiry is a timeout, and a
  near-expiry false requests at most the lesser of 60 ms and the remaining
  budget, with no fresh evaluation after expiry. This bounds the requested pause,
  without a hard return-time guarantee under indefinite thread scheduling.
  Interruption on entry or during a retry pause retains the flag and fails before
  another command without aborting an idle transport; a send pending at expiry
  is still cancelled and the transport aborted. CLI readiness waits inherit this
  behavior before artifact or sidecar publication. Navigation event waits and
  screencast message windows also use monotonic elapsed time.

- **Opt-in producer receipts** (plan 0181881e). `--artifact-sha256` requires an
  explicit `--json PATH` and adds only `outSha256` and `outSha256Provenance`.
  The stable `capture-time-producer` value means:
  BrewShot generated exactly these bytes (sha256 X).
  Consumers must recompute SHA-256 after transport or immediately before use.
  This is a capture-time producer claim, not a signature, trusted-capture,
  current-file-state, immutability, transport, or cross-file atomicity proof.
  Existing `outBytes` uses that same completed snapshot; PNG/JPEG/PDF use the
  producer array and GIF uses the encoded stream through its trailer, without
  re-reading the artifact or making an artifact-sized copy. Flag omission keeps
  both new keys absent and the legacy sidecar bytes unchanged.

- **Session auth from a file, never from argv** (plan 728a0dfd). `--header-file`
  and `--cookie-file` take a PATH, so a bearer token or session cookie is no
  longer visible in `ps` or shell history. The file must be a regular file, not
  a symlink, readable only by its owner (mode 0600 or 0400); anything else is
  refused with the mode named. Values never appear in an error message, a log
  line or the `--json` manifest (which records `<from file>`). `--header` and
  `--cookie` still work for non-secret values. See README "Signed-in captures".

- **Watched GIF jobs from website URLs or local ZIP bundles** (plan a15a0d3b).
  Drop a versioned `*.brewshot.json` URL job or a `*.brewshot.zip` containing
  `job.json`, HTML and relative assets. Typed options delegate to the existing
  Main CLI; PNG/GIF selection, element crop, scale and preparation scripts are
  supported. Existing HTML drops retain their PNG behavior. JSON/ZIP jobs run
  with a whole-job deadline, bounded ZIP extraction and the existing atomic
  no-replacement publication/recovery rules. Local bundles use `file://` with
  its local fetch/XHR limitations. See `docs/watch-jobs.md`. The real worker
  smoke now also requires Python 3 (stdlib only).

- **The pinned Chrome CI job reaps Chrome's helpers like the runtime image does** (plan a7074a87).
  The chrome-test build stage ran the real-Chrome suite with no init, so helpers orphaned during a
  test stayed as zombies, and the two real cleanup tests (CleanupReportingTest, which pin the
  zombie probe off on purpose) saw them as live and failed on main itself. The stage now installs
  the same pinned tini and runs the suite under `tini -s`, as 7ffaf07 did for the runtime image.
  No test assertion changed.

- **Cleanup reporting is quiet on a clean run and typed when it is not** (plan f5f02722).
  Almost every successful capture used to end with "N lease(s) not confirmed reaped ... may
  still be running" on stderr, although no Chrome was left: a launch whose release is
  unproven keeps its profile by decision, so its lease is still registered at JVM exit, and
  the shutdown report counted every registered lease as an unreaped process (and, because the
  SIGKILL flag set at close is sticky, described it as killed and still alive). Each lease is
  now classified by what is observed alive when the report is made. A capture that leaves no
  process alive prints no process warning. One that does gets a stderr line naming the
  pid(s) with a `ps -p` command, **exit 6** in place of 0 (the output is written; a run that
  already failed keeps its own code), and a `cleanup` object in `--json` (`state`,
  `liveProcessObserved`, `livePids`, `liveWithoutPid`, `exitedUnreapedPids`, `profile`,
  `profileRemoved`, `reason`).
  The four states are `released`, `profile-kept`, `profile-not-removed` and
  `process-unconfirmed`; a kept profile is quiet and is never reported as `released`, and a
  profile that should have been removed and was not gets its own line. Library callers read
  the same value from `BrewShot.cleanupOutcome()` after `close()`. Changed for existing
  callers: every `--json` capture manifest now has a `cleanup` key; the shutdown line's
  wording changed and it now appears only when a process is alive (it reads "sent SIGKILL
  and were still alive afterwards", "reached without a SIGKILL being sent to their launched
  tree", and ends with the pids); exited-but-unreaped (zombie) processes are listed
  separately and are not counted as alive (Linux, from `/proc`); the watch worker accepts
  exit 6 as a rendered job, logs one line per such job with the job id and the number of
  processes still alive, and counts them. Not changed: which signals are sent, the waits, the release
  gates and when a profile is deleted. `brewshot verify` does not set exit 6.
- **JVM shutdown asks every live Chrome lease to stop before it waits** (plan 07a0b891).
  Previously, waiting on earlier leases could use up the budget before later
  ones got a stop request. The shutdown hook now tries SIGTERM for every live
  lease in its initial snapshot. Only then does it start the five-second budget
  for process waits and retries. Shutdown as a whole can take longer.
  The signal pass never calls `destroyForcibly()`. The reap pass can use it
  on the tracked process tree if processes are still alive and time remains.
  A process that ignores SIGTERM may survive if the budget runs out before
  the reap pass reaches its lease.
  On budget expiry, the September 7 fix wrote “asked to stop but not confirmed
  reaped ... may still be running” to stderr. For the current warning and when
  it appears, see the cleanup reporting entry above (plan f5f02722).
- **A local `.svg` input now sizes its own viewport; `--size auto` asks for that by
  name** (plan 982dcab9). Shooting an SVG used to mean parsing its `width`/`height` by
  hand for `--size`, or getting a small drawing in the corner of the 1280x900 default.
  With no `--size`, the CLI now reads the root `<svg>` start tag before Chrome starts
  and uses its absolute `width` and `height`, else its `viewBox` size, else one stated
  dimension plus the viewBox aspect ratio; fractions round up. A 1000x780 SVG renders
  to a 1000x780 PNG (times `--dpr`). stderr names the choice and `--json` records it as
  `viewportSource`. When the file states no usable size (no attributes, a font- or
  viewport-relative unit, a percentage other than 100%, a size over the viewport
  ceiling, CSS-only sizing is not read) the default 1280x900 is used and stderr says so
  and why; `--size auto` refuses instead (usage error, exit 2, before Chrome and before
  any artifact), and is refused for a URL, stdin or a non-`.svg` file. **Behaviour
  change:** an `.svg` file shot without `--size` no longer gets a 1280x900 canvas when
  it states a size; pass `--size 1280x900` to keep the old output. An explicit
  `--size WxH`, every page input, the library API and `brewshot verify` manifests are
  unchanged. The reader is a bounded hand-written scanner over the first 1 MiB (no XML
  parser, no entity expansion, no DTD fetch), so the runtime stays zero-dependency and
  the PNG path native-clean. A `width`, `height` or `viewBox` number over 64 characters
  is refused by name before parsing, and the length pattern is linear, so one hostile
  attribute cannot stall the CLI before Chrome starts. Any file value echoed in a
  stderr reason is bounded to 32 characters plus its total length, with control
  characters shown as visible escapes. A root `style` attribute, which is not read, is
  named in the notice.

- **Every launch now gets the exact CSS viewport it asked for** (plan 3f4bc3c7). Chrome's new
  headless mode treats `--window-size` as the outer window, so on Chrome 155 a default
  `launch(640, 360)` (and `--size 640x360` on the CLI) painted a 640x273 page, 87 px short; only
  the `--dpr` path, which already sent `Emulation.setDeviceMetricsOverride`, was exact. The
  override is now sent on every launch (with `deviceScaleFactor: 0` on a default launch, so DPR
  stays with the browser-level force-1 flag as before), and the loaded page's
  `innerWidth x innerHeight` is witnessed after every `open`/`html`: `appliedViewport()` returns
  it, and a mismatch fails before any capture. `--window-size` is still passed. Narrow launches
  were wrong by more than the toolbar band: before the fix a `launch(200, 100)` painted a
  500x13 page (Chrome's minimum outer window); it is exact now too. A page that redefines its
  own `innerWidth`/`innerHeight` is refused the same way, which is the page refusing its
  capture, not a BrewShot defect.
- **A launch now removes OTHER leftover profiles whose Chrome has exited** (plan 3a45f8fe).
  A profile whose release is unproven is still kept, by decision, so on macOS and outside the
  opted-in container every capture used to leave one `brewshot-*` directory behind for good.
  Each launch now looks at its sibling `brewshot-<digits>` directories and deletes one only
  when it is a plain directory owned by the same uid, whose directory was last modified at least an hour ago, and whose
  Chrome `SingletonLock` names this host and a pid that no longer exists, with no visible
  process naming the path in its argv. Anything it cannot answer is kept, and if this
  launch's own lock is unreadable nothing is removed. At most 32 per launch; the lock is
  deleted last, so a partial delete is retried next time. This is cleanup, never a release
  proof: it does not change what any launch reports about its own profile. stderr gets one
  line when something was removed.
- **The watch worker now deletes a capture's temporary Chrome profile when release is
  proven by container cgroup containment.** Under `BREWSHOT_RELEASE_PROOF=container-cgroup`
  (set by the image's `watch` entrypoint) each launch reads `/sys/fs/cgroup/cgroup.procs`
  before Chrome starts, and at teardown polls it in-process until it equals that computed
  baseline, for at most 5 s, with `cgroup.stat` reporting no child cgroup at every read (a
  writable hierarchy could otherwise hide a live process in one). Equality deletes the profile; a survivor, a `docker exec`ed
  process or a timeout keeps it and stderr names the extra pids. Detection is strict: only a
  `/proc/self/cgroup` of exactly `0::/` with the JVM's pid in the membership file qualifies,
  and there is no fallback to process enumeration. The image runs `tini -s` as pid 1 so
  Chrome's exited helpers are reaped; with the JVM as pid 1 the unreaped zombies would still
  read as alive and every profile would be kept (measured), and the worker now prints one
  WARNING at start in that case. Without the opt-in nothing changes: the plain CLI on any host, macOS, and
  any run that does not set `BREWSHOT_RELEASE_PROOF=container-cgroup` stay UNPROVEN and keep
  the profile. (The opt-in, not watch mode, is what enables the proof: a CLI run inside the
  container that sets it is proven the same way.)
- **The CI no-skip guard no longer rides a deprecated Gradle API, and a test proves it
  fires** (plan bbb87517). The `BREWSHOT_REQUIRE_CHROME` / `unitTest` guard was an
  `afterSuite(Closure)` listener, which Gradle 9 deprecates for removal in Gradle 10; once
  removed it would have stopped running without a sound and skips would have gone green
  again. It is now a named `doLast` that reads the test task's JUnit XML and fails closed
  when that evidence is disabled, absent, unparseable, or records zero tests. Setting the
  flag after a skipping run now reruns the suite: the old listener left `:test` UP-TO-DATE
  and green over 56 recorded skips. `SkipGuardFiresTest` drives the real `build.gradle.kts`
  through Gradle TestKit (test scope only; runtime stays zero-dependency). Build and test
  only; no library or CLI behaviour changed.
- **Orphan one-shot wait timeouts now fail loud before side effects.** An explicit
  `--wait-timeout` without `--wait-js` is a usage error instead of a silently
  discarded contract. Both spaced and `--wait-timeout=...` spellings receive the
  same dependency refusal before input resolution, Chrome discovery, or artifact
  creation. Paired waits retain the implicit 10-second default and explicit timeout
  behavior unchanged.
- **Capture-scoped PNG vision-deficiency previews** (plan d19eba9f). Library
  `screenshot(..., VisionDeficiency)` / `screenshotClip(..., VisionDeficiency)` and CLI
  `--vision-deficiency` support `none`, `achromatopsia`, `deuteranopia`, `protanopia`, and
  `tritanopia`. A raw-CDP gate first proved Chrome's transformed pixels survive viewport,
  full-page, and below-fold clip capture. Each preview applies immediately before one PNG and
  clears to `none` in `finally`; JPEG, PDF, GIF, recorder families, best-effort vision modes,
  misspellings, and case variants refuse. Opt-in JSON records `emulated-preview`, the request, and
  CDP command acceptance—never an artifact-level `applied` or accessibility/medical verdict.
- **True page-visible DPR and Retina capture** (plan 12c7f774). Library
  `launch(width, height, dpr)` and CLI `--dpr N` accept integers 1 through 4, apply
  `Emulation.setDeviceMetricsOverride` once before first content navigation, and witness the exact
  `window.devicePixelRatio` after every load. Explicit DPR omits the competing browser force-1
  flag; default launches retain it unchanged. DPR controls the page environment while `--scale`
  re-rasters the result, so the dimensions multiply. Opt-in one-shot receipts record requested and
  verified-applied DPR; omission preserves legacy JSON bytes. Fractional DPR and VerifyManifest
  support remain explicit follow-ups.
- **Pinned, page-verified timezones for reproducible captures** (plan c6e57eda).
  Library `timezone(IANA_ID)`, CLI `--timezone`, and verify-manifest
  `capture.timezone` use Chrome's `Emulation.setTimezoneOverride` before every navigation and
  verify the exact page-visible `Intl` timezone after load. Unsupported identifiers preserve
  Chrome's rejection cause and produce no capture artifact. Opt-in one-shot and verify receipts
  record requested and verified-applied identifiers; omission preserves legacy JSON bytes.
- **Bounded page diagnostics now survive the failure they explain** (plan
  76ca8437). `--page-diagnostics`, `--fail-page-errors`, and
  `--fail-console-errors` require an explicit `--json` path before Chrome
  starts. Raw console/exception text is present only under the first opt-in;
  gate-only receipts expose bounded counts, exact existing drop counters,
  completeness, and the selected outcome without disclosing text. Uncaught
  page exceptions and `console.error` are independently selectable signals.
  A proven error returns exit 4 only after the image and JSON exist; relevant
  dropped evidence returns typed inconclusive exit 5 rather than a false clean.
  Each captured array preserves its own order without inventing a total order
  across independent CDP streams. Capture sidecars are forced to owner-only
  `0600` even when replacing a permissive file; Docker smoke proves a different
  UID cannot read one while the supported deliberate container-side reader can.

- **Documented how output permissions actually behave, and how to read an artifact
  you cannot open.** The README explained at length which permissions the *input*
  side needs and said nothing about the output side, where the rule has three cases:
  a **new** target is created owner-only (`0600`, owned by the image's `10001:10001`
  in a container), an **existing ordinary** target keeps its own mode bits, and a
  `--json` sidecar is forced to `0600` even when replacing a permissive file. So on
  Linux a host process with a different UID may be unable to open a file that exists,
  is the right size, and contains a correct PNG — or may open it fine, depending on
  whether the path already existed. Every symptom points away from the cause, and in
  CI it surfaces as a later step "producing no usable output". The warning states all
  three cases with the measurements behind them and gives both remedies: run as
  yourself with `--user`, or read the artifact back through a container.
  Documentation only; no behaviour changed.

- **The folder worker's concurrency now has behavioural coverage in CI** (plan
  4124aab6). `docker/smoke-test.sh` — the only test that exercises
  `BrewShotFolderWorker`'s file locks, atomic-rename claims, collision handling
  and restart recovery — ran nowhere. The Dockerfile compiles that worker, so a
  compile break was always caught; its concurrency logic had no test on any
  path. It now runs in the docker job on every push and is **blocking**, never
  `continue-on-error`: a smoke test wired in but non-blocking reproduces the
  original gap with extra steps. Measured 52s on a Linux runner, which does not
  earn a schedule gate. Proven load-bearing rather than assumed — mutating the
  atomic claim to a non-atomic copy makes the job **reliably exit 1**, while the
  unmutated image passes. Which invariant trips first is timing-dependent: it has
  been observed at both the single-worker backlog phase and the two-worker
  convergence phase across runs, so the gate blocks the defect without promising
  a fixed failure site. A first attempt at this wiring was reverted after going red on
  Linux with macOS-only evidence behind it; this one is backed by runs on a
  genuine Linux daemon.
- **A failing container smoke now says why, not just where.** The script's
  failure path dumps each worker's own log before removing the containers.
  That ordering is the point: cleanup deletes the workers on exit, so a caller
  — CI included — cannot collect the logs afterwards, and a diagnostic that runs
  after its subject is gone prints nothing while appearing to have reported.
  A red run now shows the failing phase *and* the workers' account of it.
- **The container smoke's immutability check no longer passes by comparing two
  failed reads.** Four host-side `sha256sum` calls survived the pass that routed
  the script's other artifact reads through containers. On a runner whose uid is
  not BrewShot's 10001 they could not read the owner-only output at all — and a
  failing `sha256sum` writes to stderr and nothing to stdout, so each hash
  variable became the *empty string* rather than being left unset. The
  before/after comparison then read `test "" = ""` and passed, so the assertion
  that output bytes are immutable under a same-name resend was green while
  proving nothing. Hashing now happens inside the image via `container_sha256`,
  which refuses any result that is not 64 hex characters, so a read that yields
  no hash fails the phase instead of silently agreeing with another empty read.
  The guard is computed container-side rather than by piping a container read
  into a host `sha256sum`: a broken pipe there would produce the hash of zero
  bytes — a well-formed hash that still compares equal to its twin. Proven
  load-bearing: breaking the helper's mount makes the smoke exit 1 naming the
  phase, while the unmutated script exits 0.
- **AA forgiveness no longer hides hard one-pixel layout movement** (plan
  ac1851a6). The old reciprocal 3×3 color-presence test could classify an
  opaque rectangle translated by one pixel as pure rasterizer noise, report
  zero changed pixels, and let a default threshold gate pass. The replacement
  requires a real darker-to-lighter luminance slope plus a stable same-color
  neighborhood in both images, so soft coverage/hinting shifts remain forgiven
  and disclosed while hard black/white movement stays gate-relevant and appears
  in the heatmap. `--pixel-exact` now also forces tolerance zero, independent of
  option order, matching its byte-faithful name. Output and JSON schemas are
  unchanged.
- **Container smoke validates secure outputs at the correct identity** (plan
  2f42a765). The Docker capture gate now checks the generated PNG from a
  read-only second invocation of the same pinned runtime image. This preserves
  BrewShot's fixed non-root user and owner-only atomic-output permissions while
  avoiding the invalid host-runner read that made successful captures report a
  permission-denied CI failure.
- **`diff` inputs are size-bounded before they are decoded.** `ImageIO.read`
  allocates a `width × height` raster as its first act, so a PNG that merely
  *declares* 40000×40000 — a few hundred bytes on disk — used to take the memory
  before anything could reject it. `brewshot diff` now reads each input's header
  only (no pixel decode) and refuses an over-limit input as a **usage error, exit
  2**, distinct from exit 1's "this file did not decode". Two independent, both
  inclusive ceilings: `-Dbrewshot.maxImageDimension` (default 16384 px per axis)
  and `-Dbrewshot.maxImagePixels` (default 67108864 total). A present value that
  is malformed, zero, or negative is a **named refusal** rather than a silent
  fallback to the default, so a mistyped ceiling can no longer look like an active
  one. Every input in a batch is probed before any job decodes or writes, and an
  unreadable header on one input neither cancels the remaining probes nor
  reclassifies that file — it stays exit 1. The ceiling is not a
  hostile-concurrent-writer (TOCTOU) boundary: header and decode reopen the path,
  which suits BrewShot's trusted-operator threat model.
- **Split, fail-loud test lanes and pinned release gates** (plan d66e6bbe).
  `unitTest` runs the browser-free suite under an explicitly headless JVM and
  combines the Chrome-forbid switch with the no-skip guard, so a future
  misclassified browser method fails instead of disappearing as a green skip.
  `chromeTest` derives its method catalog from BrewShot's mandatory real-Chrome
  gate, while the historical `test` task remains the aggregate union. CI now
  runs the browser-free lane on current Temurin 21 and 25 patch releases, the
  real-browser lane against an exact Chromium/font set, a GraalVM native build
  plus CLI smoke, and a final-image real-PNG capture. Action implementations
  and the Gradle distribution are checksum/commit pinned; Docker build/runtime
  stages are digest pinned; Alpine browser/font packages are version pinned and
  fail closed when the repository no longer carries them. The Temurin 21/25
  compatibility matrix intentionally follows current patch releases within
  those feature lines rather than pretending to be a reproducible image pin.
- **Reparented-orphan sweep before profile release** (plan 735951a2; Marlow's
  report-only evidence, brewshot room 140): `ResourceLease` cleanup force-kills
  every process-tree member an enumeration ever OBSERVED, but a helper that was
  reparented BEFORE the first `descendants()` snapshot is invisible to every
  handle walk — the shape of a failed bootstrap, where the direct child exits
  ("Chrome exited without a DevTools listening line") before any walk runs while
  its helpers live on and recreate the generated `brewshot-*` profile dir.
  Cleanup now also force-kills any process still carrying this launch's unique
  `--user-data-dir=<temp>` path in its argv — a full-path match against a fresh
  `createTempDirectory` name, never a process name — and runs it BEFORE the
  delete. A still-live argv match is positive evidence that containment is not
  closed, so it now blocks profile release rather than letting the delete race a
  live writer; the fail-closed retention contract is strengthened, not relaxed.
  Chose argv matching over POSIX process groups: `ProcessBuilder` cannot
  `setsid`, so groups would cost a wrapper hop on every launch. Verified
  red-then-green against dummy `/bin/sh` process trees whose reparented child
  demonstrably recreated the dir without the sweep; NOT verified against a real
  failed Chrome bootstrap (browser launches are operator-forbidden while the
  crash-dialog investigation is live). The correlation between this leak class
  and the macOS crash-alert reports remains THEORY — the evidence in room 140
  shows a survivor recreating the profile dir, not that this ends the alerts.
- **`BREWSHOT_FORBID_CHROME=1` test-gate kill switch**: the Chrome-gated suites
  previously keyed only on browser availability, so a Chrome-having host could
  not run `./gradlew test` without launching Chrome. The operator switch makes
  gated suites loud-skip exactly like a browser-less host (banner + JUnit
  skip); `BREWSHOT_REQUIRE_CHROME`'s no-skip guard still fails a
  forbid+require run.
- **Real resource bounds on the CDP transport, captures, and recordings.** Advertised
  bounds are now enforced rather than assumed. The CDP inbox is a finite queue
  (`brewshot.maxInboxMessages`, default 4096) sized one slot beyond its cap so the
  close/error sentinel always has a home; oversized single messages are dropped during
  reassembly against their exact UTF-8 encoding (`brewshot.maxCdpMessageBytes`), including
  a surrogate pair split across callback boundaries. The producer's exact reservation is
  carried with the completed message and released without re-encoding. Undrained regular
  messages also share an exact cumulative UTF-8 budget (`brewshot.maxInboxBytes`, default
  32 MiB) whose
  capacity is returned on dequeue, so the count and per-message ceilings can no longer
  multiply into an implausible retained heap bound. `maxInboxMessages` now fails
  configuration above `Integer.MAX_VALUE - 1` before its reserved-slot addition can
  overflow. Console/error retention is clamped to a byte budget. Screenshot bounds parse
  image headers after the Base64 string and decoded compressed byte array already exist,
  then refuse before artifact write or downstream full-raster decode. GIF recording checks
  frame dimensions and a `Σ width * height * 4` decoded-raster accounting ceiling before
  full decode; compressed inputs, image objects, palette/index state, and encoder buffers
  remain additional heap. Every refusal and drop is **announced once and counted**, never
  silent; clients can retrieve cumulative inbox totals and their count-cap/byte-cap split
  through `inboxDropped()`, `inboxCountDropped()`, and `inboxByteDropped()`.
  **Terminal transport state is now durable:** a nonblocking drain — reachable from
  `console()`, `errors()`, `freshNavigation()` and `waitForNetworkIdle()` — used to
  consume the close sentinel and leave later callers unable to learn the socket had died,
  so a command waited out its full timeout with Chrome still alive; the closed state is
  now latched and every subsequent command fails fast with a closed-socket reason.
  Tradeoffs, stated because they are real: the new defaults can refuse very large captures
  and recordings that previously succeeded (all are `-D` overridable), and a saturated
  inbox can drop a solicited response and surface it as a command timeout. These are
  bounds for the trusted-page model — not a defence against a hostile page.

- **Docker watched folders without sacrificing the CLI.** The Java 25 image
  still defaults to BrewShot's original argv/stdin/stdout CLI and now accepts
  `cli` as an explicit spelling plus a long-running `watch` mode over
  `/brewshot/input` and `/brewshot/output`; legacy relative CLI paths and the
  default `brewshot.png` output still resolve below `/work`. The fixed non-root `10001:10001`
  runtime has a writable Chromium home (including host-UID overrides) while
  application jars remain immutable under `/opt/brewshot`. Watch mode accepts
  only complete direct-child local `.html`/`.htm` files, atomically claims them,
  publishes complete PNGs without
  overwrite, and moves sources to `finished` or `failed`; diagnostics are
  bounded and content-free. Restart recovery, name/path bounds, output/archive
  collisions, unreadable inputs, readable foreign-owned mode-`0444` sources,
  and shared-worker races use atomic owner-agnostic moves plus stable physical
  file identity rather than same-name path existence. A cache-disabled Docker
  build and dedicated real-Chromium smoke pin old/explicit CLI parity, runtime
  ownership, success/failure/liveness, restart recovery, collision immutability,
  and multi-worker convergence. URL and advanced-option jobs remain on the
  one-shot CLI, avoiding a new autonomous URL/SSRF manifest surface.
- **macOS bootstrap is context-aware and multi-witness.** On macOS only, an
  inherited `CODEX_SANDBOX=seatbelt` context now refuses unified Chrome before
  creating a generated profile or starting a process, with a fixed actionable
  message. A caller may explicitly select `chrome-headless-shell` through
  `BREWSHOT_CHROME`; normal-Terminal and container launches are unchanged. In
  supported contexts BrewShot continuously drains bounded stdout and stderr and
  also validates the generated profile's `DevToolsActivePort`, using one
  monotonic deadline and requiring every observed endpoint witness to agree.
  The 100 ms cross-witness agreement window is honored even after both stream
  drains reach EOF, and adjacent startup flags cannot hide a credential value
  from diagnostic-tail redaction.
  Failures distinguish process exit, alive timeout, malformed witnesses, and
  disagreement while retaining only bounded sanitized stream tails. This is a
  narrow response to macOS 26.5.2 / Chrome 150 evidence, not a claim that every
  Chrome crash dialog has been eliminated; the existing `ResourceLease`
  ownership and fail-closed profile-retention contract is unchanged.
- **Contract validation is fail-loud and finite-first.** PDF paper/margins/scale,
  clipped screenshot geometry, recorder counts/delays, diff options/masks, CLI
  positive integers/longs, and public timeout/heap knobs now reject invalid
  inputs before protocol or file work. Documented zero-duration no-ops remain
  only on `settle(0)` and `waitForNetworkIdle(..., 0)`. Shared bounded UTF-8
  ingestion accepts stdin HTML through exactly 16 MiB and `--eval-file` through
  exactly 1 MiB, reading only one sentinel byte before an over-limit refusal.
- **Truthful, transactional artifacts.** Case-insensitive `.jpg`/`.jpeg` CLI
  stills use Chrome's JPEG encoder (`--jpeg-quality 1..100`, default 90),
  including clip/scale paths; unknown shoot extensions and non-PNG
  `--diff-out` names are refused.
  Screenshots, PDFs, GIFs, manifests, diff JSON, and heatmaps now write through
  sibling temporaries and move into place atomically when supported. Encoding
  or temporary-write failures preserve an existing completed target and clean
  temporary residue best-effort. The complete-temp fallback cannot promise
  atomic replacement on filesystems that reject `ATOMIC_MOVE`. Replacement
  retains existing POSIX mode bits and follows valid output symlinks to their
  referents; broken/cyclic links fail before temporary-file creation. CLI
  output paths are preflighted against sibling artifacts and diff baselines.
  Absent output identities use a fail-closed Unicode-normalized case fold, so
  case-only future aliases cannot overwrite one another on insensitive mounts.
- **Typed manifests.** `MiniJson` is now the zero-dependency serializer for the
  full supported JSON domain; manifest `eval` values remain null/boolean/number/
  string/array/object, while non-finite, cyclic, and unsupported values fail loud.
- **Immutable diff inputs/results and safe selectors.** `Options` deep-copies and
  validates mask shape/extents/overflow; `Verdict` owns and re-copies changed
  bounds. Tolerance is 0–254 and percentage gates are 0–100. One
  selector-literal helper escapes quotes, backslashes, CR/LF, U+2028, U+2029,
  and every UTF-16 surrogate code unit before interpolation or UTF-8 output.
- **Honest GIF timing.** Millisecond delays round to the nearest centisecond
  (75 ms → 80 ms) while retaining the 20 ms minimum.
  `BrewShot.effectiveGifDelayMs` and CLI manifest requested/encoded fields expose
  the effective value.

## 0.9.0

CLI GIF parity — the recorder family finally reachable without writing Java — plus
the first macOS crash-dialog mitigation.

- **macOS crash-dialog storm reduced** (`--no-startup-window` in the default launch
  args): on macOS 26 + Chrome 150, rapid headless launches sporadically abort in
  `TransformProcessType → _RegisterApplication` (LaunchServices refuses the app
  registration under launch storms) — usually a doomed secondary process while the
  capture still succeeds, but each abort queues a "Google Chrome quit unexpectedly"
  dialog on the operator's desktop, and under some conditions (cold `--no-daemon`
  suite runs) the serving process itself dies pre-DevTools. Reported by Charles;
  reproduced 5/15 storm launches without the flag, 0/15 with it, captures intact.
  That sample demonstrated a mitigation, not universal elimination: later
  macOS 26.5.2 / Chrome 150 evidence showed unified Chrome's serving process can
  still abort before DevTools in a LaunchServices-denied Codex Seatbelt context.
  The Unreleased context refusal and three-witness observer address that narrower
  failure without rewriting this historical result.
  Reaches embedders (LatteX/Sirentide suites) on their next jar re-vendor. Interim
  workaround is LINEAGE-SPECIFIC (correction credits: Marlow, brewshot/130 AND /132 —
  two claims here were wrong before this wording): LatteX **main** vendors 0.8.0,
  which honors `BREWSHOT_CHROME_ARGS=--no-startup-window` today; the frozen
  0.11.0-release lineage (the in-review seam-patch branch) still vendors **0.2.0**,
  which has no env hook — suite runs on that lineage cannot take the workaround and
  will keep spawning dialogs until the fixed jar exists.
- **Bounded, continuously-owned DevTools transport lifecycle.** Command timeouts now
  cover WebSocket send plus response on one monotonic deadline; connect is bounded
  both natively and at the Future boundary, and close has a timed abort fallback. A
  shutdown admission fence atomically joins Chrome start to its process/profile lease;
  retained pre-exit handles let cleanup terminate every helper it actually observed.
  A JDK `ProcessHandle` snapshot cannot prove that a helper created during teardown
  did not reparent after the final snapshot, however, so the zero-dependency launcher
  now conservatively retains the temp profile and its in-memory lease unless an
  external process-tree containment owner proves membership closed and fully reaped.
  Even then, deregistration requires `Files.notExists(..., NOFOLLOW_LINKS)` to
  positively establish that no entry remains at the profile pathname; provider
  uncertainty, probe failure, or a dangling symlink keeps the lease live and
  retryable. The lease remains retryable only while that JVM lives; JVM exit
  reclaims the registry but deliberately leaves an unproven profile on disk. This
  corrects the older “no leaked temp dirs” overclaim. One JVM-hook reconciliation
  loop shares a five-second
  process-wait/retry-admission budget; synchronous profile deletion and waiting for an
  already-admitted OS start remain outside it.
- **`--gif N` records a looping GIF from the CLI** (plan 6cc2d9ec, roadmap B4): the
  whole `recordGif*` family was library-only, so `java -jar` users had GIFs in the
  engine and zero access from the shell. `--gif N` flips the shoot to a recording
  (full page by default), `--gif-delay MS` sets the per-frame cadence (capture ==
  playback, default 40), and `--gif-element CSS` films just that element's box —
  resolved once, exit 1 loud if nothing matches (the `--clip-selector` posture).
  `--scale` composes as a true re-raster; setup flags (`--settle`, `--wait-js`,
  `--eval`, cookies/headers/emulated media) all run before recording, so you can
  trigger an animation and film it.
- **Loud refusals, honest output** (the `.pdf` lane's discipline): default `-o`
  becomes `brewshot.gif`; an explicit non-`.gif` `-o` is refused (exit 2) rather
  than writing GIF bytes under a misnamed extension — `isGifOutput` matches
  case-insensitively, same rule as the PDF dispatch. Still-shot-only flags
  (`--clip-selector`/`--clip-js`/`--clip-padding`) and `--gif-element`/`--gif-delay`
  without `--gif` are usage errors, and `--gif 0` refuses instead of silently
  degrading to a still. The guard is symmetric: a STILL shoot with a `.gif` output
  (`-o demo.gif`, no `--gif`) is refused too — previously it wrote PNG bytes into a
  `.gif` with exit 0 (found in review, live-repro'd).
- **The native-binary gap stays documented AND enforced**: GIF assembly rides
  ImageIO/AWT (unsupported under native-image on macOS) — on the native binary the
  `--gif` lane reports exactly that, loudly, instead of a stack trace; the jar path
  (`java -jar brewshot.jar`) records as always.

## 0.8.0

The page as a **print-fidelity PDF** — and, unlike GIF, it runs on the native binary.

- **PDF capture via `Page.printToPDF`.** `pdf(out)` / `pdf(out, PdfOptions)` render the
  whole document as a paged, print-fidelity PDF straight from CDP — base64 PDF bytes,
  **no ImageIO/AWT** — so it works on the macOS native binary, where GIF recording
  can't.
- **`PdfOptions` — a wither record with honest defaults.** `defaults()` is US Letter,
  portrait, zero margins, backgrounds on, scale 1.0 — "what the page looks like, as a
  print artifact," not the browser's print defaults (which drop backgrounds and add
  margins). An `a4()` preset plus withers `landscape` / `printBackground` / `scale` /
  `paper(widthIn, heightIn)` / `margin(inches)`; a bad envelope (non-positive paper,
  negative margin, scale outside CDP's 0.1–2.0) throws `IllegalArgumentException`
  loudly instead of an opaque Chrome reject.
- **CLI infers `.pdf` output** — case-insensitively, so `-o out.PDF` writes a real PDF
  rather than PNG bytes in a `.PDF` file. `brewshot URL -o page.pdf` routes to `pdf(out)`
  instead of a screenshot. The clip/scale flags are raster-only: combining any of
  `--clip-selector` / `--clip-js` / `--scale` / `--clip-padding` with a `.pdf` output is
  **refused loudly** (exit 2), never silently producing a full-page PDF — BrewShot output
  is review evidence, so a silently-wrong artifact fails closed.
- **Emulated media before capture.** `colorScheme("dark"|"light"|"no-preference")`,
  `media("print"|"screen")`, and `reducedMotion("reduce"|"no-preference")` force those media
  features via CDP `Emulation.setEmulatedMedia` — a dark-mode-only stylesheet, an
  `@media print` layout, or a `prefers-reduced-motion`-guarded animation now renders under
  the *intended* condition instead of whatever the OS happens to report. Chainable knobs
  (`navTimeout`/`commandTimeout` idiom) that apply immediately and are re-sent on every
  subsequent `open`/`html` on the same instance, so a second navigation never silently drops
  the override. CLI: `--color-scheme dark|light`, `--media print|screen`, `--reduced-motion`
  (boolean → `reduce`).

## 0.7.1

GIF quality and CI honesty, plus a version-string fix.

- **Stable global GIF palette — gradients stop flickering.** ImageIO's default GIF
  writer re-quantized each frame to its own 256-colour table, so a gradient landed on a
  shifting palette and flickered frame-to-frame. `GifWriter` now builds **one** shared
  palette by median cut over a pooled colour histogram and Floyd–Steinberg dithers every
  frame against that fixed `IndexColorModel`, so each frame's colour table is identical
  and gradients hold steady. Also fixes a `ClassCastException` in
  `recordGifFullPage`/`recordGifRegion`/`screenshotRegion` where a JSON-integer eval
  result was cast to `Double` instead of `Number`.
- **CI honesty — a required run must execute or fail, never skip.** The reference CI
  installs Chrome and sets `BREWSHOT_REQUIRE_CHROME=1`; an `afterSuite` guard turns any
  skip into a build failure, so a green build proves the browser suite actually ran
  ("green that tested nothing" can't pass). Every Chrome-driving test now gates through
  `TestChrome.requireChromeOrLoudSkip`, which prints an unmissable banner and records a
  JUnit skip locally while failing loud under `REQUIRE`.
- **Version string fixed.** `BrewShot.VERSION` had lagged at `0.6.0` while the build was
  `0.7.0`, so `--version` and the `--json` manifest under-reported provenance; both are
  now single-sourced at `0.7.1`.

## 0.7.0

Six features land together — capture gets **deterministic**, input gets **typed**,
GIFs get **compositor-paced**, and the harness gets **honest about Chrome**.

- **Deterministic settle.** `waitForNetworkIdle`, `waitForFontsReady`, `waitReady`,
  and a configurable per-call nav timeout replace blind `settle(ms)` guesses — shoot
  a page that has actually settled, not one mid-flight. In-flight tracking is keyed on
  live CDP `requestId`s, so a page with a redirecting resource reaches *true idle* in
  ~fetch-time instead of silently burning the whole timeout.
- **Visual diff → a citable verdict.** `brewshot diff` turns a pixel comparison into a
  threshold-gated verdict with a JSON sidecar (the machine artifact, written first and
  independently of the heatmap) and a *comparable-pixel* denominator, so masking a
  dynamic region can never dilute the gate.
- **Chrome discovery + JPEG + honest CI.** `findChrome` scans `$PATH` and the usual
  macOS / Linux / Windows locations (override with `BREWSHOT_CHROME`); capture now
  supports JPEG; and the test suite **loud-skips** when Chrome is absent instead of
  silently passing — a red CI names its cause.
- **Typed input primitives.** Mouse `click` / `hover` over CDP `Input.dispatch`, with
  below-fold targets scrolled into view before dispatch so a real click lands where you
  point.
- **Compositor-paced GIF streaming.** `recordGifStream` records via CDP
  `Page.startScreencast` — frames paced by the compositor, meaningfully denser than the
  poll recorder for smooth motion.
- **Lifecycle robustness.** A JVM shutdown hook kills descendant Chrome and removes the
  temp profile on abnormal exit (no orphaned processes, no leaked temp dirs); `GifWriter`
  fails loud on a bad frame instead of an opaque whole-GIF NPE.

Every feature ships with real-Chrome tests; the consolidated 0.7.0 suite is 73 green,
zero skipped. Prior versions (0.1.0–0.6.0) are in the git history.
