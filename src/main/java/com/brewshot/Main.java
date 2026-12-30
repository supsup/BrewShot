package com.brewshot;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.Locale;

/**
 * The {@code brewshot} CLI — one screenshot, no ceremony. Built for the
 * native-image target (instant startup, no JVM), and equally runnable as
 * {@code java -jar brewshot.jar}.
 *
 * <pre>
 *   brewshot https://example.com -o page.png
 *   brewshot ./report.html -o report.png            # local file
 *   cat page.html | brewshot - -o page.png          # direct HTML on stdin
 *   brewshot URL -o page.png --size 1440x1000 --settle 1500 --eval "document.title"
 *   brewshot ./diagram.svg -o diagram.png           # viewport = the SVG's own size
 *   brewshot ./fx.html --gif 40 --gif-element ".lx-math" -o fx.gif   # film an element
 * </pre>
 *
 * Exit codes: 0 ok · 2 bad arguments · 3 no Chrome found · 4 an observed
 * assertion/page/diff gate failed after its artifacts were written · 5 requested
 * page diagnostics were incomplete after their artifacts were written · 1 runtime failure.
 * 6 the capture succeeded but a Chrome process of it is still observed alive after close
 * (stderr names the pids; {@code --json} carries the same fact as {@code cleanup}).
 * Note: the {@code --gif} lane and `diff` are library/jar-path (ImageIO/AWT is
 * not yet supported by native-image on macOS — the CLI refuses/reports this
 * loudly rather than half-working); the PNG shoot path is native-clean.
 */
public final class Main {

    private static final int CLI_JPEG_QUALITY = 90;
    static final int MAX_STDIN_HTML_BYTES = 16 * 1024 * 1024;
    static final int MAX_EVAL_FILE_BYTES = 1024 * 1024;
    static final int DEFAULT_VIEWPORT_WIDTH = 1280;
    static final int DEFAULT_VIEWPORT_HEIGHT = 900;

    private Main() { }

    public static void main(String[] args) throws Exception {
        // Exit code decided OUTSIDE any try-with-resources: a System.exit
        // inside one would skip close() and orphan a running Chrome.
        System.exit(run(args));
    }

    /**
     * The capture itself succeeded, and a Chrome process of it is still observed alive after
     * close (plan f5f02722). Distinct from every other code so a wrapper can tell "the artifact
     * is good, go and look at these pids" from a failed capture. It only ever REPLACES 0: a run
     * that already failed keeps its own code, and still gets the stderr line and the JSON field.
     */
    static final int EXIT_CLEANUP_UNCONFIRMED = 6;

    /**
     * Carries the launched session out of the capture body so its cleanup can be read AFTER
     * try-with-resources has closed it, and read ONCE: the manifest field and the exit code are
     * derived from the same snapshot, so they cannot disagree about a process that exited in
     * between.
     */
    private static final class CleanupWitness {
        private BrewShot shot;
        private CleanupOutcome outcome;

        CleanupOutcome settle() {
            if (outcome == null && shot != null) { outcome = shot.cleanupOutcome(); }
            return outcome;
        }
    }

    /**
     * TEST-ONLY seam (review brewshot/740 R1): stands in for the two {@code BrewShot.launch}
     * calls in {@link #runCapture}, so the CLI can be driven from {@link #run} to its exit code
     * over a scripted session with no Chrome on the host. Its default availability witness
     * stands in for browser discovery as well. Null by default and written only by
     * tests, the same shape as {@code BrewShot.exitedButUnreapedProbeForTests}.
     */
    @FunctionalInterface
    interface SessionLauncher {
        default boolean available() { return true; }
        BrewShot launch(int width, int height, Integer devicePixelRatio) throws java.io.IOException;
    }

    static volatile SessionLauncher sessionLauncherForTests;

    /** Testable entry: parse, shoot, return the exit code. Never calls System.exit. */
    static int run(String[] rawArgs) throws Exception {
        return run(rawArgs, null);
    }

    /**
     * {@link #run(String[])} for a caller that embeds the CLI in-process and wants the typed
     * cleanup outcome as well as the exit code: the watch worker counts survivors from it rather
     * than re-parsing stderr. The observer is handed the SAME snapshot the manifest and the exit
     * code are derived from, just before the exit code is decided; null when no browser was
     * launched. It is not called when the capture threw: that caller gets the failure, and the
     * stderr line still names any survivor.
     */
    static int run(String[] rawArgs, java.util.function.Consumer<CleanupOutcome> cleanupObserver)
            throws Exception {
        CleanupWitness witness = new CleanupWitness();
        int code;
        try {
            code = runCapture(rawArgs, witness);
        } catch (Exception | Error failure) {
            // A capture that threw has still closed its browser on the way out. The failure is
            // what the caller is told; a surviving Chrome must not go unsaid because of it.
            try {
                exitCodeAfterCleanup(1, witness.settle(), System.err);
            } catch (RuntimeException reportFailure) {
                failure.addSuppressed(reportFailure);
            }
            throw failure;
        }
        if (cleanupObserver != null) { cleanupObserver.accept(witness.settle()); }
        return exitCodeAfterCleanup(code, witness.settle(), System.err);
    }

    /**
     * Turn a typed cleanup outcome into what the CLI owes its caller: nothing at all when the
     * outcome is not a failure (a kept profile is the documented default and is reported in
     * {@code --json}, not on every run's stderr), one stderr line when it is, and
     * {@link #EXIT_CLEANUP_UNCONFIRMED} in place of 0 when a process is still observed alive.
     * A null outcome means no browser was launched.
     */
    static int exitCodeAfterCleanup(int code, CleanupOutcome outcome, java.io.PrintStream err) {
        if (outcome == null) { return code; }
        String warning = outcome.warning();
        if (warning == null) { return code; }
        boolean promote = code == 0
            && outcome.state() == CleanupOutcome.State.PROCESS_UNCONFIRMED;
        err.println("brewshot: " + warning
            + (promote ? " (exit " + EXIT_CLEANUP_UNCONFIRMED + "; the output was written)" : ""));
        return promote ? EXIT_CLEANUP_UNCONFIRMED : code;
    }

