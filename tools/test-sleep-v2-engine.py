#!/usr/bin/env python3
"""Run the portable sleep engine and health sync XCTest suites, without the app's Apple-only Bluetooth/UI targets."""
import platform
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]

def main():
    swift = shutil.which("swift")
    if not swift:
        raise SystemExit("Install Swift >=5.9 and put swift on PATH")
    with tempfile.TemporaryDirectory(prefix="loxis-sleep-v2-") as local:
        stage = Path(local)
        app = stage / "ios-app"
        def copy(relative):
            dest = stage / relative
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / relative, dest)
        inputs = ROOT / "ios-app/Sources/WearProxy/Health/Engine"
        tests = ROOT / "ios-app/Tests/GW7NetBridgeCoreTests/Health/Engine"
        for folder in (inputs, tests, inputs.parent / "Sync", tests.parent / "Sync"):
            for file in sorted(folder.glob("*.swift")):
                copy(file.relative_to(ROOT))
        # No mock radio/Apple framework is substituted on Linux.
        for flavor in ("sleep_stage", "sleep_stage_v2"):
            copy(f"ml/{flavor}/golden_vectors.json")
        if platform.system() == "Darwin":
            model = "ios-app/Models/LoxisSleepStageNetV2.mlpackage"
            shutil.copytree(ROOT / model, stage / model)
        (app / "Package.swift").write_text("""// swift-tools-version: 5.9
import PackageDescription
let package = Package(name: "SleepChecks", platforms: [.macOS(.v13)],
    targets: [.target(name: "WearProxy", path: "Sources/WearProxy"),
              .testTarget(name: "HealthTests", dependencies: ["WearProxy"], path: "Tests")])
""", encoding="utf-8")
        subprocess.run([swift, "test", "--jobs", "3"], cwd=app, check=True)

if __name__ == "__main__":
    main()
