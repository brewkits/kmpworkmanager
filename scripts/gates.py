#!/usr/bin/env python3
"""KMP WorkManager quality gates (source-level part of the 7 PR gates).

Usage:
  python3 scripts/gates.py                       # run all source gates
  python3 scripts/gates.py architecture speed    # run selected gates
  python3 scripts/gates.py --self-test           # prove the gates can fail
  python3 scripts/gates.py --update-baseline     # re-record the performance baseline

Gates implemented here (the Gradle-backed parts - detekt, apiCheck, tests - live in
scripts/verify-gates.sh so they can be skipped when no JDK is present):

  1 architecture  module boundaries, zero-Ktor core, no DI framework, platform isolation
  2 performance   no NEW runBlocking / GlobalScope / Thread.sleep in production code
  3 speed         CI cost: timeouts, concurrency, no unguarded macOS runners on PRs
  4 stability     a generic catch must not swallow CancellationException
  5 correctness   Kotlin/Native-illegal test names
  6 security      SSRF deny-list intact, no secrets / key material tracked, no pull_request_target
  7 docs          README/docs coordinates, versions and links match the code

Every gate prints file:line evidence and exits non-zero on violation.
"""
import glob
import json
import os
import re
import subprocess
import sys
import tempfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
os.chdir(ROOT)

MODULES = ["kmpworker", "kmpworker-http", "kmpworker-annotations", "kmpworker-ksp", "kmpworker-testing"]
PROD_GLOBS = ["src/commonMain/**/*.kt", "src/androidMain/**/*.kt", "src/iosMain/**/*.kt", "src/main/**/*.kt"]
BASELINE_FILE = os.path.join("scripts", "gates-baseline.json")

_NOISE = re.compile(r'("""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|/\*[\s\S]*?\*/|//[^\n]*)')


def strip_noise(src):
    """Blank out comments and string literals but keep line numbers stable."""
    return _NOISE.sub(lambda m: "\n" * m.group(0).count("\n"), src)


def read(path):
    with open(path, encoding="utf-8") as fh:
        return fh.read()


def prod_files(root=".", modules=MODULES):
    out = []
    for mod in modules:
        for pat in PROD_GLOBS:
            out.extend(glob.glob(os.path.join(root, mod, pat), recursive=True))
    return sorted(set(out))


def lineno(text, pos):
    return text.count("\n", 0, pos) + 1


class Result:
    def __init__(self, name):
        self.name = name
        self.findings = []

    def fail(self, msg):
        self.findings.append(msg)


# ─────────────────────────────────────────────────────────────────────────────
# Gate 1 - architecture
# ─────────────────────────────────────────────────────────────────────────────
def gate_architecture(root="."):
    r = Result("architecture")
    # 1a. Core engine must stay Ktor-free and DI-free (README promise, docs/MIGRATION_V3.0.0.md).
    for mod in ("kmpworker", "kmpworker-annotations", "kmpworker-ksp", "kmpworker-testing"):
        gradle = os.path.join(root, mod, "build.gradle.kts")
        if not os.path.exists(gradle):
            continue
        body = strip_noise(read(gradle))
        for m in re.finditer(r"(?i)\bktor\b|libs\.ktor", body):
            r.fail(f"{mod}/build.gradle.kts:{lineno(body, m.start())} Ktor dependency in a Ktor-free module")
    for mod in MODULES:
        gradle = os.path.join(root, mod, "build.gradle.kts")
        if not os.path.exists(gradle):
            continue
        body = strip_noise(read(gradle))
        for m in re.finditer(r"(?i)\bkoin\b|libs\.koin|\bhilt\b|dagger", body):
            r.fail(f"{mod}/build.gradle.kts:{lineno(body, m.start())} DI framework in a library module")
    # 1b. Dependency direction: core must never depend on the optional modules.
    core = os.path.join(root, "kmpworker", "build.gradle.kts")
    if os.path.exists(core):
        body = strip_noise(read(core))
        for m in re.finditer(r'project\(":kmpworker-(http|testing|ksp)"\)', body):
            r.fail(f"kmpworker/build.gradle.kts:{lineno(body, m.start())} core depends on {m.group(0)}")
    # 1c. commonMain is platform-neutral.
    for f in prod_files(root):
        if "/commonMain/" not in f:
            continue
        src = strip_noise(read(f))
        for m in re.finditer(r"^\s*import\s+(android\.|androidx\.|platform\.|java\.|javax\.|kotlinx\.cinterop)", src, re.M):
            r.fail(f"{os.path.relpath(f, root)}:{lineno(src, m.start())} platform import in commonMain: {m.group(1)}")
    # 1d. NSFileCoordinator may only be instantiated inside IosFileCoordinator (see CONTRIBUTING.md).
    for f in prod_files(root):
        if f.endswith("IosFileCoordinator.kt"):
            continue
        src = strip_noise(read(f))
        for m in re.finditer(r"\bNSFileCoordinator\s*\(", src):
            r.fail(f"{os.path.relpath(f, root)}:{lineno(src, m.start())} NSFileCoordinator created outside IosFileCoordinator")
    # 1e. Library modules never print.
    for f in prod_files(root):
        src = strip_noise(read(f))
        for m in re.finditer(r"(?<![.\w])println\s*\(", src):
            r.fail(f"{os.path.relpath(f, root)}:{lineno(src, m.start())} println in library code (use Logger)")
    return r


