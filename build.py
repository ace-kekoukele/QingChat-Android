#!/usr/bin/env python3
"""Build GPT with a local JDK 21 + Android SDK 35 build-tools/platform (no Gradle).

Usage (from project root):
    python build.py                # build dist/GPT-1.4.3.apk, clean temp work dir
    python build.py --unsigned     # build dist/GPT-1.4.3-unsigned.apk without signing
    python build.py --keep-work    # keep .build/work for inspection
    python build.py --clean        # remove .build/work and unused .build dir

Toolchain lookup order:
  1. QINGCHAT_JAVA_HOME / JAVA_HOME, QINGCHAT_BUILD_TOOLS, QINGCHAT_ANDROID_JAR,
     ANDROID_HOME / ANDROID_SDK_ROOT
  2. .tools/ (portable JDK 21, build-tools 35 and platform android-35 downloads; Windows x64)
"""
import hashlib
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parent
WORK = ROOT / ".build" / "work"
TOOLS_CACHE = ROOT / ".tools"
SIGNING = ROOT / ".signing"
DIST = ROOT / "dist"
APP = ROOT / "app"
VERSION_NAME = "1.4.3"
VERSION_CODE = "18"
APK_NAME = f"GPT-{VERSION_NAME}.apk"
UNSIGNED_APK_NAME = f"GPT-{VERSION_NAME}-unsigned.apk"

PACKS = {
    "jdk.zip": (
        "https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/"
        "OpenJDK21U-jdk_x64_windows_hotspot_21.0.13.1_2.zip",
        "sha256", "bbebea1469996b276683c9299c227b294f85c847039c82633218186a4ad4fbf2", "jdk"),
    "build.zip": (
        "https://dl.google.com/android/repository/build-tools_r35_windows.zip",
        "sha1", "af059bb67cf7786f45ee0db85e2d24985df1b4b6", "tools"),
    "platform.zip": (
        "https://dl.google.com/android/repository/platform-35_r02.zip",
        "sha1", "0bb560a90a7a2cbd0dd8348224d518b638fe7949", "platform"),
}


def digest(path, algo):
    h = hashlib.new(algo)
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def exe(name):
    return name + ".exe" if os.name == "nt" else name


def first_existing(paths, check):
    for p in paths:
        if p and check(Path(p)):
            return Path(p)
    return None


def find_jdk():
    candidates = [os.environ.get("QINGCHAT_JAVA_HOME"), os.environ.get("JAVA_HOME")]
    candidates += [str(p) for p in sorted((TOOLS_CACHE / "jdk").glob("jdk*"))]
    return first_existing(candidates, lambda p: (p / "bin" / exe("javac")).is_file())


def find_tools():
    candidates = [os.environ.get("QINGCHAT_BUILD_TOOLS"),
                  str(TOOLS_CACHE / "tools" / "android-15")]
    ah = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if ah:
        bt = Path(ah) / "build-tools"
        if bt.is_dir():
            candidates += [str(p) for p in sorted(bt.iterdir(), reverse=True)]

    def ok(p):
        return (p / exe("aapt2")).is_file() and (p / exe("zipalign")).is_file() \
            and (p / "lib" / "d8.jar").is_file() and (p / "lib" / "apksigner.jar").is_file()
    return first_existing(candidates, ok)


def find_android_jar():
    candidates = [os.environ.get("QINGCHAT_ANDROID_JAR"),
                  str(TOOLS_CACHE / "platform" / "android-35" / "android.jar")]
    ah = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if ah:
        candidates += [str(Path(ah) / "platforms" / "android-35" / "android.jar")]
    return first_existing(candidates, lambda p: p.is_file())


def download_pack(name):
    url, algo, check, subdir = PACKS[name]
    archive = TOOLS_CACHE / name
    target = TOOLS_CACHE / subdir
    if target.exists() and (target / ".done").is_file():
        return
    TOOLS_CACHE.mkdir(exist_ok=True)
    if not archive.exists() or digest(archive, algo) != check:
        part = archive.with_suffix(archive.suffix + ".part")
        print(f"[download] {name} <- {url}", flush=True)
        with urllib.request.urlopen(url, timeout=15) as resp, open(part, "wb") as out:
            shutil.copyfileobj(resp, out)
        if digest(part, algo) != check:
            part.unlink(missing_ok=True)
            raise SystemExit(f"checksum mismatch for {name}")
        part.replace(archive)
    print(f"[extract] {name} -> {target}", flush=True)
    target.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(archive) as zf:
        zf.extractall(target)
    (target / ".done").touch()


