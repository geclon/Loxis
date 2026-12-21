"""Assemble a local release or an explicitly unsigned CI preview. Never signs or uploads."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import plistlib
import re
import shutil
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
STANDARD = "Loxis.ipa"
DRIVE = "Loxis-Drive-SideStore.ipa"
WATCH = "Loxis-WearOS.apk"
ARCHIVE = "Loxis-Watch.zip"


def signer(apk):
    tool = shutil.which("apksigner")
    if not tool:
        raise SystemExit("Put Android SDK build-tools on PATH for apksigner.")
    output = subprocess.check_output([tool, "verify", "--print-certs", str(apk)], text=True)
    fingerprints = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]{64})$", output, re.M)
    if not fingerprints:
        raise SystemExit(f"Missing signing certificate for {apk.name}")
    return sorted(fingerprints)


def check_ipa(ipa, expected_extensions):
    with zipfile.ZipFile(ipa) as z:
        root = "Payload/Loxis.app/"
        info = plistlib.loads(z.read(root + "Info.plist"))
        extensions = {p.split("/")[3] for p in z.namelist()
                      if re.fullmatch(root + r"PlugIns/[^/]+\.appex/Info\.plist", p)}
        if extensions != expected_extensions or z.testzip():
            raise SystemExit(f"Invalid extensions or corrupt archive in {ipa.name}")
        return info


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="Both IPAs and app-release-unsigned.apk from one CI run")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--unsigned-preview", action="store_true")
    mode.add_argument("--signed-apk", type=Path, help="Locally signed version of the CI APK")
    parser.add_argument("--previous-apk", type=Path, help="Trusted previous official APK to check upgrade signing")
    args = parser.parse_args()
    folder = args.directory
    if args.signed_apk and not args.previous_apk:
        parser.error("Pass --previous-apk to verify update compatibility.")

    feed = json.loads((ROOT / "docs/sidestore.json").read_text(encoding="utf-8"))
    app = feed["apps"][0]
    version = app["versions"][0]
    widgets = {"WatchBatteryWidgets.appex"}
    standard = check_ipa(folder / STANDARD, widgets)
    drive = check_ipa(folder / DRIVE, widgets | {"DriveFiles.appex", "DriveShare.appex"})
    tag = standard["LoxisReleaseTag"]
    expected = {
        "CFBundleIdentifier": app["bundleIdentifier"],
        "CFBundleShortVersionString": version["version"],
        "CFBundleVersion": version["buildVersion"],
        "LoxisReleaseTag": tag,
        "LoxisGitSHA": standard["LoxisGitSHA"],
    }
    if any(info.get(k) != v for info in (standard, drive) for k, v in expected.items()):
        raise SystemExit("IPA version, identifier or source commit mismatch.")
    if version["downloadURL"] != f"https://github.com/geclon/Loxis/releases/download/{tag}/{STANDARD}":
        raise SystemExit("SideStore must point to the matching standard IPA.")
    gradle = (ROOT / "wear-app/app/build.gradle.kts").read_text(encoding="utf-8")
    if f'versionName = "{tag[1:]}"' not in gradle:
        raise SystemExit("Wear OS version mismatch.")

    unsigned = folder / "app-release-unsigned.apk"
    if args.signed_apk:
        if signer(args.signed_apk) != signer(args.previous_apk):
            raise SystemExit("APK signer differs from the previous release.")
        with zipfile.ZipFile(unsigned) as original, zipfile.ZipFile(args.signed_apk) as signed:
            if any(signed.read(name) != original.read(name) for name in original.namelist()):
                raise SystemExit("Signed APK content differs from CI.")
    else:
        print("UNSIGNED PREVIEW ONLY. Re-run with --signed-apk and --previous-apk before distribution.")
    apk = args.signed_apk or unsigned
    if apk.resolve() != (folder / WATCH).resolve():
        shutil.copyfile(apk, folder / WATCH)
    with zipfile.ZipFile(folder / ARCHIVE, "w", zipfile.ZIP_DEFLATED) as z:
        z.write(folder / WATCH, WATCH)
        for name in ("setup-watch.bat", "setup-watch.sh", "setup-watch-unix.ps1"):
            data = (ROOT / "tools" / name).read_bytes().replace(b"\r\n", b"\n")
            if name.endswith(".bat"):
                data = data.replace(b"\n", b"\r\n")
            z.writestr(name, data)
        for name in ("LICENSE", "NOTICE.md", "THIRD_PARTY_NOTICES.md"):
            z.write(ROOT / name, name)
        for path in sorted((ROOT / "LICENSES").rglob("*")):
            if path.is_file():
                z.write(path, path.relative_to(ROOT))
    with (folder / "SHA256SUMS.txt").open("w", encoding="ascii", newline="\n") as out:
        for name in (STANDARD, DRIVE, WATCH, ARCHIVE):
            digest = hashlib.sha256((folder / name).read_bytes()).hexdigest()
            out.write(f"{digest}  {name}\n")
    version["size"] = (folder / STANDARD).stat().st_size
    version["date"] = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    (folder / "sidestore.json").write_text(json.dumps(feed, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"{tag} from {standard['LoxisGitSHA']} staged in {folder}")


if __name__ == "__main__":
    main()