# ─────────────────────────────────────────────────────────────────────────────
# Gate 2 - performance
# ─────────────────────────────────────────────────────────────────────────────
PERF_TOKENS = {
    "runBlocking": r"\brunBlocking\b",
    "GlobalScope": r"\bGlobalScope\b",
    "Thread.sleep": r"\bThread\.sleep\s*\(",
    "dispatch_semaphore_wait": r"\bdispatch_semaphore_wait\b",
}


def perf_counts(root="."):
    counts = {k: {} for k in PERF_TOKENS}
    for f in prod_files(root):
        src = strip_noise(read(f))
        rel = os.path.relpath(f, root)
        for name, pat in PERF_TOKENS.items():
            n = len(re.findall(pat, src))
            if n:
                counts[name][rel] = n
    return counts


def gate_performance(root="."):
    r = Result("performance")
    base_path = os.path.join(root, BASELINE_FILE)
    baseline = json.loads(read(base_path)) if os.path.exists(base_path) else {k: {} for k in PERF_TOKENS}
    now = perf_counts(root)
    for name, files in now.items():
        allowed = baseline.get(name, {})
        for rel, n in sorted(files.items()):
            if n > allowed.get(rel, 0):
                r.fail(f"{rel}: {n} x {name} (baseline allows {allowed.get(rel, 0)}) - blocking/unstructured call on a hot path")
    return r


# ─────────────────────────────────────────────────────────────────────────────
# Gate 3 - speed (CI wall-clock and cost)
# ─────────────────────────────────────────────────────────────────────────────
def _jobs(text):
    """Very small workflow reader: yields (job_name, job_text)."""
    m = re.search(r"^jobs:\s*$", text, re.M)
    if not m:
        return
    body = text[m.end():]
    parts = re.split(r"^  ([A-Za-z0-9_-]+):\s*$", body, flags=re.M)
    for i in range(1, len(parts), 2):
        yield parts[i], parts[i + 1]


def gate_speed(root="."):
    r = Result("speed")
    for wf in sorted(glob.glob(os.path.join(root, ".github", "workflows", "*.yml"))):
        rel = os.path.relpath(wf, root)
        text = read(wf)
        on_pr = re.search(r"^\s*pull_request\s*:", text, re.M) is not None
        if not re.search(r"^concurrency:", text, re.M):
            r.fail(f"{rel}: no top-level concurrency group (superseded runs are not cancelled)")
        for job, jt in _jobs(text):
            if "uses:" in jt.split("steps:")[0] and "runs-on" not in jt:
                continue  # reusable-workflow call
            if not re.search(r"^\s{4}timeout-minutes:\s*\d+", jt, re.M):
                r.fail(f"{rel}: job '{job}' has no timeout-minutes (a hung emulator burns the whole quota)")
            if on_pr and re.search(r"runs-on:\s*macos", jt) and "if:" not in jt.split("steps:")[0]:
                r.fail(f"{rel}: job '{job}' runs on macOS for every PR without an `if:` guard (10x cost)")
    return r


# ─────────────────────────────────────────────────────────────────────────────
# Gate 4 - stability (structured concurrency)
# ─────────────────────────────────────────────────────────────────────────────
SUSPENSION = re.compile(
    r"\b(delay\(|withContext\(|\.await\(\)|\.awaitAll\(|\.collect\b|suspendCancellableCoroutine"
    r"|suspendCoroutine|\.join\(\)|yield\(\)|withTimeout|\.receive\(\)|\.withLock\b)"
)
CATCH_GENERIC = re.compile(r"\}?\s*catch\s*\(\s*(\w+)\s*:\s*(Exception|Throwable)\s*\)")
ALLOW_MARKER = "gate:allow-cancellation"  # must be followed by a reason on the same comment
CATCH_CANCEL = re.compile(r"catch\s*\(\s*\w+\s*:\s*[\w.]*CancellationException")


