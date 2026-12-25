#!/usr/bin/env python3
"""Standalone offline check for PhotoParts.

Compiles only app/src/com/qingchat/app/PhotoParts.java against android.jar
(Java 8 source/target, bootclasspath = android.jar + lambda stubs, matching build.py),
then compiles and runs tests/src/PhotoPartsTest.java on a host JVM.
No device, network, or real photos are used; temporary build files live in
.build/photo-test and are removed afterwards.
"""
import os
from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parent.parent
WORK = ROOT / ".build" / "photo-test"
SRC = ROOT / "app" / "src" / "com" / "qingchat" / "app" / "PhotoParts.java"
TEST_SRC = ROOT / "tests" / "src" / "PhotoPartsTest.java"
TIMEOUT_SEC = 15


def exe(name):
    return name + ".exe" if os.name == "nt" else name


def find_jdk():
    candidates = [os.environ.get("QINGCHAT_JAVA_HOME"), os.environ.get("JAVA_HOME")]
    for base in (ROOT / ".tools" / "jdk",):
        if base.is_dir():
            candidates += [str(p) for p in sorted(base.glob("jdk*"))]
    for cand in candidates:
        if cand and (Path(cand) / "bin" / exe("javac")).is_file():
            return Path(cand)
    javac = shutil.which("javac")
    if javac:
        return Path(javac).resolve().parent.parent
    raise SystemExit("未找到 JDK（需要 JAVA_HOME 或 QINGCHAT_JAVA_HOME）")


def find_android_jar():
    candidates = [
        os.environ.get("QINGCHAT_ANDROID_JAR"),
        Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ".") / "platforms" / "android-35" / "android.jar",
        ROOT / ".tools" / "platform" / "android-35" / "android.jar",
    ]
    for cand in candidates:
        if cand and Path(cand).is_file():
            return Path(cand)
    raise SystemExit("未找到 android.jar（需要 QINGCHAT_ANDROID_JAR）")


def find_lambda_stubs():
    candidates = [
        Path(os.environ.get("QINGCHAT_BUILD_TOOLS", "")) / "core-lambda-stubs.jar",
        ROOT / ".tools" / "tools" / "android-15" / "core-lambda-stubs.jar",
    ]
    for cand in candidates:
        if cand.is_file():
            return cand
    return None


def run(cmd, timeout=TIMEOUT_SEC):
    try:
        proc = subprocess.run([str(c) for c in cmd], timeout=timeout)
    except subprocess.TimeoutExpired:
        raise SystemExit(f"命令超时（>{timeout}s）: {cmd[0]}")
    return proc.returncode


def main():
    jdk = find_jdk()
    android_jar = find_android_jar()
    lambda_stubs = find_lambda_stubs()
    if not SRC.is_file() or not TEST_SRC.is_file():
        raise SystemExit(f"缺少源码: {SRC} / {TEST_SRC}")
    if WORK.exists():
        shutil.rmtree(WORK)
    classes = WORK / "classes"
    classes.mkdir(parents=True)
    try:
        javac = jdk / "bin" / exe("javac")
        java = jdk / "bin" / exe("java")
        boot_cp = str(android_jar)
        if lambda_stubs is not None:
            boot_cp = os.pathsep.join([str(lambda_stubs), str(android_jar)])

        print("[compile] PhotoParts.java (Java 8, bootclasspath android.jar)", flush=True)
        rc = run([javac, "-encoding", "UTF-8", "-source", "8", "-target", "8",
                  "-Xlint:-options", "-bootclasspath", boot_cp, "-classpath", str(android_jar),
                  "-d", str(classes), str(SRC)])
        if rc != 0:
            raise SystemExit(f"PhotoParts.java 编译失败（exit {rc}）")

        print("[compile] PhotoPartsTest.java", flush=True)
        test_cp = os.pathsep.join([str(classes), str(android_jar)])
        rc = run([javac, "-encoding", "UTF-8", "-source", "8", "-target", "8",
                  "-Xlint:-options", "-cp", test_cp, "-d", str(classes), str(TEST_SRC)])
        if rc != 0:
            raise SystemExit(f"PhotoPartsTest.java 编译失败（exit {rc}）")

        print("[run] com.qingchat.app.PhotoPartsTest", flush=True)
        rc = run([java, "-Dfile.encoding=UTF-8", "-cp", test_cp, "com.qingchat.app.PhotoPartsTest"])
        return rc
    finally:
        shutil.rmtree(WORK, ignore_errors=True)
        build_root = ROOT / ".build"
        if build_root.is_dir() and not any(build_root.iterdir()):
            build_root.rmdir()
        print(f"[clean] removed {WORK}", flush=True)


if __name__ == "__main__":
    sys.exit(main())
