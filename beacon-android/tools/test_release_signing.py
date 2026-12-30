"""Exercise the stable release metadata tasks with a fresh key and a fixture APK.

Run after assembleDebug, with JAVA_HOME and ANDROID_HOME set. On the shared
Beacon host, pass --gradle-slot with the path to the host's gradle-slot.py.
"""

import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile


def verify_signing(project, apk, java_home, sdk, slot):
    suffix = ".exe" if os.name == "nt" else ""
    java = java_home / "bin" / ("java" + suffix)
    keytool = java_home / "bin" / ("keytool" + suffix)
    tools = [path for path in (sdk / "build-tools").glob("*/lib/apksigner.jar")
             if re.fullmatch(r"\d+(\.\d+)+", path.parents[1].name)]
    signer = max(tools, key=lambda path: tuple(map(int, path.parents[1].name.split("."))))
    if not apk.is_file():
        raise ValueError(f"Build a fixture APK first: {apk}")

    env = dict(os.environ, JAVA_HOME=str(java_home), ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk))
    env.pop("BEACON_STABLE_SIGNING", None)
    wrapper = project / ("gradlew.bat" if os.name == "nt" else "gradlew")
    gradle = [sys.executable, "-X", "utf8", str(slot), str(project)] if slot else [str(wrapper)]
    cwd = slot.parents[3] if slot else project

    with tempfile.TemporaryDirectory(prefix="beacon-signing-test-") as path:
        work = Path(path)
        store = work / "fixture.p12"
        properties = work / "signing.properties"
        metadata = work / "Beacon-fixture.json"
        fixture_apk = work / "fixture.apk"
        password = "fixture-only-password"
        subprocess.run(
            [str(keytool), "-genkeypair", "-storetype", "PKCS12", "-keystore", str(store),
             "-storepass", password, "-keypass", password, "-alias", "fixture",
             "-keyalg", "RSA", "-keysize", "2048", "-validity", "1", "-dname", "CN=Beacon test"],
            check=True,
        )
        properties.write_text(
            "storeFile=fixture.p12\nkeyAlias=fixture\n"
            f"storePassword={password}\nkeyPassword={password}\n", encoding="ascii",
        )
        subprocess.run(
            [str(java), "-jar", str(signer), "sign", "--ks", str(store), "--ks-key-alias", "fixture",
             "--ks-pass", f"pass:{password}", "--out", str(fixture_apk), str(apk)],
            check=True,
        )
        metadata.write_text('{"version_name":"9.9.9"}\n', encoding="ascii")
        props = [f"-PbeaconStableSigning={properties}", f"-Pmetadata={metadata}", f"-Papk={fixture_apk}"]
        subprocess.run(
            [*gradle, ":app:signReleaseMetadata", ":app:verifyReleaseMetadata", *props],
            cwd=cwd, env=env, check=True,
        )

        metadata.write_bytes(metadata.read_bytes() + b" ")
        changed = subprocess.run(
            [*gradle, ":app:verifyReleaseMetadata", *props], cwd=cwd, env=env,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace",
        )
        if changed.returncode == 0 or "does not verify against the 'stable' certificate" not in changed.stdout:
            raise RuntimeError(f"Expected the stable verifier to reject changed metadata.\n{changed.stdout}")
        print("STABLE_METADATA_SIGNING_TEST_PASSED")


if __name__ == "__main__":
    project = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, default=project / "app/build/outputs/apk/debug/app-debug.apk")
    parser.add_argument("--java-home", type=Path, default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--sdk", type=Path, default=os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT"))
    parser.add_argument("--gradle-slot", type=Path)
    args = parser.parse_args()
    if args.java_home is None or args.sdk is None:
        parser.error("Set JAVA_HOME and ANDROID_HOME, or pass --java-home and --sdk.")
    verify_signing(project, args.apk.resolve(), args.java_home.resolve(), args.sdk.resolve(),
                   args.gradle_slot.resolve() if args.gradle_slot else None)