def cancellation_findings(files, root="."):
    findings = []
    for f in files:
        raw = read(f).splitlines()
        src = strip_noise(read(f)).splitlines()
        for i, line in enumerate(src):
            m_catch = CATCH_GENERIC.search(line)
            if not m_catch:
                continue
            # Explicit, reviewed exemption: `// gate:allow-cancellation <reason>` on the line above or the catch line.
            near = "\n".join(raw[max(0, i - 1):i + 1])
            if re.search(ALLOW_MARKER + r"[ \t]+\S", near):
                continue
            # A catch that rethrows the very same exception cannot swallow anything.
            if re.search(r"\bthrow\s+" + re.escape(m_catch.group(1)) + r"\b", "\n".join(src[i:i + 12])):
                continue
            if CATCH_CANCEL.search("\n".join(src[max(0, i - 14):i])):
                continue
            body = "\n".join(src[i:i + 8])
            if "CancellationException" in body and "throw" in body:
                continue
            if re.search(r"\btry\s*\{", line):
                block = line
            else:
                depth, start = 0, None
                for j in range(i - 1, max(-1, i - 90), -1):
                    depth += src[j].count("}") - src[j].count("{")
                    if depth < 0 and re.search(r"\btry\s*\{", src[j]):
                        start = j
                        break
                if start is None:
                    continue
                block = "\n".join(src[start:i])
            if SUSPENSION.search(block):
                findings.append(f"{os.path.relpath(f, root)}:{i + 1}")
    return findings


def gate_stability(root="."):
    r = Result("stability")
    # Library code that may run inside a coroutine.
    files = [f for f in prod_files(root)]
    for loc in cancellation_findings(files, root):
        r.fail(f"{loc} generic catch around a suspension point can swallow CancellationException")
    return r


# ─────────────────────────────────────────────────────────────────────────────
# Gate 5 - correctness (things the JVM loop cannot see)
# ─────────────────────────────────────────────────────────────────────────────
ILLEGAL_KN_NAME = re.compile(r"fun\s+`[^`]*[,;:@/\\][^`]*`")


def gate_correctness(root="."):
    r = Result("correctness")
    dirs = []
    for mod in MODULES:
        for sub in ("commonTest", "iosTest", "appleTest", "nativeTest"):
            d = os.path.join(root, mod, "src", sub)
            if os.path.isdir(d):
                dirs.append(d)
    for d in dirs:
        for f in glob.glob(os.path.join(d, "**", "*.kt"), recursive=True):
            for i, line in enumerate(read(f).splitlines(), 1):
                if ILLEGAL_KN_NAME.search(line):
                    r.fail(f"{os.path.relpath(f, root)}:{i} test name has a character Kotlin/Native rejects")
    return r


# ─────────────────────────────────────────────────────────────────────────────
# Gate 6 - security
# ─────────────────────────────────────────────────────────────────────────────
SSRF_MUST_CONTAIN = ["169.254.169.254", "100.100.100.200", "fd00:ec2::254", "metadata.google.internal", "localhost"]
KEY_MATERIAL = re.compile(r"-----BEGIN (RSA |EC |OPENSSH |DSA |PGP )?PRIVATE KEY")
FORBIDDEN_TRACKED = re.compile(r"(^|/)(local\.properties|.*\.jks|.*\.keystore|.*\.p12|.*\.pem|google-services\.json|GoogleService-Info\.plist)$")


def tracked_files(root="."):
    try:
        out = subprocess.check_output(["git", "ls-files"], cwd=root, stderr=subprocess.DEVNULL).decode()
        return [p for p in out.splitlines() if p]
    except Exception:
        return []


