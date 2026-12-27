"""Offline tests of the fleet's own parts (no Portal, no network): python fleet-tests/run.py
Needs node, a JDK, PyAV + numpy and one earlier Gradle build (the Kotlin compiler and org.json come from Gradle's cache)."""
import glob, os, re, shutil, subprocess, sys, tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "..", "app", "src", "main", "java", "com", "aeonos", "portalha")
CACHE = os.path.join(os.path.expanduser("~"), ".gradle", "caches", "modules-2", "files-2.1")


def jar(group, name, ver):
    f = glob.glob(os.path.join(CACHE, group, name, ver, "*", f"{name}-{ver}.jar"))
    return f[0] if f else sys.exit(f"{name} {ver} is not in Gradle's cache")


def main():
    bad = subprocess.run(["node", os.path.join(HERE, "test_page.js")]).returncode
    k = "org.jetbrains.kotlin"; std = jar(k, "kotlin-stdlib", "2.0.20"); json = jar("org.json", "json", "20240303")
    comp = [std, json] + [jar(k, n, "2.0.20") for n in ("kotlin-compiler-embeddable", "kotlin-script-runtime", "kotlin-daemon-embeddable")]
    comp += [jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"), jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4"), jar("org.jetbrains", "annotations", "13.0")]
    rd = lambda f: open(os.path.join(SRC, f), encoding="utf-8").read().replace("package com.aeonos.portalha", "").replace("import android.util.Log", "")
    d = tempfile.mkdtemp(prefix="fleet-test-")
    try:
        pick = rd("WatchPicker.kt"); pick = pick[re.search(r"^class WatchPick\(", pick, re.M).start():]      # the rules only, not the view
        for f, s in (("Session.kt", rd("WatchTogether.kt")), ("Pick.kt", pick), ("Flac.kt", rd("FlacFrames.kt")), ("Delay.kt", rd("SendspinDelay.kt")), ("Steer.kt", rd("SendspinSteer.kt"))):
            open(os.path.join(d, f), "w", encoding="utf-8").write(s)
        out = os.path.join(d, "out")
        if subprocess.run(["java", "-Xmx700m", "-cp", os.pathsep.join(comp), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-nowarn", "-cp", os.pathsep.join([std, json]),
                           "-d", out, os.path.join(d, "Session.kt"), os.path.join(d, "Pick.kt"), os.path.join(d, "Flac.kt"), os.path.join(d, "Delay.kt"), os.path.join(d, "Steer.kt"), os.path.join(HERE, "SteerCases.kt"), os.path.join(HERE, "FlacCases.kt"), os.path.join(HERE, "Test.kt")]).returncode:
            sys.exit("the test does not compile")
        cases = os.path.join(d, "flac.bin")
        if subprocess.run([sys.executable, os.path.join(HERE, "flac_cases.py"), cases]).returncode:
            sys.exit("no FLAC cases (pip install av numpy)")
        bad += subprocess.run(["java", "-cp", os.pathsep.join([out, std, json]), "TestKt", cases]).returncode
    finally:
        shutil.rmtree(d, ignore_errors=True)
    print("FAILED" if bad else "all ok"); sys.exit(1 if bad else 0)


main()
