#!/usr/bin/env python3
"""Run the offline ReasoningTest on a host JVM.

Compiles only the ApiClient/Models dependency closure plus tests/src/ReasoningTest.java
into QingChat/.build/reason-test, runs the assertions with a checksum-verified
org.json test jar from Maven Central, then removes its own build artifacts.
No network calls to AI services, no device/ADB/server/account access.
"""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import urllib.request

ROOT = Path(__file__).resolve().parent.parent
WORK = ROOT / ".build" / "reason-test"
SRC = ROOT / "app" / "src" / "com" / "qingchat" / "app"
TEST_SRC = ROOT / "tests" / "src" / "ReasoningTest.java"

JSON_VERSION = "20250517"
JSON_JAR_URL = (
    f"https://repo1.maven.org/maven2/org/json/json/{JSON_VERSION}/json-{JSON_VERSION}.jar"
)
JSON_JAR_SHA1 = "d67181bbd819ccceb929b580a4e2fcb0c8b17cd8"
TIMEOUT_SEC = 15

SOURCE_NAMES = [
    "ApiClient.java",
    "WeeklyQuota.java",
    "ChatStore.java",
    "Models.java",
    "Endpoints.java",
    "ApiException.java",
    "Http.java",
    "SseParser.java",
    "CancelToken.java",
    "OAuthPkce.java",
    "AuthException.java",
]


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
    raise SystemExit("未找到 android.jar（设置 QINGCHAT_ANDROID_JAR 或 ANDROID_HOME）")


def sha1_of(path):
    h = hashlib.sha1()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def ensure_json_jar(lib):
    jar = lib / f"json-{JSON_VERSION}.jar"
    if jar.is_file() and sha1_of(jar) == JSON_JAR_SHA1:
        return jar
    jar.unlink(missing_ok=True)
    print(f"[download] {JSON_JAR_URL}", flush=True)
    try:
        with urllib.request.urlopen(JSON_JAR_URL, timeout=TIMEOUT_SEC) as resp, open(jar, "wb") as out:
            shutil.copyfileobj(resp, out)
    except Exception as e:
        jar.unlink(missing_ok=True)
        raise SystemExit(f"下载 org.json 失败: {e}")
    actual = sha1_of(jar)
    if actual != JSON_JAR_SHA1:
        jar.unlink(missing_ok=True)
        raise SystemExit(f"org.json SHA-1 校验失败: expected {JSON_JAR_SHA1}, got {actual}")
    return jar


def run(cmd, timeout=TIMEOUT_SEC):
    try:
        proc = subprocess.run([str(c) for c in cmd], timeout=timeout)
    except subprocess.TimeoutExpired:
        raise SystemExit(f"命令超时（>{timeout}s）: {cmd[0]}")
    return proc.returncode


def main():
    jdk = find_jdk()
    android_jar = find_android_jar()
    if WORK.exists():
        shutil.rmtree(WORK)
    lib = WORK / "lib"
    classes = WORK / "classes"
    lib.mkdir(parents=True)
    classes.mkdir(parents=True)
    try:
        json_jar = ensure_json_jar(lib)
        javac = jdk / "bin" / exe("javac")
        java = jdk / "bin" / exe("java")
        compile_cp = os.pathsep.join([str(json_jar), str(android_jar)])
        sources = [SRC / name for name in SOURCE_NAMES]
        missing = [str(p) for p in sources if not p.is_file()]
        if missing:
            raise SystemExit(f"缺少产品源码: {missing}")
        print("[compile] product closure", flush=True)
        rc = run([javac, "-encoding", "UTF-8", "-source", "8", "-target", "8",
                  "-Xlint:-options", "-cp", compile_cp, "-d", classes] + sources)
        if rc != 0:
            raise SystemExit(f"产品源码编译失败（exit {rc}）")

        print("[compile] ReasoningTest", flush=True)
        test_cp = os.pathsep.join([str(classes), str(json_jar)])
        rc = run([javac, "-encoding", "UTF-8", "-source", "8", "-target", "8",
                  "-Xlint:-options", "-cp", test_cp, "-d", classes, TEST_SRC])
        if rc != 0:
            raise SystemExit(f"测试源码编译失败（exit {rc}）")

        print("[run] com.qingchat.app.ReasoningTest", flush=True)
        # Runtime classpath deliberately excludes android.jar: no Android stubs loaded.
        rc = run([java, "-Dfile.encoding=UTF-8", "-cp", test_cp, "com.qingchat.app.ReasoningTest"])
        return rc
    finally:
        shutil.rmtree(WORK, ignore_errors=True)
        print(f"[clean] removed {WORK}", flush=True)


if __name__ == "__main__":
    sys.exit(main())