def gate_security(root="."):
    r = Result("security")
    sv = os.path.join(root, "kmpworker", "src", "commonMain", "kotlin", "dev", "brewkits",
                      "kmpworkmanager", "workers", "utils", "SecurityValidator.kt")
    if not os.path.exists(sv):
        r.fail("SecurityValidator.kt not found at the expected path")
    else:
        body = read(sv)
        for needle in SSRF_MUST_CONTAIN:
            if needle not in body:
                r.fail(f"SecurityValidator.kt no longer mentions '{needle}' (SSRF deny-list regression)")
        if not re.search(r"100\.64|CGNAT", body):
            r.fail("SecurityValidator.kt no longer covers the CGNAT range 100.64.0.0/10")
    for path in tracked_files(root):
        if FORBIDDEN_TRACKED.search(path):
            r.fail(f"{path}: credential-like file is tracked by git")
            continue
        if path.endswith((".png", ".jar", ".webp", ".zip", ".woff2", ".lock", ".json")) and not path.endswith("package.json"):
            continue
        full = os.path.join(root, path)
        try:
            txt = read(full)
        except Exception:
            continue
        m = KEY_MATERIAL.search(txt)
        if m:
            r.fail(f"{path}:{lineno(txt, m.start())} private key material committed")
    for wf in glob.glob(os.path.join(root, ".github", "workflows", "*.yml")):
        txt = read(wf)
        m = re.search(r"^\s*pull_request_target\s*:", txt, re.M)
        if m:
            r.fail(f"{os.path.relpath(wf, root)}:{lineno(txt, m.start())} pull_request_target runs fork code with secrets")
    # secrets must never be interpolated into library logs
    for f in prod_files(root):
        src = strip_noise(read(f))
        for m in re.finditer(r"Logger\.\w\([^\n]*(secretKey|refreshBody|hmacSigning\.secret)", read(f)):
            r.fail(f"{os.path.relpath(f, root)}:{lineno(read(f), m.start())} secret material interpolated into a log call")
    return r


# ─────────────────────────────────────────────────────────────────────────────
# Gate 7 - docs and release hygiene
# ─────────────────────────────────────────────────────────────────────────────
def project_version(root="."):
    m = re.search(r"^VERSION_NAME=(\S+)", read(os.path.join(root, "gradle.properties")), re.M)
    return m.group(1) if m else None


def gate_docs(root="."):
    r = Result("docs")
    version = project_version(root)
    if not version:
        r.fail("gradle.properties: VERSION_NAME missing")
        return r
    readme = os.path.join(root, "README.md")
    txt = read(readme)
    # install coordinates in README must match the build version
    for m in re.finditer(r'"dev\.brewkits:(kmpworkmanager(?:-http)?|kmpworker-(?:annotations|ksp|testing)):(\d+\.\d+\.\d+)"', txt):
        if m.group(2) != version and m.group(2) != "2.5.1":
            r.fail(f"README.md:{lineno(txt, m.start())} {m.group(1)}:{m.group(2)} != VERSION_NAME {version}")
    # relative links and assets in README must exist
    for m in re.finditer(r'\]\(([^)#\s]+)(?:#[^)]*)?\)|(?:src|srcset)="([^"]+)"', txt):
        link = m.group(1) or m.group(2)
        if link.startswith(("http://", "https://", "mailto:", "/")):
            continue
        if not os.path.exists(os.path.join(root, link)):
            r.fail(f"README.md:{lineno(txt, m.start())} missing target '{link}'")
    # the three wrongly-named artifacts people keep typing
    wrong = re.compile(r"dev\.brewkits:kmpworkmanager-(ksp|annotations|testing)\b")
    for f in ["README.md"] + [p for p in glob.glob(os.path.join(root, "docs", "*.md"))]:
        path = f if os.path.isabs(f) else os.path.join(root, f)
        base = os.path.basename(path)
        if base.startswith("MIGRATION_") or base in ("ROADMAP.md",):
            continue
        body = read(path)
        for m in wrong.finditer(body):
            r.fail(f"{os.path.relpath(path, root)}:{lineno(body, m.start())} wrong artifact id '{m.group(0)}' (real: kmpworker-{m.group(1)})")
    # commands that do not exist in this repo
    for path in glob.glob(os.path.join(root, "docs", "*.md")) + [readme]:
        body = read(path)
        for m in re.finditer(r"dependencyCheckAnalyze", body):
            r.fail(f"{os.path.relpath(path, root)}:{lineno(body, m.start())} references a Gradle task that does not exist")
    # CITATION.cff and site nav must follow the version
    cff = os.path.join(root, "CITATION.cff")
    if os.path.exists(cff):
        m = re.search(r'^version:\s*"?([^"\n]+)"?', read(cff), re.M)
        if not m or m.group(1).strip() != version:
            r.fail(f"CITATION.cff version '{m.group(1) if m else None}' != {version}")
    cfg = os.path.join(root, "website", "src", ".vitepress", "config.mts")
    if os.path.exists(cfg) and f"v{version}" not in read(cfg):
        r.fail(f"website/src/.vitepress/config.mts does not mention v{version}")
    return r


GATES = [
    ("1", "architecture", gate_architecture),
    ("2", "performance", gate_performance),
    ("3", "speed", gate_speed),
    ("4", "stability", gate_stability),
    ("5", "correctness", gate_correctness),
    ("6", "security", gate_security),
    ("7", "docs", gate_docs),
]