def ensure_toolchain():
    jdk = find_jdk()
    tools = find_tools()
    android_jar = find_android_jar()
    if jdk and tools and android_jar:
        return jdk, tools, android_jar
    print("[toolchain] not found locally, downloading portable Windows x64 tools into .tools/ ...", flush=True)
    for name in ("jdk.zip", "build.zip", "platform.zip"):
        download_pack(name)
    jdk = find_jdk()
    tools = find_tools()
    android_jar = find_android_jar()
    if not (jdk and tools and android_jar):
        raise SystemExit("Unable to locate JDK/build-tools/android.jar. Set QINGCHAT_JAVA_HOME, "
                         "QINGCHAT_BUILD_TOOLS, QINGCHAT_ANDROID_JAR (or ANDROID_HOME).")
    return jdk, tools, android_jar


def run(cmd, env=None, cwd=None):
    printable = []
    for part in cmd:
        s = str(part)
        if len(s) > 220:
            s = s[:217] + "..."
        printable.append(s)
    print("$", " ".join(printable), flush=True)
    subprocess.run([str(c) for c in cmd], check=True, env=env, cwd=cwd)


def source_files():
    files = sorted(str(p) for p in (APP / "src").rglob("*.java"))
    gen = sorted(str(p) for p in (WORK / "gen").rglob("*.java"))
    return files + gen


def ensure_signing(jdk, env):
    SIGNING.mkdir(exist_ok=True)
    ks = SIGNING / "qingchat-local.jks"
    pass_file = SIGNING / "keystore.pass"
    if not pass_file.exists():
        pass_file.write_text(secrets.token_urlsafe(24), encoding="utf-8")
    password = pass_file.read_text(encoding="utf-8").strip()
    if not ks.exists():
        print("[signing] generating local keystore in .signing/", flush=True)
        keytool = jdk / "bin" / exe("keytool")
        run([keytool, "-genkeypair", "-keystore", ks, "-storetype", "PKCS12",
             "-alias", "qingchat", "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
             "-storepass:env", "QINGCHAT_KS_PASS", "-keypass:env", "QINGCHAT_KS_PASS",
             "-dname", "CN=QingChat Local, OU=Local, O=QingChat, L=Local, ST=Local, C=CN"],
            env={**env, "QINGCHAT_KS_PASS": password})
    return ks, password


def write_checksum(out_apk):
    sha = digest(out_apk, "sha256")
    (DIST / (out_apk.name + ".sha256")).write_bytes(
        f"{sha}  {out_apk.name}\n".encode("ascii"))
    return sha