    private static int runCapture(String[] rawArgs, CleanupWitness witness) throws Exception {
        // Accept both `--out x.png` AND `--out=x.png` (the near-universal
        // convention; agent-generated wrappers lean on it). Split a leading
        // long-flag `--name=value` into two tokens up front so the loop below
        // needs no `=` awareness for most flags. A bare `-` (stdin) and `=` inside a VALUE
        // token are untouched. Capture's receipt flag keeps its attached boolean;
        // diff/verify and every other flag retain their existing normalization.
        boolean captureCommand = rawArgs.length == 0
            || (!rawArgs[0].equals("diff") && !rawArgs[0].equals("verify"));
        java.util.List<String> norm = new java.util.ArrayList<>(rawArgs.length + 4);
        for (String a : rawArgs) {
            int eq = a.indexOf('=');
            if (a.startsWith("--") && eq > 2
                    && !(captureCommand && a.startsWith("--artifact-sha256="))) {
                norm.add(a.substring(0, eq));
                norm.add(a.substring(eq + 1));
            } else {
                norm.add(a);
            }
        }
        String[] args = norm.toArray(new String[0]);
        // `brewshot diff` — the compare lane (plan 84f468d0). Dispatched AFTER the
        // --name=value normalization so diff flags accept both spellings, BEFORE the
        // shoot-lane parsing (diff shares none of its flags and never touches Chrome).
        if (args.length > 0 && args[0].equals("diff")) {
            return runDiff(java.util.Arrays.copyOfRange(args, 1, args.length));
        }
        if (args.length > 0 && args[0].equals("verify")) {
            return runVerify(java.util.Arrays.copyOfRange(args, 1, args.length));
        }
        String input = null;
        Path out = Path.of("brewshot.png");
        int width = DEFAULT_VIEWPORT_WIDTH;
        int height = DEFAULT_VIEWPORT_HEIGHT;
        boolean sizeSet = false;    // an explicit --size WxH: never second-guessed
        boolean sizeAuto = false;   // an explicit --size auto: must resolve or refuse
        long settleMs = 800;
        String evalExpr = null;
        java.util.List<Path> evalFiles = new java.util.ArrayList<>();
        int jpegQuality = CLI_JPEG_QUALITY;
        boolean jpegQualitySet = false;
        String waitJs = null;
        long waitTimeoutMs = 10_000;
        boolean waitTimeoutSet = false;
        String clipJs = null;
        String clipSelector = null;
        double scale = 1.0;
        double clipPadding = 0;
        boolean clipPaddingSet = false;
        String failJs = null;
        Path jsonManifest = null;
        boolean artifactSha256 = false;
        boolean pageDiagnostics = false;
        boolean failPageErrors = false;
        boolean failConsoleErrors = false;
        java.util.List<String[]> cookies = new java.util.ArrayList<>();
        java.util.List<String[]> headers = new java.util.ArrayList<>();
        java.util.List<AuthFile.Header> fileHeaders = new java.util.ArrayList<>();
        java.util.List<AuthFile.Cookie> fileCookies = new java.util.ArrayList<>();
        java.util.List<Path> headerFiles = new java.util.ArrayList<>();
        java.util.List<Path> cookieFiles = new java.util.ArrayList<>();
        String colorScheme = null;
        String mediaType = null;
        String timezone = null;
        Integer devicePixelRatio = null;
        BrewShot.VisionDeficiency visionDeficiency = null;
        boolean reducedMotion = false;
        int gifFrames = 0;
        boolean gifSet = false;     // explicit flag, NOT a 0-sentinel: `--gif 0` must refuse
                                    // loudly below, never fall through to a silent still shot
        int gifDelayMs = 40;        // capture == playback cadence (the single-delay overloads)
        boolean gifDelaySet = false;
        String gifElement = null;
        boolean outSet = false;

        // The ARGUMENT-PARSING phase only: a bad flag value (missing value,
        // non-numeric --size/--settle/--wait-timeout, unreadable --eval-file)
        // is a usage error → clean message + exit 2, never a stack trace. The
        // launch/shoot phase below keeps its real errors (exit 1).
        try {
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "-o", "--out" -> { out = Path.of(requireValue(args, ++i)); outSet = true; }
                case "--size" -> {
                    String size = requireValue(args, ++i);
                    if (size.equals("auto")) {
                        // Last --size wins, as for every other repeated flag.
                        sizeAuto = true;
                        sizeSet = false;
                        width = DEFAULT_VIEWPORT_WIDTH;
                        height = DEFAULT_VIEWPORT_HEIGHT;
                    } else {
                        // One extra slot exposes even a trailing separator, as in 640x480x.
                        String[] wh = size.split("x", 3);
                        if (wh.length != 2 || wh[1].isEmpty()) {
                            return err("--size wants WxH, e.g. 1440x1000, or auto (a local .svg)");
                        }
                        width = posInt("--size width", wh[0]);
                        height = posInt("--size height", wh[1]);
                        sizeSet = true;
                        sizeAuto = false;
                    }
                }
                case "--settle" -> settleMs = posLong("--settle", requireValue(args, ++i));
                case "--eval" -> evalExpr = requireValue(args, ++i);
                case "--eval-file" -> {
                    Path file = Path.of(requireValue(args, ++i));
                    evalExpr = BoundedUtf8.read(file, MAX_EVAL_FILE_BYTES, "--eval-file");
                    evalFiles.add(file);
                }
                case "--wait-js" -> waitJs = requireValue(args, ++i);
                case "--wait-timeout" -> {
                    waitTimeoutMs = posLong("--wait-timeout", requireValue(args, ++i));
                    waitTimeoutSet = true;
                }
                case "--clip-js" -> clipJs = requireValue(args, ++i);
                case "--clip-selector" -> clipSelector = requireValue(args, ++i);
                case "--scale" -> scale = posDouble("--scale", requireValue(args, ++i));
                case "--clip-padding" -> {
                    clipPadding = nonNegDouble("--clip-padding", requireValue(args, ++i));
                    clipPaddingSet = true;
                }
                case "--fail-js" -> failJs = requireValue(args, ++i);
                case "--json" -> jsonManifest = Path.of(requireValue(args, ++i));
                case "--artifact-sha256", "--artifact-sha256=true" -> artifactSha256 = true;
                case "--artifact-sha256=false" -> artifactSha256 = false;
                case "--page-diagnostics" -> pageDiagnostics = true;
                case "--fail-page-errors" -> failPageErrors = true;
                case "--fail-console-errors" -> failConsoleErrors = true;
                case "--jpeg-quality" -> {
                    jpegQuality = boundedInt(
                        "--jpeg-quality", requireValue(args, ++i), 1, 100);
                    jpegQualitySet = true;
                }
                case "--cookie" -> {
                    // name=value@domain (domain defaults to localhost)
                    String[] nv = requireValue(args, ++i).split("=", 2);
                    if (nv.length != 2) { return err("--cookie wants name=value[@domain]"); }
                    String[] vd = nv[1].split("@", 2);
                    cookies.add(new String[] {nv[0], vd[0], vd.length == 2 ? vd[1] : "localhost"});
                }
                case "--header" -> {
                    // "Name: value"
                    String[] hv = requireValue(args, ++i).split(":", 2);
                    if (hv.length != 2) { return err("--header wants 'Name: value'"); }
                    headers.add(new String[] {hv[0].trim(), hv[1].trim()});
                }
                // Plan 728a0dfd: the credential-safe forms. Only the PATH is in argv; the file
                // is checked (regular, not a symlink, owner-only) and read here, before Chrome.
                case "--header-file" -> {
                    Path file = Path.of(requireValue(args, ++i));
                    fileHeaders.addAll(AuthFile.readHeaders(file));
                    headerFiles.add(file);
                }
                case "--cookie-file" -> {
                    Path file = Path.of(requireValue(args, ++i));
                    fileCookies.addAll(AuthFile.readCookies(file));
                    cookieFiles.add(file);
                }
                case "--color-scheme" -> colorScheme =
                    requireOneOf("--color-scheme", requireValue(args, ++i), "dark", "light");
                case "--media" -> mediaType =
                    requireOneOf("--media", requireValue(args, ++i), "print", "screen");
                case "--timezone" -> {
                    timezone = requireValue(args, ++i);
                    if (timezone.isBlank()) {
                        return err("--timezone wants a non-blank IANA identifier");
                    }
                }
                case "--dpr" -> devicePixelRatio = boundedInt(
                    "--dpr", requireValue(args, ++i), 1, 4);
                case "--vision-deficiency" -> visionDeficiency =
                    BrewShot.VisionDeficiency.fromCdpValue(requireValue(args, ++i));
                case "--reduced-motion" -> reducedMotion = true;
                case "--gif" -> { gifFrames = posInt("--gif", requireValue(args, ++i)); gifSet = true; }
                case "--gif-delay" -> {
                    gifDelayMs = posInt("--gif-delay", requireValue(args, ++i));
                    gifDelaySet = true;
                }
                case "--gif-element" -> gifElement = requireValue(args, ++i);
                case "-h", "--help" -> { usage(); return 0; }
                case "--version" -> { System.out.println("brewshot " + BrewShot.VERSION); return 0; }
                default -> {
                    if (args[i].startsWith("--artifact-sha256=")) {
                        return err("--artifact-sha256 accepts only attached =true or =false");
                    }
                    if (args[i].startsWith("-") && !args[i].equals("-")) {
                        return err("unknown flag: " + args[i]);
                    }
                    if (input != null) {
                        // The input may be a URL with a password in it, so neither is repeated here.
                        return err("more than one input was given; a capture takes one URL, file or '-'");
                    }
                    input = args[i];
                }
            }
        }
        requireValidLimits();
        } catch (IllegalArgumentException | java.io.IOException e) {
            return err(e.getMessage());
        }
        if (input == null) { usage(); return 2; }
        if (artifactSha256 && jsonManifest == null) {
            return err("--artifact-sha256 requires an explicit --json PATH");
        }
        if (waitTimeoutSet && waitJs == null) {
            return err("--wait-timeout requires --wait-js");
        }
        if (clipSelector != null && clipJs != null) {
            return err("--clip-selector and --clip-js are mutually exclusive (pick one clip source)");
        }
        // GIF lane (plan 6cc2d9ec): --gif N flips the shoot to the recordGif* family. All
        // constraints are LOUD usage errors (exit 2) — BrewShot output is review evidence,
        // so a flag that cannot be honored refuses rather than silently degrading.
        if (!gifSet && (gifElement != null || gifDelaySet)) {
            return err("--gif-element/--gif-delay modify a GIF recording — add --gif N (frame count)");
        }
        // F1 (review brewshot/126): the STILL path with a .gif output is the THIRD direction of
        // the misnamed-extension class — without this guard it wrote PNG bytes into a .gif with
        // exit 0. A .gif output has unambiguous intent now the gif lane exists: refuse and say so.
        if (!gifSet && isGifOutput(out)) {
            return err("-o names a .gif but --gif N was not given — add --gif N to record, "
                + "or use a raster output (.png/.jpg/.jpeg) for a still");
        }
        if (gifSet) {
            if (jpegQualitySet) {
                return err("--jpeg-quality applies only to .jpg/.jpeg still outputs, not GIF");
            }
            if (gifFrames < 1) { return err("--gif wants a positive frame count, got: " + gifFrames); }
            if (gifDelayMs < 1) { return err("--gif-delay wants a positive ms value, got: " + gifDelayMs); }
            try {
                BrewShot.effectiveGifDelayMs(gifDelayMs);
            } catch (IllegalArgumentException invalidDelay) {
                return err(invalidDelay.getMessage());
            }
            if (!outSet) {
                out = Path.of("brewshot.gif");
            } else if (!isGifOutput(out)) {
                return err("--gif records a GIF — give -o a .gif path, got: " + out
                    + " (GIF bytes under a misnamed extension would lie to their reader)");
            }
            if (clipSelector != null || clipJs != null) {
                return err("--clip-selector/--clip-js are still-shot flags — film an element with "
                    + "--gif-element SEL instead");
            }
            if (clipPaddingSet) {
                return err("--clip-padding is still-shot only (the GIF recorders film the exact "
                    + "element/page box)");
            }
        }
        // .pdf output is decided by extension, CASE-INSENSITIVELY (an `-o out.PDF` that fell
        // through to the raster path would write PNG bytes into a .PDF file and report success).
        boolean pdfOut = isPdfOutput(out);
        boolean jpegOut = isJpegOutput(out);
        boolean pngOut = isPngOutput(out);
        if (!gifSet && !pdfOut && !jpegOut && !pngOut) {
            return err("unsupported output extension: " + out
                + " (use .png, .jpg/.jpeg, .pdf, or .gif with --gif N)");
        }
        if (jpegQualitySet && !jpegOut) {
            return err("--jpeg-quality applies only to .jpg/.jpeg still outputs");
        }
        if (visionDeficiency != null && (gifSet || pdfOut || jpegOut)) {
            return err("--vision-deficiency is a PNG still-preview only; it cannot apply to "
                + (gifSet ? "GIF recording" : pdfOut ? "PDF output" : "JPEG output"));
        }
        if ((pageDiagnostics || failPageErrors || failConsoleErrors)
                && jsonManifest == null) {
            return err("--page-diagnostics/--fail-page-errors/--fail-console-errors require "
                + "an explicit --json PATH (no implicit diagnostics sidecar is created)");
        }
        // Raster-only flags cannot be honored on the paged PDF path, and the .pdf branch runs
        // FIRST, so they would be silently ignored — a full-page PDF where the caller asked for a
        // crop. BrewShot output is review evidence, so refuse LOUDLY (exit 2) rather than emit a
        // silently-wrong artifact (Fix review, brewshot 99 F1).
        if (pdfOut && (clipSelector != null || clipJs != null || scale != 1.0 || clipPaddingSet)) {
            return err("clip/scale flags are raster-only and cannot apply to a .pdf output "
                + "(PDF is paged, not clipped) — drop --clip-selector/--clip-js/--scale/--clip-padding, "
                + "or write a raster format (.png/.jpg/.jpeg)");
        }
        if (clipPaddingSet && clipSelector == null && clipJs == null) {
            return err("--clip-padding widens a clip and there is none; add --clip-selector or --clip-js");
        }
        if (jsonManifest != null) {
            try {
                requireDistinctPaths("-o", out, "--json", jsonManifest);
            } catch (IllegalArgumentException | java.io.IOException aliasFailure) {
                return err(aliasFailure.getMessage());
            }
        }

        // Resolve the input MODE before touching Chrome, so arg mistakes fail
        // fast with a clear message.
        String mode; // "stdin" | "url" | "file"
        if (input.equals("-")) { mode = "stdin"; }
        else if (input.matches("^[a-z][a-z0-9+.-]*://.*")) { mode = "url"; }
        else if (Files.exists(Path.of(input))) { mode = "file"; }
        else { return err("not a URL, an existing file, or '-': " + input); }

        try {
            java.util.List<NamedPath> sources = new java.util.ArrayList<>();
            if (mode.equals("file")) {
                sources.add(new NamedPath("input file", Path.of(input)));
            } else if (mode.equals("url")) {
                Path fileUriPath = localFileUriPath(input);
                if (fileUriPath != null) {
                    sources.add(new NamedPath("file URI input", fileUriPath));
                }
            }
            for (Path evalFile : evalFiles) {
                sources.add(new NamedPath("--eval-file", evalFile));
            }
            for (Path headerFile : headerFiles) {
                sources.add(new NamedPath("--header-file", headerFile));
            }
            for (Path cookieFile : cookieFiles) {
                sources.add(new NamedPath("--cookie-file", cookieFile));
            }
            for (NamedPath source : sources) {
                requireDistinctPaths("-o", out, source.role(), source.path());
                requireDistinctPaths("--json", jsonManifest, source.role(), source.path());
            }
        } catch (IllegalArgumentException | java.io.IOException aliasFailure) {
            return err(aliasFailure.getMessage());
        }

        // --size auto (plan 982dcab9): a local .svg sizes the viewport to its own drawing,
        // read from the file BEFORE stdin, Chrome discovery or any artifact. An explicit
        // --size WxH is passed through untouched.
        String viewportSource = null;
        if (!sizeSet) {
            Viewport viewport;
            try {
                viewport = resolveAutoViewport(sizeAuto, mode, input);
            } catch (IllegalArgumentException refusal) {
                return err(refusal.getMessage());
            }
            if (viewport != null) {
                width = viewport.width();
                height = viewport.height();
                viewportSource = viewport.source();
                System.err.println("brewshot: " + viewport.notice());
            }
        }

        String stdinHtml = null;
        if (mode.equals("stdin")) {
            try {
                stdinHtml = BoundedUtf8.read(
                    System.in, MAX_STDIN_HTML_BYTES, "stdin HTML");
            } catch (java.io.IOException tooLarge) {
                return err(tooLarge.getMessage());
            }
        }

        SessionLauncher launcher = sessionLauncherForTests;
        boolean available = launcher == null ? BrewShot.available() : launcher.available();
        if (!available) {
            System.err.println("brewshot: no Chrome/Chromium found (set BREWSHOT_CHROME)");
            return 3;
        }

        long t0 = System.currentTimeMillis();
        Object evalResult = null;
        boolean failJsPassed = true;
        PageDiagnosticsReceipt diagnosticsReceipt = null;
        long captureElapsedMs = 0;
        String timezoneApplied = null;
        Integer dprApplied = null;
        ArtifactWriter.ProducerReceipt producerReceipt = null;
        try (BrewShot shot = launcher != null
                ? launcher.launch(width, height, devicePixelRatio)
                : devicePixelRatio == null
                    ? BrewShot.launch(width, height)
                    : BrewShot.launch(width, height, devicePixelRatio)) {
            witness.shot = shot;
            for (String[] h : headers) { shot.header(h[0], h[1]); }
            for (String[] c : cookies) { shot.cookie(c[0], c[1], c[2]); }
            applyFileAuth(shot, fileHeaders, fileCookies);
            if (colorScheme != null) { shot.colorScheme(colorScheme); }
            if (mediaType != null) { shot.media(mediaType); }
            if (timezone != null) { shot.timezone(timezone); }
            if (reducedMotion) { shot.reducedMotion("reduce"); }
            switch (mode) {
                case "stdin" -> shot.html(stdinHtml);
                case "url" -> shot.open(input);
                default -> shot.open(Path.of(input).toAbsolutePath().toUri().toString());
            }
            if (waitJs != null) { shot.waitFor(waitJs, waitTimeoutMs); }
            shot.settle(settleMs);
            if (evalExpr != null) {
                evalResult = shot.eval(evalExpr);
                System.out.println(evalResult);
            }
            if (gifSet) {
                // The GIF lane: element-targeted when --gif-element names a selector,
                // else the whole page. Single-delay overloads (capture == playback);
                // --scale composes as a true re-raster, exactly like the still path.
                try {
                    if (gifElement != null) {
                        producerReceipt = shot.recordGifElementWithReceipt(
                            gifElement, gifFrames, gifDelayMs, scale, out, artifactSha256);
                    } else {
                        producerReceipt = shot.recordGifFullPageWithReceipt(
                            gifFrames, gifDelayMs, scale, out, artifactSha256);
                    }
                } catch (IllegalArgumentException e) {
                    // No element matches --gif-element: a page-content failure (parity with
                    // --clip-selector's posture), not a usage error — exit 1, loud.
                    System.err.println("brewshot: " + e.getMessage());
                    return 1;
                } catch (LinkageError e) {
                    // The documented native-image gap, loudly: GIF assembly rides ImageIO/AWT,
                    // which native-image does not support on macOS — the jar path has it.
                    System.err.println("brewshot: GIF recording needs the jar path "
                        + "(java -jar brewshot.jar) — the native binary cannot encode GIFs "
                        + "(ImageIO/AWT is unsupported under native-image): " + e);
                    return 1;
                }
            } else if (pdfOut) {
                // Output path ends .pdf (case-insensitive) → render the whole document via
                // Page.printToPDF. Clip/scale flags are raster-only and don't map to PDF paged
                // output; a .pdf combined with them was already refused above (never silent here).
                producerReceipt = shot.pdfWithReceipt(
                    out, BrewShot.PdfOptions.defaults(), artifactSha256);
            } else if (clipSelector != null) {
                // Selector-driven clip: elementBox throws on no-match — that's a page-content
                // failure (the page didn't have the element), not a usage error: exit 1, loud.
                double[] b;
                try {
                    b = shot.elementBox(clipSelector);
                } catch (IllegalArgumentException e) {
                    System.err.println("brewshot: " + e.getMessage());
                    return 1;
                }
                double x = Math.max(0, b[0] - clipPadding);
                double y = Math.max(0, b[1] - clipPadding);
                double captureWidth = b[2] + 2 * clipPadding;
                double captureHeight = b[3] + 2 * clipPadding;
                byte[] capture = visionDeficiency == null
                    ? shot.screenshotClip(x, y, captureWidth, captureHeight, scale,
                        jpegOut ? BrewShot.ImageFormat.JPEG : BrewShot.ImageFormat.PNG,
                        jpegOut ? jpegQuality : 0)
                    : shot.screenshotClip(
                        x, y, captureWidth, captureHeight, scale, visionDeficiency);
                producerReceipt = ArtifactWriter.writeBytesWithReceipt(out, capture, artifactSha256);
            } else if (clipJs != null) {
                Object r = shot.eval(clipJs);
                Object x = MiniJson.get(r, "x"), y = MiniJson.get(r, "y");
                Object w = MiniJson.get(r, "w"), h = MiniJson.get(r, "h");
                if (!(x instanceof Double) || !(y instanceof Double)
                        || !(w instanceof Double) || !(h instanceof Double)) {
                    return err("--clip-js must return {x,y,w,h} (page coordinates), got: " + r);
                }
                double captureX = Math.max(0, (Double) x - clipPadding);
                double captureY = Math.max(0, (Double) y - clipPadding);
                double captureWidth = (Double) w + 2 * clipPadding;
                double captureHeight = (Double) h + 2 * clipPadding;
                byte[] capture = visionDeficiency == null
                    ? shot.screenshotClip(captureX, captureY, captureWidth, captureHeight, scale,
                        jpegOut ? BrewShot.ImageFormat.JPEG : BrewShot.ImageFormat.PNG,
                        jpegOut ? jpegQuality : 0)
                    : shot.screenshotClip(captureX, captureY, captureWidth, captureHeight, scale,
                        visionDeficiency);
                producerReceipt = ArtifactWriter.writeBytesWithReceipt(out, capture, artifactSha256);
            } else if (scale != 1.0) {
                // Standalone --scale: clip the full PAGE box (scroll dimensions, not just the
                // viewport) at scale — crisp full-page stills with zero extra flags. Chrome's
                // clip.scale RE-RENDERS the region (a true re-raster), it does not upscale.
                Object dims = shot.eval("[document.documentElement.scrollWidth,"
                    + "document.documentElement.scrollHeight].join(',')");
                String[] wh = String.valueOf(dims).split(",");
                double captureWidth = Double.parseDouble(wh[0]);
                double captureHeight = Double.parseDouble(wh[1]);
                byte[] capture = visionDeficiency == null
                    ? shot.screenshotClip(0, 0, captureWidth, captureHeight, scale,
                        jpegOut ? BrewShot.ImageFormat.JPEG : BrewShot.ImageFormat.PNG,
                        jpegOut ? jpegQuality : 0)
                    : shot.screenshotClip(
                        0, 0, captureWidth, captureHeight, scale, visionDeficiency);
                producerReceipt = ArtifactWriter.writeBytesWithReceipt(out, capture, artifactSha256);
            } else {
                if (visionDeficiency == null) {
                    producerReceipt = shot.screenshotWithReceipt(out,
                        jpegOut ? BrewShot.ImageFormat.JPEG : BrewShot.ImageFormat.PNG,
                        jpegOut ? jpegQuality : 0, artifactSha256);
                } else {
                    producerReceipt = shot.screenshotWithReceipt(out, visionDeficiency, artifactSha256);
                }
            }
            // --fail-js: assert AFTER the screenshot so failures still carry eyes.
            if (failJs != null) {
                Object ok = shot.eval("!!(" + failJs + ")");
                failJsPassed = Boolean.TRUE.equals(ok);
            }
            if (pageDiagnostics || failPageErrors || failConsoleErrors) {
                diagnosticsReceipt = PageDiagnosticsReceipt.capture(
                    shot, pageDiagnostics, failPageErrors, failConsoleErrors);
            }
            // Read while the session is open; the manifest itself is written after close.
            // elapsedMs keeps its meaning (launch to capture) and does not absorb teardown.
            captureElapsedMs = System.currentTimeMillis() - t0;
            timezoneApplied = shot.appliedTimezone();
            dprApplied = shot.appliedDevicePixelRatio();
        }
        // THE MANIFEST IS WRITTEN AFTER CLOSE (plan f5f02722), because the cleanup outcome it
        // records does not exist until close has run. Only the normal end of the block above
        // reaches this line -- every early return and every exception leaves before it -- so the
        // set of runs that publish a manifest, and the order "manifest, then the wrote line",
        // are what they were.
        if (jsonManifest != null) {
            writeManifestWithProducerReceipt(jsonManifest, input, mode, width, height, settleMs, waitJs,
                out, evalResult, failJs, failJsPassed,
                captureElapsedMs, gifSet ? gifDelayMs : null,
                jpegOut ? jpegQuality : null, diagnosticsReceipt,
                timezone, timezoneApplied,
                devicePixelRatio, dprApplied,
                visionDeficiency == null ? null : visionDeficiency.cdpValue(),
                visionDeficiency == null ? null : Boolean.TRUE,
                viewportSource, witness.settle(),
                fileAuthManifestField(headerFiles, fileHeaders, cookieFiles, fileCookies),
                producerReceipt, artifactSha256);
        }
        System.err.println("brewshot: wrote " + out);
        if (!failJsPassed) {
            System.err.println("brewshot: --fail-js assertion FAILED (output artifact still written): "
                + failJs);
            return 4;
        }
        if (diagnosticsReceipt != null && diagnosticsReceipt.exitCode() != 0) {
            System.err.println("brewshot: page diagnostics " + diagnosticsReceipt.outcome()
                + " (image and JSON evidence still written)"
                + diagnosticsReceipt.outcomeDetail());
            return diagnosticsReceipt.exitCode();
        }
        return 0;
    }

    // ---- brewshot diff (plan 84f468d0) --------------------------------------------

    /** Parse {@code brewshot verify --manifest shots.json (--check|--update)}. */
    private static int runVerify(String[] args) {
        Path manifest = null;
        VerifyPreflight.Mode mode = null;
        try {
            for (int index = 0; index < args.length; index++) {
                switch (args[index]) {
                    case "--manifest" -> {
                        if (manifest != null) {
                            return err("verify accepts exactly one --manifest");
                        }
                        manifest = Path.of(requireValue(args, ++index));
                    }
                    case "--check" -> {
                        if (mode != null) {
                            return err("verify wants exactly one of --check or --update");
                        }
                        mode = VerifyPreflight.Mode.CHECK;
                    }
                    case "--update" -> {
                        if (mode != null) {
                            return err("verify wants exactly one of --check or --update");
                        }
                        mode = VerifyPreflight.Mode.UPDATE;
                    }
                    case "-h", "--help" -> {
                        verifyUsage();
                        return 0;
                    }
                    default -> {
                        return err("unknown verify flag: " + args[index]);
                    }
                }
            }
            requireValidLimits();
        } catch (IllegalArgumentException invalid) {
            return err(invalid.getMessage());
        }
        if (manifest == null || mode == null) {
            verifyUsage();
            return 2;
        }
        return VerifyRunner.run(manifest, mode);
    }

    /**
     * One diff comparison: the unit of the LIST-OF-JOBS seam. The CLI builds exactly
     * one; a future JSON multi-shot manifest slots a whole list into
     * {@link #runDiffJobs} without reshaping (the diff gate will hammer shots —
     * amortizing setup across a 30-shot verify run is the seam's whole point).
     */
    record DiffJob(Path a, Path b, BrewShotDiff.Options options,
                   Double failOverPct, Long failPixels, Path diffOut, Path jsonOut) { }

    /** Parse `brewshot diff a.png b.png [flags]` into one job and run it. */
    private static int runDiff(String[] args) {
        java.util.List<Path> images = new java.util.ArrayList<>(2);
        int tolerance = BrewShotDiff.DEFAULT_TOLERANCE;
        boolean ignoreAntialiasing = true;   // Fix's call (brewshot #25): AA-ignore ON by default
        java.util.List<int[]> masks = new java.util.ArrayList<>();
        Double failOverPct = null;
        Long failPixels = null;
        Path diffOut = null;
        Path jsonOut = null;
        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--tolerance" -> tolerance =
                        boundedInt("--tolerance", requireValue(args, ++i), 0, 254);
                    // AA forgiveness is ON by default; --pixel-exact is the opt-OUT for
                    // byte-faithful comparisons (every ignored pixel is counted either way).
                    case "--pixel-exact" -> ignoreAntialiasing = false;
                    case "--mask" -> {
                        String[] p = requireValue(args, ++i).split(",", 5);
                        if (p.length != 4 || p[3].isEmpty()) { return err("--mask wants x,y,w,h"); }
                        masks.add(new int[] {intValue("--mask x", p[0].trim()),
                            intValue("--mask y", p[1].trim()),
                            posInt("--mask w", p[2].trim()), posInt("--mask h", p[3].trim())});
                    }
                    case "--fail-over" -> failOverPct =
                        boundedDouble("--fail-over", requireValue(args, ++i), 0, 100);
                    case "--fail-pixels" -> failPixels =
                        nonNegLong("--fail-pixels", requireValue(args, ++i));
                    case "--diff-out" -> diffOut = Path.of(requireValue(args, ++i));
                    case "--json" -> jsonOut = Path.of(requireValue(args, ++i));
                    case "-h", "--help" -> { diffUsage(); return 0; }
                    default -> {
                        if (args[i].startsWith("-")) {
                            return err("unknown diff flag: " + args[i]);
                        }
                        images.add(Path.of(args[i]));
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        }
        if (diffOut != null && !isPngOutput(diffOut)) {
            return err("--diff-out writes PNG and requires a .png output path, got: " + diffOut);
        }
        if (images.size() != 2) {
            diffUsage();
            return 2;
        }
        if (!ignoreAntialiasing) {
            // Exact means exact regardless of flag order: disabling AA forgiveness
            // while retaining the default color tolerance would still hide byte-level
            // pixel differences and contradict the option's contract.
            tolerance = 0;
        }
        BrewShotDiff.Options options;
        try {
            options = new BrewShotDiff.Options(
                tolerance, ignoreAntialiasing, java.util.List.copyOf(masks));
        } catch (IllegalArgumentException invalidOptions) {
            return err(invalidOptions.getMessage());
        }
        DiffJob job = new DiffJob(images.get(0), images.get(1), options,
            failOverPct, failPixels, diffOut, jsonOut);
        return runDiffJobs(java.util.List.of(job));
    }

    /**
     * Run diff jobs in order; the worst exit code wins. The verdict is ALWAYS printed
     * and the sidecars always written before the gate decides the exit — the exact
     * contract {@code --fail-js} honors (evidence first, verdict-as-exit second).
     * Exit: 0 clean · 4 a gate tripped (or size mismatch under any gate) · 1 an
     * image could not be read.
     */
    static int runDiffJobs(java.util.List<DiffJob> jobs) {
        // Preflight the complete batch before reading or writing any job. A
        // sidecar/heatmap must never replace another artifact or either source
        // baseline, including through normalized spellings, symlinks, or hard
        // links that Files.isSameFile can identify.
        try {
            requireDistinctDiffPaths(jobs);
        } catch (IllegalArgumentException | java.io.IOException aliasFailure) {
            return err(aliasFailure.getMessage());
        }
        // Same no-write preflight window: refuse an oversized input from its HEADER,
        // before any job decodes pixels. Batched here rather than per-job so an
        // oversized second job cannot be reached only after the first has already
        // allocated and written.
        long maxDimension;
        long maxPixels;
        try {
            // Resolve the ceilings ONCE, before any probe. A malformed ceiling is a
            // configuration error and must refuse loudly here rather than silently
            // reverting to the default mid-batch (review brewshot/242 finding 2).
            maxDimension = positiveLimitProperty(DIMENSION_LIMIT_PROPERTY, DEFAULT_MAX_DIMENSION);
            maxPixels = positiveLimitProperty(PIXELS_LIMIT_PROPERTY, DEFAULT_MAX_PIXELS);
            requireValidLimits();
        } catch (IllegalArgumentException badLimit) {
            return err(badLimit.getMessage());
        }
        // Probe EVERY input before deciding. The catch sits inside the loop, per
        // input, because an early header failure must not cancel the remaining
        // probes: review brewshot/242 finding 1 proved that a malformed first input
        // let a declared-huge LATER input reach ImageIO.read and write its sidecar,
        // defeating the whole bound. An unreadable header is not a usage error — it
        // is recorded and skipped so readImage still reports it canonically as exit 1.
        ImageTooLargeException oversized = null;
        for (DiffJob job : jobs) {
            for (Path input : java.util.List.of(job.a(), job.b())) {
                try {
                    requireImageWithinLimits(input, maxDimension, maxPixels);
                } catch (ImageTooLargeException tooLarge) {
                    if (oversized == null) {
                        oversized = tooLarge;   // first offender wins, deterministically
                    }
                } catch (java.io.IOException probeFailure) {
                    // Contained per input; keep probing the rest of the batch.
                }
            }
        }
        if (oversized != null) {
            return err(oversized.getMessage());
        }

        int worst = 0;
        for (DiffJob job : jobs) {
            java.awt.image.BufferedImage a;
            java.awt.image.BufferedImage b;
            try {
                a = readImage(job.a());
                b = readImage(job.b());
            } catch (java.io.IOException e) {
                System.err.println("brewshot: " + e.getMessage());
                worst = Math.max(worst, 1);
                continue;
            }
            BrewShotDiff.Verdict verdict = BrewShotDiff.diff(a, b, job.options());
            boolean gated = job.failOverPct() != null || job.failPixels() != null;
            // A size mismatch IS a change: any gate treats it as exceeded. Ungated it
            // stays informational (verdict printed, exit 0) — diff is a primitive, the
            // caller decides what blocks.
            boolean exceeded =
                (verdict.sizeMismatch() && gated)
                || (job.failOverPct() != null && !verdict.sizeMismatch()
                    && verdict.pctChanged() > job.failOverPct())
                || (job.failPixels() != null && !verdict.sizeMismatch()
                    && verdict.changedPixels() > job.failPixels());
            System.out.println(verdict.prose());
            // F1 (consumer review brewshot #45): the JSON sidecar is the MACHINE artifact —
            // write it FIRST, and in its own try, so a heatmap IO failure can never suppress
            // it (each artifact fails independently; the verdict line above always printed).
            if (job.jsonOut() != null) {
                try {
                    ArtifactWriter.writeString(job.jsonOut(),
                        BrewShotDiff.toJson(verdict, job.failOverPct(), job.failPixels(), exceeded),
                        StandardCharsets.UTF_8);
                    System.err.println("brewshot: wrote " + job.jsonOut());
                } catch (java.io.IOException e) {
                    System.err.println("brewshot: failed writing json sidecar: " + e.getMessage());
                    worst = Math.max(worst, 1);
                }
            }
            if (job.diffOut() != null && !verdict.sizeMismatch()) {
                try {
                    ArtifactWriter.write(job.diffOut(), temporary -> {
                        boolean written = javax.imageio.ImageIO.write(
                            BrewShotDiff.heatmap(a, b, job.options()),
                            "png", temporary.toFile());
                        if (!written) {
                            throw new java.io.IOException("no PNG writer available");
                        }
                    });
                    System.err.println("brewshot: wrote " + job.diffOut());
                } catch (java.io.IOException e) {
                    System.err.println("brewshot: failed writing diff heatmap: " + e.getMessage());
                    worst = Math.max(worst, 1);
                }
            }
            if (exceeded) {
                System.err.println("brewshot: diff gate FAILED (verdict still written above)"
                    + (verdict.sizeMismatch() ? " — size mismatch" : ""));
                worst = Math.max(worst, 4);
            }
        }
        return worst;
    }

    /** A diff input whose DECLARED dimensions blow a configured ceiling (usage error, exit 2). */
    private static final class ImageTooLargeException extends Exception {
        ImageTooLargeException(String message) { super(message); }
    }

    static final String DIMENSION_LIMIT_PROPERTY = "brewshot.maxImageDimension";
    static final String PIXELS_LIMIT_PROPERTY = "brewshot.maxImagePixels";

    /** Max px per axis for a diff input; override -Dbrewshot.maxImageDimension=N. */
    private static final long DEFAULT_MAX_DIMENSION = 16_384L;

    /** Max total area (w*h) for a diff input; override -Dbrewshot.maxImagePixels=N. */
    private static final long DEFAULT_MAX_PIXELS = 67_108_864L;

    /**
     * Read a safety ceiling STRICTLY: absent means the default, but anything present
     * must be a positive integer.
     *
     * <p>{@link Long#getLong(String, long)} returns the fallback for a MALFORMED value
     * exactly as it does for a missing one, which makes a typo indistinguishable from
     * absence — an operator who sets {@code -Dbrewshot.maxImageDimension=8l92} believes
     * a custom ceiling is active while the default silently applies. That is fail-open
     * configuration on a safety boundary (review brewshot/242 finding 2), so a present
     * value that is malformed, zero, or negative is a named refusal instead.
     *
     * <p>Read fresh per call rather than cached, so a late {@code System.setProperty}
     * takes effect.
     */
    private static long positiveLimitProperty(String name, long fallback) {
        String raw = System.getProperty(name);
        if (raw == null) {
            return fallback;
        }
        String trimmed = raw.trim();
        long parsed;
        try {
            parsed = Long.parseLong(trimmed);
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException(
                name + " must be a positive whole number, got: " + raw
                    + " — remove it to use the default (" + fallback + ")");
        }
        if (parsed <= 0) {
            throw new IllegalArgumentException(
                name + " must be greater than 0, got: " + parsed
                    + " — remove it to use the default (" + fallback + ")");
        }
        return parsed;
    }

    /**
     * Refuse an oversized diff INPUT from its header, BEFORE the full decode.
     *
     * <p>{@link javax.imageio.ImageIO#read} allocates a {@code w*h} raster as its first
     * act, so by the time a decompression-bomb-scale PNG fails it has already tried to
     * take the memory — a 100000x100000 declared image asks for 40 GB from a 26-byte
     * file. This reads only {@code getWidth(0)}/{@code getHeight(0)} off an
     * {@link javax.imageio.ImageReader}, which parses the header and decodes no pixels,
     * so the refusal costs nothing.
     *
     * <p>The ceilings are RESOLVED ONCE PER BATCH by the caller and passed in, so every
     * input in one run is judged against the same values and a malformed ceiling refuses
     * before any probe rather than mid-batch. They are still read fresh per RUN rather
     * than cached in a static, so a caller (or test) that sets the property late sees the
     * new value on the next invocation. The comparison is strictly {@code >}: an
     * exactly-at-limit input is accepted.
     *
     * <p>Deliberately NOT this method's job: deciding that a file is not an image. When
     * no reader is registered, or the stream cannot be opened, it returns quietly and
     * leaves {@link #readImage} to report it canonically as exit 1 — so this guard can
     * only ever turn a would-be decode into a usage refusal, never change the "not an
     * image" path.
     */
    private static void requireImageWithinLimits(Path p, long maxDimension, long maxPixels)
            throws ImageTooLargeException, java.io.IOException {
        try (javax.imageio.stream.ImageInputStream stream =
                 javax.imageio.ImageIO.createImageInputStream(p.toFile())) {
            if (stream == null) {
                return;
            }
            java.util.Iterator<javax.imageio.ImageReader> readers =
                javax.imageio.ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) {
                return;
            }
            javax.imageio.ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                long width = reader.getWidth(0);
                long height = reader.getHeight(0);
                if (width > maxDimension || height > maxDimension) {
                    throw new ImageTooLargeException(p + ": " + width + "x" + height
                        + " exceeds the per-axis limit brewshot.maxImageDimension="
                        + maxDimension + " px — raise it with -Dbrewshot.maxImageDimension=N");
                }
                // Both operands are already <= maxDimension (16384 by default), so the
                // product cannot overflow a long even at the widest accepted input.
                if (width * height > maxPixels) {
                    throw new ImageTooLargeException(p + ": " + width + "x" + height + " = "
                        + (width * height) + " px exceeds the area limit brewshot.maxImagePixels="
                        + maxPixels + " — raise it with -Dbrewshot.maxImagePixels=N");
                }
            } finally {
                reader.dispose();
            }
        }
    }

    private static java.awt.image.BufferedImage readImage(Path p) throws java.io.IOException {
        java.awt.image.BufferedImage img;
        try {
            img = javax.imageio.ImageIO.read(p.toFile());
        } catch (java.io.IOException e) {
            throw new java.io.IOException("cannot read image " + p + ": " + e.getMessage(), e);
        }
        if (img == null) {
            throw new java.io.IOException("not a decodable image: " + p);
        }
        return img;
    }

    private static void diffUsage() {
        System.err.println("""
            brewshot diff — compare two PNGs into a citable textual verdict

            usage: brewshot diff a.png b.png [--tolerance N] [--pixel-exact]
                                 [--mask x,y,w,h]... [--fail-over PCT] [--fail-pixels N]
                                 [--diff-out diff.png] [--json verdict.json]

              --tolerance    per-channel delta floor, 0-254; at/below never
                             counts                                      (default 16)
              --pixel-exact  byte-faithful comparison: force tolerance 0 and disable
                             default anti-aliasing forgiveness (whatever forgiveness
                             ignores is counted and printed in ordinary verdicts)
              --mask         exclude a region on both images (dynamic content —
                             clocks, spinners); repeatable
              --fail-over    exit 4 when changed%% exceeds PCT, 0-100
                             (verdict still written)
              --fail-pixels  exit 4 when changed pixels exceed N (verdict still written)
              --diff-out     write a heatmap PNG (base dimmed, changes magenta)
              --json         write the machine-readable verdict sidecar

            A size mismatch renders an explicit sizeMismatch verdict (never a crash);
            under any --fail-* gate it exits 4. Uses ImageIO (JVM/jar path — the same
            caveat as GIF recording; not the macOS native binary).

            Inputs are size-checked from their header BEFORE any decode and refused
            with exit 2 if over: -Dbrewshot.maxImageDimension (default 16384 px per
            axis) and -Dbrewshot.maxImagePixels (default 67108864 total). Both bounds
            are inclusive; raise either when you genuinely have a larger image.""");
    }

    /** The machine-readable sidecar CI/agent wrappers want beside the PNG. */
    static void writeManifest(Path manifest, String input, String mode,
            int width, int height, long settleMs, String waitJs, Path out,
            Object evalResult, String failJs, boolean failJsPassed, long elapsedMs,
            Integer requestedGifDelayMs, Integer jpegQuality)
            throws java.io.IOException {
        writeManifest(manifest, input, mode, width, height, settleMs, waitJs, out,
            evalResult, failJs, failJsPassed, elapsedMs, requestedGifDelayMs, jpegQuality,
            null, null, null);
    }

    /** The opt-in overload: a null receipt preserves the legacy manifest byte shape. */
    static void writeManifest(Path manifest, String input, String mode,
            int width, int height, long settleMs, String waitJs, Path out,
            Object evalResult, String failJs, boolean failJsPassed, long elapsedMs,
            Integer requestedGifDelayMs, Integer jpegQuality,
            PageDiagnosticsReceipt diagnostics)
            throws java.io.IOException {
        writeManifest(manifest, input, mode, width, height, settleMs, waitJs, out,
            evalResult, failJs, failJsPassed, elapsedMs, requestedGifDelayMs, jpegQuality,
            diagnostics, null, null);
    }

    /** Timezone-aware opt-in overload; both nulls preserve the legacy byte shape. */
    static void writeManifest(Path manifest, String input, String mode,
            int width, int height, long settleMs, String waitJs, Path out,
            Object evalResult, String failJs, boolean failJsPassed, long elapsedMs,
            Integer requestedGifDelayMs, Integer jpegQuality,
            PageDiagnosticsReceipt diagnostics, String timezoneRequested,
            String timezoneApplied)
            throws java.io.IOException {
        writeManifest(manifest, input, mode, width, height, settleMs, waitJs, out,
            evalResult, failJs, failJsPassed, elapsedMs, requestedGifDelayMs, jpegQuality,
            diagnostics, timezoneRequested, timezoneApplied, null, null);
    }

    /** DPR-aware opt-in overload; null DPR values preserve the legacy byte shape. */
    static void writeManifest(Path manifest, String input, String mode,
            int width, int height, long settleMs, String waitJs, Path out,
            Object evalResult, String failJs, boolean failJsPassed, long elapsedMs,
            Integer requestedGifDelayMs, Integer jpegQuality,
            PageDiagnosticsReceipt diagnostics, String timezoneRequested,
            String timezoneApplied, Integer dprRequested, Integer dprApplied)
            throws java.io.IOException {
        writeManifest(manifest, input, mode, width, height, settleMs, waitJs, out,
            evalResult, failJs, failJsPassed, elapsedMs, requestedGifDelayMs, jpegQuality,
            diagnostics, timezoneRequested, timezoneApplied, dprRequested, dprApplied,
            null, null);
    }

    /** Vision-preview-aware opt-in overload; null values preserve the legacy byte shape. */
    static void writeManifest(Path manifest, String input, String mode,
            int width, int height, long settleMs, String waitJs, Path out,
            Object evalResult, String failJs, boolean failJsPassed, long elapsedMs,
            Integer requestedGifDelayMs, Integer jpegQuality,
            PageDiagnosticsReceipt diagnostics, String timezoneRequested,
            String timezoneApplied, Integer dprRequested, Integer dprApplied,
            String visionDeficiencyRequested, Boolean visionCommandAccepted)
            throws java.io.IOException {
        writeManifest(manifest, input, mode, width, height, settleMs, waitJs, out,
            evalResult, failJs, failJsPassed, elapsedMs, requestedGifDelayMs, jpegQuality,
            diagnostics, timezoneRequested, timezoneApplied, dprRequested, dprApplied,
            visionDeficiencyRequested, visionCommandAccepted, null);
    }

    /**
     * Viewport-source-aware overload. {@code viewportSource} is non-null only when the
     * viewport was chosen for a local .svg without an explicit {@code --size WxH}; null
     * preserves the legacy byte shape. No cleanup outcome: the key is omitted.
     */
    static void writeManifest(Path manifest, String input, String mode,
            int width, int height, long settleMs, String waitJs, Path out,
            Object evalResult, String failJs, boolean failJsPassed, long elapsedMs,
            Integer requestedGifDelayMs, Integer jpegQuality,
            PageDiagnosticsReceipt diagnostics, String timezoneRequested,
            String timezoneApplied, Integer dprRequested, Integer dprApplied,
            String visionDeficiencyRequested, Boolean visionCommandAccepted,
            String viewportSource)
            throws java.io.IOException {
        writeManifest(manifest, input, mode, width, height, settleMs, waitJs, out,
            evalResult, failJs, failJsPassed, elapsedMs, requestedGifDelayMs, jpegQuality,
            diagnostics, timezoneRequested, timezoneApplied, dprRequested, dprApplied,
            visionDeficiencyRequested, visionCommandAccepted, viewportSource, null);
    }

    /**
     * Cleanup-aware overload (plan f5f02722), and the one every other overload ends in. The CLI
     * always passes the session's outcome, so a capture manifest always carries {@code cleanup};
     * a null outcome omits the key and keeps the earlier byte shape for callers of the overloads
     * above. {@code viewportSource} as in the overload above. No file auth: the key is omitted.
     */
    static void writeManifest(Path manifest, String input, String mode,
            int width, int height, long settleMs, String waitJs, Path out,
            Object evalResult, String failJs, boolean failJsPassed, long elapsedMs,
            Integer requestedGifDelayMs, Integer jpegQuality,
            PageDiagnosticsReceipt diagnostics, String timezoneRequested,
            String timezoneApplied, Integer dprRequested, Integer dprApplied,
            String visionDeficiencyRequested, Boolean visionCommandAccepted,
            String viewportSource, CleanupOutcome cleanup)
            throws java.io.IOException {
        writeManifest(manifest, input, mode, width, height, settleMs, waitJs, out,
            evalResult, failJs, failJsPassed, elapsedMs, requestedGifDelayMs, jpegQuality,
            diagnostics, timezoneRequested, timezoneApplied, dprRequested, dprApplied,
            visionDeficiencyRequested, visionCommandAccepted, viewportSource, cleanup, null);
    }

    /**
     * File-auth-aware overload (plan 728a0dfd), and the one every other overload ends in.
     * {@code fileAuth} is {@link #fileAuthManifestField}'s record of where auth came from, with
     * every value already replaced by {@link AuthFile#REDACTED}; null (no --header-file and no
     * --cookie-file) omits the key and keeps the earlier byte shape.
     */
    static void writeManifest(Path manifest, String input, String mode,
            int width, int height, long settleMs, String waitJs, Path out,
            Object evalResult, String failJs, boolean failJsPassed, long elapsedMs,
            Integer requestedGifDelayMs, Integer jpegQuality,
            PageDiagnosticsReceipt diagnostics, String timezoneRequested,
            String timezoneApplied, Integer dprRequested, Integer dprApplied,
            String visionDeficiencyRequested, Boolean visionCommandAccepted,
            String viewportSource, CleanupOutcome cleanup,
            java.util.Map<String, Object> fileAuth)
            throws java.io.IOException {
        writeManifestWithProducerReceipt(manifest, input, mode, width, height, settleMs, waitJs,
            out, evalResult, failJs, failJsPassed, elapsedMs, requestedGifDelayMs, jpegQuality,
            diagnostics, timezoneRequested, timezoneApplied, dprRequested, dprApplied,
            visionDeficiencyRequested, visionCommandAccepted, viewportSource, cleanup, fileAuth, null);
    }

    static void writeManifestWithProducerReceipt(Path manifest, String input, String mode,
            int width, int height, long settleMs, String waitJs, Path out,
            Object evalResult, String failJs, boolean failJsPassed, long elapsedMs,
            Integer requestedGifDelayMs, Integer jpegQuality,
            PageDiagnosticsReceipt diagnostics, String timezoneRequested,
            String timezoneApplied, Integer dprRequested, Integer dprApplied,
            String visionDeficiencyRequested, Boolean visionCommandAccepted,
            String viewportSource, CleanupOutcome cleanup,
            java.util.Map<String, Object> fileAuth, ArtifactWriter.ProducerReceipt producerReceipt)
            throws java.io.IOException {
        writeManifestWithProducerReceipt(manifest, input, mode, width, height, settleMs, waitJs,
            out, evalResult, failJs, failJsPassed, elapsedMs, requestedGifDelayMs, jpegQuality,
            diagnostics, timezoneRequested, timezoneApplied, dprRequested, dprApplied,
            visionDeficiencyRequested, visionCommandAccepted, viewportSource, cleanup,
            fileAuth, producerReceipt, false);
    }

    /** Capture calls this after close; a missed receipt must not silently publish legacy JSON. */
    static void writeManifestWithProducerReceipt(Path manifest, String input, String mode,
            int width, int height, long settleMs, String waitJs, Path out,
            Object evalResult, String failJs, boolean failJsPassed, long elapsedMs,
            Integer requestedGifDelayMs, Integer jpegQuality,
            PageDiagnosticsReceipt diagnostics, String timezoneRequested,
            String timezoneApplied, Integer dprRequested, Integer dprApplied,
            String visionDeficiencyRequested, Boolean visionCommandAccepted,
            String viewportSource, CleanupOutcome cleanup,
            java.util.Map<String, Object> fileAuth, ArtifactWriter.ProducerReceipt producerReceipt,
            boolean receiptRequired) throws java.io.IOException {
        if (receiptRequired && producerReceipt == null) {
            throw new java.io.IOException("capture completed without the required producer receipt");
        }
        java.util.Map<String, Object> fields = new java.util.LinkedHashMap<>();
        fields.put("input", input);
        fields.put("mode", mode);
        fields.put("viewport", width + "x" + height);
        if (viewportSource != null) {
            fields.put("viewportSource", viewportSource);
        }
        fields.put("settleMs", settleMs);
        fields.put("waitJs", waitJs);
        fields.put("out", out.toString());
        fields.put("outBytes", producerReceipt == null ? Files.size(out) : producerReceipt.outBytes());
        if (producerReceipt != null) {
            fields.put("outSha256", producerReceipt.outSha256());
            fields.put("outSha256Provenance", "capture-time-producer");
        }
        fields.put("eval", evalResult);
        fields.put("failJs", failJs);
        fields.put("failJsPassed", failJsPassed);
        fields.put("elapsedMs", elapsedMs);
        if (requestedGifDelayMs != null) {
            fields.put("gifDelayMsRequested", requestedGifDelayMs);
            fields.put("gifDelayMsEncoded",
                BrewShot.effectiveGifDelayMs(requestedGifDelayMs));
        }
        if (jpegQuality != null) {
            fields.put("jpegQuality", jpegQuality);
        }
        if (diagnostics != null) {
            fields.put("pageDiagnostics", diagnostics.toJson());
        }
        if (timezoneRequested != null) {
            java.util.Map<String, Object> timezone = new java.util.LinkedHashMap<>();
            timezone.put("requested", timezoneRequested);
            timezone.put("applied", timezoneApplied);
            fields.put("timezone", timezone);
        }
        if (dprRequested != null) {
            java.util.Map<String, Object> dpr = new java.util.LinkedHashMap<>();
            dpr.put("requested", dprRequested);
            dpr.put("applied", dprApplied);
            fields.put("dpr", dpr);
        }
        if (visionDeficiencyRequested != null) {
            java.util.Map<String, Object> preview = new java.util.LinkedHashMap<>();
            preview.put("kind", "emulated-preview");
            preview.put("requested", visionDeficiencyRequested);
            preview.put("commandAccepted", visionCommandAccepted);
            fields.put("visionDeficiency", preview);
        }
        if (cleanup != null) {
            fields.put("cleanup", cleanup.toJson());
        }
        if (fileAuth != null) {
            fields.put("auth", fileAuth);
        }
        fields.put("brewshot", BrewShot.VERSION);
        ArtifactWriter.writePrivateString(
            manifest, MiniJson.stringifyPretty(fields) + "\n", StandardCharsets.UTF_8);
    }

    /**
     * The manifest's record of file-sourced auth (plan 728a0dfd): the file paths, the header
     * and cookie NAMES, and {@link AuthFile#REDACTED} where each value would be. A cookie's
     * domain is left out as well (see {@link AuthFile#parseCookies}). Null when no auth file
     * was given, so the key is absent from every manifest that used none.
     */
    static java.util.Map<String, Object> fileAuthManifestField(
            java.util.List<Path> headerFiles, java.util.List<AuthFile.Header> fileHeaders,
            java.util.List<Path> cookieFiles, java.util.List<AuthFile.Cookie> fileCookies) {
        if (headerFiles.isEmpty() && cookieFiles.isEmpty()) { return null; }
        java.util.Map<String, Object> auth = new java.util.LinkedHashMap<>();
        if (!headerFiles.isEmpty()) {
            auth.put("headerFiles", headerFiles.stream().map(Path::toString).toList());
            java.util.List<Object> names = new java.util.ArrayList<>();
            for (AuthFile.Header header : fileHeaders) {
                java.util.Map<String, Object> entry = new java.util.LinkedHashMap<>();
                entry.put("name", header.name());
                entry.put("value", AuthFile.REDACTED);
                names.add(entry);
            }
            auth.put("headers", names);
        }
        if (!cookieFiles.isEmpty()) {
            auth.put("cookieFiles", cookieFiles.stream().map(Path::toString).toList());
            java.util.List<Object> names = new java.util.ArrayList<>();
            for (AuthFile.Cookie cookie : fileCookies) {
                java.util.Map<String, Object> entry = new java.util.LinkedHashMap<>();
                entry.put("name", cookie.name());
                entry.put("value", AuthFile.REDACTED);
                names.add(entry);
            }
            auth.put("cookies", names);
        }
        return auth;
    }

    /**
     * Hand file-sourced auth to the session (plan 728a0dfd). A failure here is re-thrown with
     * NO cause and no library detail: the library's messages name a cookie's domain, and the
     * browser's error for a refused header may quote what it refused, either of which can be a
     * value from the file. The flag, the entry's name and the failure's type are kept.
     */
    static void applyFileAuth(BrewShot shot, java.util.List<AuthFile.Header> fileHeaders,
            java.util.List<AuthFile.Cookie> fileCookies) {
        for (AuthFile.Header header : fileHeaders) {
            try {
                shot.header(header.name(), header.value());
            } catch (RuntimeException failure) {
                throw new IllegalStateException("applying header '" + header.name()
                    + "' from --header-file failed (" + failure.getClass().getSimpleName()
                    + "; detail withheld because it may quote the value)");
            }
        }
        for (AuthFile.Cookie cookie : fileCookies) {
            try {
                shot.cookie(cookie.name(), cookie.value(), cookie.domain());
            } catch (RuntimeException failure) {
                throw new IllegalStateException("applying cookie '" + cookie.name()
                    + "' from --cookie-file failed (" + failure.getClass().getSimpleName()
                    + "; detail withheld because it may quote the value)");
            }
        }
    }

    /**
     * One bounded snapshot of the two library logs after capture and before manifest
     * publication. The library's historical {@code errors()} list intentionally contains both
     * {@code console.error} and uncaught page exceptions; the stable prefixes written at the CDP
     * seam let the two opt-in gates classify that one bounded source without introducing a
     * second accumulator or claiming a cross-stream total order.
     */
    record PageDiagnosticsReceipt(
            java.util.List<String> console,
            long consoleDropped,
            java.util.List<String> errors,
            long errorsDropped,
            BrewShot.IngressLoss ingressLoss,
            boolean includeText,
            boolean failPageErrors,
            boolean failConsoleErrors) {

        PageDiagnosticsReceipt {
            console = java.util.List.copyOf(console);
            errors = java.util.List.copyOf(errors);
            if (consoleDropped < 0 || errorsDropped < 0) {
                throw new IllegalArgumentException("diagnostics drop counters must be non-negative");
            }
        }

        static PageDiagnosticsReceipt capture(BrewShot shot, boolean includeText,
                boolean failPageErrors, boolean failConsoleErrors) {
            BrewShot.DiagnosticsSnapshot snapshot = shot.diagnosticsSnapshot();
            return new PageDiagnosticsReceipt(
                snapshot.console(), snapshot.consoleDropped(),
                snapshot.errors(), snapshot.errorsDropped(),
                snapshot.ingressLoss(), includeText, failPageErrors, failConsoleErrors);
        }

        private long pageErrorCount() {
            return errors.stream().filter(e -> e.startsWith("uncaught: ")).count();
        }

        private long consoleErrorCount() {
            return errors.stream().filter(e -> e.startsWith("console.error: ")).count();
        }

        private String pageGateStatus() {
            return gateStatus(failPageErrors, pageErrorCount());
        }

        private String consoleGateStatus() {
            return gateStatus(failConsoleErrors, consoleErrorCount());
        }

        private String gateStatus(boolean requested, long observed) {
            if (!requested) return "not-requested";
            if (observed > 0) return "failed";
            return errorsComplete() ? "passed" : "inconclusive";
        }

        private boolean errorsComplete() {
            return errorsDropped == 0 && !ingressLoss.hasLoss();
        }

        private boolean complete() {
            return consoleDropped == 0 && errorsComplete();
        }

        String outcome() {
            if ("failed".equals(pageGateStatus()) || "failed".equals(consoleGateStatus())) {
                return "failed";
            }
            if ("inconclusive".equals(pageGateStatus())
                    || "inconclusive".equals(consoleGateStatus())
                    || (includeText && !complete())) {
                return "inconclusive";
            }
            return (failPageErrors || failConsoleErrors) ? "passed" : "complete";
        }

        int exitCode() {
            return switch (outcome()) {
                case "failed" -> 4;
                case "inconclusive" -> 5;
                default -> 0;
            };
        }

        String outcomeDetail() {
            java.util.List<String> names = new java.util.ArrayList<>();
            if ("failed".equals(pageGateStatus())) names.add("--fail-page-errors");
            if ("failed".equals(consoleGateStatus())) names.add("--fail-console-errors");
            if ("inconclusive".equals(pageGateStatus())) names.add("--fail-page-errors incomplete");
            if ("inconclusive".equals(consoleGateStatus())) names.add("--fail-console-errors incomplete");
            if (names.isEmpty() && "inconclusive".equals(outcome())) {
                names.add("raw capture incomplete");
            }
            return names.isEmpty() ? "" : ": " + String.join(", ", names);
        }

        java.util.Map<String, Object> toJson() {
            java.util.Map<String, Object> root = new java.util.LinkedHashMap<>();
            root.put("consoleCount", console.size());
            root.put("consoleDropped", consoleDropped);
            root.put("consoleComplete", consoleDropped == 0 && !ingressLoss.hasLoss());
            root.put("errorsCount", errors.size());
            root.put("errorsDropped", errorsDropped);
            root.put("errorsComplete", errorsComplete());
            root.put("inboxDropped", ingressLoss.inboxDropped());
            root.put("inboxCountDropped", ingressLoss.inboxCountDropped());
            root.put("inboxByteDropped", ingressLoss.inboxByteDropped());
            root.put("oversizedDropped", ingressLoss.oversizedDropped());
            root.put("oversizedDroppedBytes", ingressLoss.oversizedDroppedBytes());
            root.put("complete", complete());
            root.put("pageErrorCount", pageErrorCount());
            root.put("consoleErrorCount", consoleErrorCount());
            if (includeText) {
                root.put("console", console);
                root.put("errors", errors);
            }

            java.util.Map<String, Object> gate = new java.util.LinkedHashMap<>();
            gate.put("pageErrors", pageGateStatus());
            gate.put("consoleErrors", consoleGateStatus());
            gate.put("outcome", outcome());
            java.util.List<String> tripped = new java.util.ArrayList<>();
            if ("failed".equals(pageGateStatus())) tripped.add("page-errors");
            if ("failed".equals(consoleGateStatus())) tripped.add("console-errors");
            java.util.List<String> inconclusive = new java.util.ArrayList<>();
            if ("inconclusive".equals(pageGateStatus())) inconclusive.add("page-errors");
            if ("inconclusive".equals(consoleGateStatus())) inconclusive.add("console-errors");
            gate.put("tripped", tripped);
            gate.put("inconclusive", inconclusive);
            root.put("gate", gate);
            return root;
        }
    }

    private static int posInt(String flag, String v) {
        int value;
        try { value = Integer.parseInt(v); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(flag + " wants a number, got: " + v); }
        return Validation.positiveInt(flag, value);
    }

    private static long posLong(String flag, String v) {
        long value;
        try { value = Long.parseLong(v); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(flag + " wants a number (ms), got: " + v); }
        return Validation.positiveLong(flag, value);
    }

    private static long nonNegLong(String flag, String v) {
        long value;
        try { value = Long.parseLong(v); }
        catch (NumberFormatException e) {
            throw new IllegalArgumentException(flag + " wants a number, got: " + v);
        }
        return Validation.nonNegativeLong(flag, value);
    }

    private static int intValue(String flag, String v) {
        try { return Integer.parseInt(v); }
        catch (NumberFormatException e) {
            throw new IllegalArgumentException(flag + " wants an integer, got: " + v);
        }
    }

    private static int boundedInt(String flag, String v, int min, int max) {
        int value = intValue(flag, v);
        return Validation.intRange(flag, value, min, max);
    }

    private static double posDouble(String flag, String v) {
        double d;
        try { d = Double.parseDouble(v); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(flag + " wants a number, got: " + v); }
        return Validation.positiveFinite(flag, d);
    }

    private static double nonNegDouble(String flag, String v) {
        double d;
        try { d = Double.parseDouble(v); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(flag + " wants a number, got: " + v); }
        return Validation.nonNegativeFinite(flag, d);
    }

    private static double boundedDouble(String flag, String v, double min, double max) {
        double d;
        try { d = Double.parseDouble(v); }
        catch (NumberFormatException e) {
            throw new IllegalArgumentException(flag + " wants a number, got: " + v);
        }
        return Validation.finiteRange(flag, d, min, max);
    }

    /** Resolve the local path for the alias check. Chrome still receives the original URL. */
    private static Path localFileUriPath(String input) {
        if (!input.startsWith("file://")) {
            return null;
        }
        // Match the browser's handling of whitespace for the path comparison.
        // Query and fragment can stay in the original navigation URL.
        String address = input.trim().replace("\t", "").split("[?#]", 2)[0];
        try {
            URI uri = URI.create(address.replace(" ", "%20"));
            String authority = uri.getAuthority();
            String rawPath = uri.getRawPath();
            if (authority != null && !"localhost".equalsIgnoreCase(authority)) {
                if (!authority.matches("[A-Za-z]:")) {
                    return null;
                }
                // A file URL can put a Windows drive letter where a host normally goes.
                rawPath = "/" + authority + rawPath;
            }
            return Path.of(URI.create("file://" + rawPath));
        } catch (IllegalArgumentException invalidPath) {
            throw new IllegalArgumentException(
                "file URI input must use an absolute file URL with an escaped path");
        }
    }

    private static void requireDistinctPaths(
            String firstRole, Path first, String secondRole, Path second)
            throws java.io.IOException {
        if (first == null || second == null) {
            return;
        }
        if (pathsAlias(first, second)) {
            throw new IllegalArgumentException(
                firstRole + " and " + secondRole
                    + " must name different files, but both resolve to " + first);
        }
    }

    /**
     * Every brewshot.* limit; a bad one is a usage error. Asked when the command line has been read, so
     * after the files that it names for scripts, headers and cookies, and before a browser is looked for
     * or an output is written.
     */
    private static void requireValidLimits() {
        BrewShot.requireValidLimits();
        GifWriter.requireValidLimits();
    }

    private record NamedPath(String role, Path path) { }

    /**
     * Compare the entire future batch, not only one job at a time: an early
     * job's output cannot overwrite a later baseline before that job reads it,
     * and no two sidecars/heatmaps may overwrite each other.
     */
    private static void requireDistinctDiffPaths(java.util.List<DiffJob> jobs)
            throws java.io.IOException {
        java.util.List<NamedPath> outputs = new java.util.ArrayList<>();
        java.util.List<NamedPath> inputs = new java.util.ArrayList<>();
        for (int index = 0; index < jobs.size(); index++) {
            DiffJob job = jobs.get(index);
            String prefix = "diff job " + (index + 1) + " ";
            inputs.add(new NamedPath(prefix + "first input", job.a()));
            inputs.add(new NamedPath(prefix + "second input", job.b()));
            if (job.jsonOut() != null) {
                outputs.add(new NamedPath(prefix + "--json", job.jsonOut()));
            }
            if (job.diffOut() != null) {
                outputs.add(new NamedPath(prefix + "--diff-out", job.diffOut()));
            }
        }
        for (int first = 0; first < outputs.size(); first++) {
            for (int second = first + 1; second < outputs.size(); second++) {
                NamedPath a = outputs.get(first);
                NamedPath b = outputs.get(second);
                requireDistinctPaths(a.role(), a.path(), b.role(), b.path());
            }
        }
        for (NamedPath output : outputs) {
            for (NamedPath input : inputs) {
                requireDistinctPaths(
                    output.role(), output.path(), input.role(), input.path());
            }
        }
    }

    /**
     * Lexical normalization covers paths that do not exist yet; isSameFile
     * additionally catches existing symlink and hard-link aliases. When either
     * target is absent, reject normalized case-fold collisions conservatively:
     * Java has no portable read-only per-mount case-sensitivity query, and a
     * live probe would itself write during the no-write preflight.
     */
    static boolean pathsAlias(Path first, Path second) throws java.io.IOException {
        Path identityFirst = ArtifactWriter.outputIdentity(first);
        Path identitySecond = ArtifactWriter.outputIdentity(second);
        if (identityFirst.equals(identitySecond)) {
            return true;
        }
        boolean firstExists = Files.exists(identityFirst);
        boolean secondExists = Files.exists(identitySecond);
        if (firstExists && secondExists) {
            return Files.isSameFile(identityFirst, identitySecond);
        }
        return foldedAbsentPath(identityFirst).equals(foldedAbsentPath(identitySecond));
    }

    /**
     * A deliberately broad Unicode fold for absent-path fail-closed identity.
     * NFKC catches canonically/compatibly equivalent spellings; upper-then-lower
     * also folds multi-character mappings such as sharp-s.
     */
    private static String foldedAbsentPath(Path path) {
        String normalized =
            Normalizer.normalize(path.toString(), Normalizer.Form.NFKC);
        String folded =
            normalized.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
        return Normalizer.normalize(folded, Normalizer.Form.NFKC);
    }

    /** Validate a flag value against a fixed allowed set; throws (usage error, exit 2) otherwise. */
    private static String requireOneOf(String flag, String v, String... allowed) {
        for (String a : allowed) {
            if (a.equals(v)) { return v; }
        }
        throw new IllegalArgumentException(
            flag + " wants one of " + String.join("|", allowed) + ", got: " + v);
    }

    private static String requireValue(String[] args, int i) {
        if (i >= args.length) {
            throw new IllegalArgumentException("flag " + args[i - 1] + " wants a value");
        }
        return args[i];
    }

    /** A viewport chosen for a local .svg, with the stderr line that says where it came from. */
    record Viewport(int width, int height, String source, String notice) { }

    /** Receipt spelling for "the SVG's size was not determined, the default was used". */
    static final String VIEWPORT_SOURCE_DEFAULT_FALLBACK = "default-fallback";

    /** Whether an input path names an SVG file: a {@code .svg} extension, case-insensitive. */
    static boolean isSvgInput(String input) {
        return input.toLowerCase(Locale.ROOT).endsWith(".svg");
    }

    /**
     * The viewport for a run WITHOUT an explicit {@code --size WxH} (plan 982dcab9).
     * Package-private and Chrome-free so the whole decision is unit-testable.
     *
     * <ul>
     *   <li>Input is not a local {@code .svg} file: {@code null} (keep the default), unless
     *       {@code --size auto} was asked for, which is refused by name: there is no file to
     *       read a size from.</li>
     *   <li>The SVG states a size: that size and the rule that produced it.</li>
     *   <li>It does not: under {@code --size auto} a named refusal (the caller asked for a
     *       size that cannot be delivered); with no {@code --size} at all the default
     *       viewport, with a notice that says so and why. Never a silent default.</li>
     * </ul>
     *
     * @throws IllegalArgumentException a usage refusal (exit 2) under {@code --size auto}
     */
    static Viewport resolveAutoViewport(boolean sizeAuto, String mode, String input) {
        boolean svgFile = mode.equals("file") && isSvgInput(input);
        if (!svgFile) {
            if (sizeAuto) {
                throw new IllegalArgumentException("--size auto reads the size from a local "
                    + ".svg file, and the input is "
                    + (mode.equals("stdin") ? "stdin" : mode.equals("url") ? "a URL: " + input
                        : "not an .svg file: " + input)
                    + " - pass --size WxH instead");
            }
            return null;
        }
        String reason;
        try {
            SvgIntrinsicSize.Size size = SvgIntrinsicSize.read(Path.of(input));
            return new Viewport(size.width(), size.height(), size.source().label(),
                "viewport " + size.width() + "x" + size.height() + " from "
                    + size.source().description() + " of " + input
                    + (size.styleNotRead() ? "; " + SvgIntrinsicSize.STYLE_NOT_READ : ""));
        } catch (SvgIntrinsicSize.Undetermined undetermined) {
            reason = undetermined.getMessage();
        } catch (java.io.IOException | RuntimeException unreadable) {
            reason = "the file could not be read (" + unreadable + ")";
        }
        if (sizeAuto) {
            throw new IllegalArgumentException("--size auto cannot determine the size of "
                + input + ": " + reason + " - pass --size WxH instead");
        }
        return new Viewport(DEFAULT_VIEWPORT_WIDTH, DEFAULT_VIEWPORT_HEIGHT,
            VIEWPORT_SOURCE_DEFAULT_FALLBACK,
            "SVG size not determined for " + input + ": " + reason + "; using the default "
                + DEFAULT_VIEWPORT_WIDTH + "x" + DEFAULT_VIEWPORT_HEIGHT
                + " viewport (pass --size WxH to choose)");
    }

    private static int err(String msg) {
        System.err.println("brewshot: " + msg);
        return 2;
    }

    /**
     * Whether an output path selects the PDF branch — a {@code .pdf} extension, matched
     * CASE-INSENSITIVELY. A case-sensitive compare let {@code -o out.PDF} fall through and write PNG bytes into a
     * {@code .PDF} file (Fix review, brewshot 99 F2). Package-private so the dispatch decision
     * is unit-testable without Chrome. Mirrors the codebase's only other case-normalization
     * ({@code osName().toLowerCase(Locale.ROOT)} in {@link BrewShot}).
     */
    static boolean isPdfOutput(Path out) {
        return out.toString().toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    /**
     * Whether an output path is a {@code .gif}, matched case-insensitively — the {@code --gif}
     * lane's output guard (an explicit non-.gif {@code -o} under {@code --gif} is refused, exit 2,
     * never GIF bytes under a misnamed extension). Same normalization rule as
     * {@link #isPdfOutput}; package-private so the guard is unit-testable without Chrome.
     */
    static boolean isGifOutput(Path out) {
        return out.toString().toLowerCase(Locale.ROOT).endsWith(".gif");
    }

    /**
     * Whether a still output selects Chrome's JPEG encoder. Both conventional
     * extensions are matched case-insensitively; PNG is the only other accepted
     * raster extension.
     */
    static boolean isJpegOutput(Path out) {
        String lower = out.toString().toLowerCase(Locale.ROOT);
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg");
    }

    /** Whether a still output explicitly names the lossless PNG format. */
    static boolean isPngOutput(Path out) {
        return out.toString().toLowerCase(Locale.ROOT).endsWith(".png");
    }

    private static void usage() {
        System.err.println("""
            brewshot — Java brews screenshots (headless Chrome over CDP, zero deps)

            usage: brewshot <url | file.html | file.svg | -> [-o out.png] [--size WxH|auto]
                            [--settle ms] [--eval js] [--version]

              <url>        open an address (http/https/file)
              <file.html>  open a local file
              -            read direct HTML source from stdin
              -o           output .png, .jpg/.jpeg, .pdf, or (with --gif) .gif
                           path; JPEG quality defaults to 90 (default brewshot.png)
              --size       viewport, e.g. 1440x1000   (default 1280x900), or auto.
                           A local .svg with no --size gets its own size instead:
                           the root width/height, else the viewBox; when neither
                           gives a size the default is used and stderr says why.
                           --size auto asks for that by name and refuses (exit 2)
                           instead of falling back; it needs a local .svg input
              --settle     ms to wait before shooting (default 800)
              --eval       print a JS expression's value before shooting
              --eval-file  like --eval, JS read from a UTF-8 file (max 1 MiB;
                           no shell quoting)
              --wait-js    JS predicate to poll before shooting (deterministic ready)
              --wait-timeout  ms budget for --wait-js; requires --wait-js
                              (default 10000)
              --clip-js    JS returning {x,y,w,h} page-coords: shoot just that rect
              --clip-selector  CSS selector: shoot just the first matching element's
                           box (exit 1 if nothing matches; exclusive with --clip-js)
              --scale      re-render the clip at this factor (e.g. 3 = 3x the pixels,
                           a TRUE re-raster, not an upscale); alone (no clip flag) it
                           shoots the full page box at that scale     (default 1)
              --clip-padding   CSS px of breathing room inflated around the clip rect
              --cookie     name=value[@domain] session auth  (repeatable)
              --header     'Name: value' on every request    (repeatable)
                           WARNING: a --cookie/--header value is in the process
                           arguments, visible to other local users (ps) and kept
                           in shell history; use the -file forms for credentials
              --cookie-file PATH  one name=value[@domain] per line   (repeatable)
              --header-file PATH  one 'Name: value' per line         (repeatable)
                           only the path is in argv. The file must be a regular
                           file, not a symlink, owner-only (chmod 600): a group-
                           or world-accessible file is refused (exit 2). Values
                           are never printed; --json records <from file>.
                           File entries apply AFTER inline --header/--cookie,
                           whatever the argv order (same name: the file wins).
                           SCOPE: a header (file or inline) goes on EVERY
                           request, cross-origin subresources included, so a
                           Bearer token reaches every host the page loads from;
                           use it only for trusted pages. --cookie-file is the
                           host-scoped alternative (sent per cookie rules)
              --color-scheme dark|light  force prefers-color-scheme before capture
              --media      print|screen  force the emulated media type (e.g. @media print)
              --timezone   IANA timezone ID applied by Chrome and verified from page Intl
              --dpr        page-visible device pixel ratio, integer 1-4; distinct from
                           --scale, which re-rasters the resulting capture
              --vision-deficiency
                           none|achromatopsia|deuteranopia|protanopia|tritanopia;
                           PNG still-preview only, capture-scoped and cleared afterward;
                           visual emulation, never an accessibility or medical verdict
              --reduced-motion  force prefers-reduced-motion: reduce before capture
              --fail-js    JS assertion; false -> exit 4 (output artifact still written)
              --json       write a machine-readable manifest beside the output
              --artifact-sha256  add a capture-time producer digest to --json
                                =true enables; =false disables; last occurrence wins
                           (when enabled, requires explicit --json PATH; consumers recompute before use)
              --page-diagnostics  include bounded console/error text, drop counters,
                           completeness, and gate outcome in --json (requires --json)
              --fail-page-errors  exit 4 after image+JSON on an uncaught page exception
                           (requires --json; console.error is deliberately separate)
              --fail-console-errors  exit 4 after image+JSON on console.error
                           (requires --json; benign third-party noise is caller policy)
              --jpeg-quality  JPEG quality 1-100, only with .jpg/.jpeg output
                           (default 90)
              --gif N      record N frames as a looping GIF instead of a still
                           (default -o becomes brewshot.gif; an explicit non-.gif
                           -o is refused). JAR PATH ONLY: GIF assembly rides
                           ImageIO/AWT, which the native binary does not have —
                           run via java -jar brewshot.jar
              --gif-delay  ms between frames, capture AND playback; GIF rounds
                           to nearest 10 ms, minimum 20 ms          (default 40)
              --gif-element  CSS selector: film just that element's box (resolved
                           once, exit 1 if nothing matches); composes with --scale
              --version    print the version and exit

            JVM resource ceilings (-D); no positive whole number in range: exit 2
              brewshot.maxCdpMessageBytes  exact UTF-8 bytes per complete CDP message
              brewshot.maxInboxMessages / brewshot.maxInboxBytes
                           undrained message count / exact retained UTF-8 bytes
              brewshot.maxImageDimension / maxImagePixels
                           image-header dimension checks after Base64 decode, before
                           artifact write or downstream full-raster decode
              brewshot.maxConsoleBytes
                           retained UTF-8 bytes of console and error text, per log
              brewshot.gif.maxFrames / brewshot.gif.maxFrameDimension
                           frame count / pixels per axis of each GIF frame
              brewshot.gif.maxDecodedBytes
                           Σ width*height*bytes per pixel, decoded-raster accounting
                           before full frame decode; not total GIF encoder heap

            subcommands:
              diff a.png b.png   pixel diff -> citable verdict + threshold gate
                                 (see 'brewshot diff --help'; no Chrome needed)
              verify --manifest shots.json --check|--update
                                 run every authored capture and emit deterministic
                                 per-job + batch receipts

            stdin HTML is UTF-8 and capped at 16 MiB. Unknown output extensions
            are refused rather than receiving misnamed PNG bytes.

            Page-diagnostic text is opt-in and bounded by the library's existing
            console/error ceilings. A relevant dropped entry makes a requested gate
            inconclusive (exit 5), never clean. The image and private 0600 JSON sidecar
            are published before exit 4/5, so a lost process status still leaves evidence.

            Cleanup is quiet when nothing is left running. If a Chrome process of the
            capture is still observed alive after close, stderr names the pid(s), a
            capture that otherwise succeeded exits 6, and --json records it under
            "cleanup" (state, livePids, profile, reason). A kept profile is recorded
            there too and is not a warning.

            requires a local Chrome/Chromium (or set BREWSHOT_CHROME).""");
    }

    private static void verifyUsage() {
        System.err.println("""
            usage: brewshot verify --manifest shots.json (--check | --update)

              --check   capture every job, compare to existing baselines, and never
                        mutate baseline bytes or metadata
              --update  stage and validate every capture before beginning the logical
                        multi-file baseline replacement

            The manifest is strict, local UTF-8 JSON. Receipts are deterministic;
            baseline commit receipts distinguish atomic replacement, non-atomic
            fallback, and partial multi-file outcomes.""");
    }
}