def self_test():
    """A gate that has never failed is indistinguishable from one that cannot fail."""
    ok = True
    with tempfile.TemporaryDirectory() as tmp:
        def put(rel, content):
            p = os.path.join(tmp, rel)
            os.makedirs(os.path.dirname(p), exist_ok=True)
            with open(p, "w") as fh:
                fh.write(content)

        put("kmpworker/build.gradle.kts", 'dependencies { implementation(libs.ktor.client.core) }\n')
        put("kmpworker/src/commonMain/kotlin/A.kt", "import android.util.Log\nfun f() { println(1) }\n")
        put("kmpworker/src/iosMain/kotlin/B.kt", "fun g() = runBlocking { }\n")
        put("kmpworker/src/androidMain/kotlin/C.kt",
            "suspend fun h() {\n    try {\n        delay(1)\n    } catch (e: Exception) {\n        log(e)\n    }\n}\n")
        put("kmpworker/src/commonTest/kotlin/T.kt", "class T { @Test fun `bad, name`() {} }\n")
        put(".github/workflows/x.yml", "on:\n  pull_request:\njobs:\n  a:\n    runs-on: macos-latest\n    steps:\n      - run: echo\n")
        put("gradle.properties", "VERSION_NAME=9.9.9\n")
        put("README.md", '```\nimplementation("dev.brewkits:kmpworkmanager:1.0.0")\n```\n[x](missing.md)\n')
        expectations = [
            ("architecture", gate_architecture(tmp)),
            ("performance", gate_performance(tmp)),
            ("speed", gate_speed(tmp)),
            ("stability", gate_stability(tmp)),
            ("correctness", gate_correctness(tmp)),
            ("docs", gate_docs(tmp)),
        ]
        for name, res in expectations:
            if res.findings:
                print(f"  OK   {name}: rejected the bad fixture ({len(res.findings)} finding(s))")
            else:
                print(f"  FAIL {name}: passed a fixture that must be rejected")
                ok = False
        # and a guarded catch must pass
        put("kmpworker/src/androidMain/kotlin/C.kt",
            "suspend fun h() {\n    try {\n        delay(1)\n    } catch (e: CancellationException) {\n        throw e\n    } catch (e: Exception) {\n        log(e)\n    }\n}\n")
        target = os.path.join(tmp, "kmpworker/src/androidMain/kotlin/C.kt")
        if cancellation_findings([target], tmp):
            print("  FAIL stability: flagged a correctly guarded catch")
            ok = False
        else:
            print("  OK   stability: accepted a correctly guarded catch")
        put("kmpworker/src/androidMain/kotlin/C.kt",
            "suspend fun h() {\n    try {\n        delay(1)\n    } catch (e: Exception) {\n        log(e)\n        throw e\n    }\n}\n")
        if cancellation_findings([target], tmp):
            print("  FAIL stability: flagged a catch that rethrows the same exception")
            ok = False
        else:
            print("  OK   stability: accepted a catch that rethrows")
        put("kmpworker/src/androidMain/kotlin/C.kt",
            "suspend fun h() {\n    try {\n        delay(1)\n    // gate:allow-cancellation\n    } catch (e: Exception) {\n        log(e)\n    }\n}\n")
        if not cancellation_findings([target], tmp):
            print("  FAIL stability: an exemption WITHOUT a reason was accepted")
            ok = False
        else:
            print("  OK   stability: an exemption without a reason is still rejected")
    return ok


def main(argv):
    if "--self-test" in argv:
        print("Gate self-test (negative fixtures):")
        sys.exit(0 if self_test() else 1)
    if "--update-baseline" in argv:
        with open(os.path.join(ROOT, BASELINE_FILE), "w") as fh:
            json.dump(perf_counts(), fh, indent=2, sort_keys=True)
            fh.write("\n")
        print(f"Recorded {BASELINE_FILE}")
        return
    wanted = [a for a in argv if not a.startswith("-")]
    failed = 0
    for num, name, fn in GATES:
        if wanted and name not in wanted:
            continue
        res = fn()
        if res.findings:
            failed += 1
            print(f"✘ Gate {num} {name}: {len(res.findings)} violation(s)")
            for f in res.findings[:40]:
                print(f"    {f}")
            if len(res.findings) > 40:
                print(f"    ... and {len(res.findings) - 40} more")
        else:
            print(f"✓ Gate {num} {name}")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main(sys.argv[1:])