def build(keep_work=False, unsigned=False):
    jdk, tools, android_jar = ensure_toolchain()
    env = os.environ.copy()
    env["JAVA_HOME"] = str(jdk)
    env["PATH"] = str(jdk / "bin") + os.pathsep + env.get("PATH", "")
    java = jdk / "bin" / exe("java")
    javac = jdk / "bin" / exe("javac")
    jar = jdk / "bin" / exe("jar")
    aapt2 = tools / exe("aapt2")
    zipalign = tools / exe("zipalign")
    d8_jar = tools / "lib" / "d8.jar"
    apksigner_jar = tools / "lib" / "apksigner.jar"
    lambda_stubs = tools / "core-lambda-stubs.jar"
    boot_cp = str(lambda_stubs) + os.pathsep + str(android_jar) if lambda_stubs.is_file() else str(android_jar)

    if WORK.exists():
        shutil.rmtree(WORK)
    (WORK / "gen").mkdir(parents=True)
    (WORK / "classes").mkdir(parents=True)
    (WORK / "dex").mkdir(parents=True)
    DIST.mkdir(exist_ok=True)

    # 1. Resources
    res_zip = WORK / "res.zip"
    run([aapt2, "compile", "--dir", APP / "res", "-o", res_zip])
    unsigned_apk = WORK / "unsigned.apk"
    run([aapt2, "link", "-o", unsigned_apk, "-I", android_jar,
         "--manifest", APP / "AndroidManifest.xml", "-R", res_zip, "-A", APP / "assets",
         "--java", WORK / "gen", "--min-sdk-version", "26", "--target-sdk-version", "35",
         "--version-code", VERSION_CODE, "--version-name", VERSION_NAME, "--auto-add-overlay"])

    # 2. Java compile against android.jar
    sources = source_files()
    src_list = WORK / "sources.txt"
    src_list.write_text("\n".join(s.replace("\\", "/") for s in sources), encoding="utf-8")
    run([javac, "-encoding", "UTF-8", "-source", "8", "-target", "8", "-Xlint:-options",
         "-bootclasspath", boot_cp, "-classpath", str(android_jar),
         "-d", WORK / "classes", "@" + str(src_list)])

    # 3. D8 -> classes.dex
    classes_jar = WORK / "classes.jar"
    run([jar, "cf", classes_jar, "-C", WORK / "classes", "."])
    run([java, "-Xmx1g", "-cp", d8_jar, "com.android.tools.r8.D8", "--release",
         "--lib", android_jar, "--min-api", "26", "--output", WORK / "dex", classes_jar])

    unaligned = WORK / "unaligned.apk"
    shutil.copyfile(unsigned_apk, unaligned)
    with zipfile.ZipFile(unaligned, "a", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.write(WORK / "dex" / "classes.dex", "classes.dex")
        zf.writestr("META-INF/QINGCHAT_BUILD.txt",
                    f"GPT {VERSION_NAME} ({VERSION_CODE})\nlocal build\n")

    # 4. Align
    aligned = WORK / "aligned.apk"
    run([zipalign, "-f", "-p", "4", unaligned, aligned])

    if unsigned:
        out_apk = DIST / UNSIGNED_APK_NAME
        shutil.copyfile(aligned, out_apk)
        # 5. Verify unsigned package (no signing key touched)
        run([zipalign, "-c", "-p", "4", out_apk])
        run([aapt2, "dump", "badging", out_apk])
        sha = write_checksum(out_apk)
        print(f"\n[ok] {out_apk} (unsigned)\n[ok] size={out_apk.stat().st_size} bytes\n"
              f"[ok] sha256={sha}", flush=True)
    else:
        # 4b. Sign with the local self-signed keystore (passphrase stays in env only)
        ks, password = ensure_signing(jdk, env)
        out_apk = DIST / APK_NAME
        run([java, "-jar", apksigner_jar, "sign", "--ks", ks, "--ks-key-alias", "qingchat",
             "--ks-pass", "env:QINGCHAT_KS_PASS", "--key-pass", "env:QINGCHAT_KS_PASS",
             "--out", out_apk, aligned],
            env={**env, "QINGCHAT_KS_PASS": password})
        # 5. Verify signature and package
        run([java, "-jar", apksigner_jar, "verify", "--verbose", "--print-certs", out_apk], env=env)
        run([aapt2, "dump", "badging", out_apk])
        sha = write_checksum(out_apk)
        print(f"\n[ok] {out_apk}\n[ok] size={out_apk.stat().st_size} bytes\n"
              f"[ok] sha256={sha}", flush=True)

    if not keep_work:
        shutil.rmtree(WORK, ignore_errors=True)
        print("[clean] removed .build/work", flush=True)


def clean():
    if WORK.exists():
        shutil.rmtree(WORK, ignore_errors=True)
    build_root = ROOT / ".build"
    if build_root.exists() and not any(build_root.iterdir()):
        build_root.rmdir()
    print("[clean] removed build intermediates (kept .tools/, .signing/ and dist/)")


if __name__ == "__main__":
    if "--clean" in sys.argv:
        clean()
        sys.exit(0)
    try:
        build(keep_work="--keep-work" in sys.argv, unsigned="--unsigned" in sys.argv)
    except subprocess.CalledProcessError as e:
        raise SystemExit(f"command failed ({e.returncode}): {e.cmd[0]}")
