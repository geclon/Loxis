#!/usr/bin/env bash
set -euo pipefail

app_path="$1"
output_path="$2"
source_dir="$(cd "$(dirname "$0")/.." && pwd)"
output_dir="$(cd "$(dirname "$output_path")" && pwd)"
output_path="$output_dir/$(basename "$output_path")"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/Payload"
cp -R "$app_path" "$work/Payload/"
app="$work/Payload/Loxis.app"
files="$app/PlugIns/DriveFiles.appex"
share="$app/PlugIns/DriveShare.appex"
widgets="$app/PlugIns/WatchBatteryWidgets.appex"

# The input IPA must carry explicit entitlements for SideStore to request the
# corresponding App Group from Apple. Resolve Xcode variables before ad-hoc signing.
python3 - "$source_dir" "$work" "$app" <<'PY'
import pathlib
import plistlib
import sys

sources, work, app = map(pathlib.Path, sys.argv[1:])
def read(path):
    with path.open("rb") as handle:
        return plistlib.load(handle)

host = read(app / "Info.plist")
app_id = host["CFBundleIdentifier"]
group = f"group.{app_id}.drive"
for name, suffix in (
    ("DriveFiles", "com.apple.fileprovider-nonui"),
    ("DriveShare", "com.apple.share-services"),
    ("WatchBatteryWidgets", "com.apple.widgetkit-extension"),
):
    info = read(app / "PlugIns" / (name + ".appex") / "Info.plist")
    assert info["CFBundleIdentifier"] == app_id + "." + name, name
    assert info["CFBundleVersion"] == host["CFBundleVersion"], name
    assert info["NSExtension"]["NSExtensionPointIdentifier"] == suffix, name
    if name == "DriveFiles":
        assert info["NSExtension"]["NSExtensionFileProviderDocumentGroup"] == group

for name in ("App", "Extension", "Widgets"):
    folder = "Widgets" if name == "Widgets" else "DriveExtensions"
    ent = read(sources / folder / (name + ".entitlements"))
    assert ent.get("com.apple.security.application-groups") == ["group.$(DRIVE_APP_ID).drive"], name
    ent["com.apple.security.application-groups"] = [group]
    with (work / (name + ".plist")).open("wb") as handle:
        plistlib.dump(ent, handle)
print(f"Packaging {app_id} build {host['CFBundleVersion']} with three extensions")
PY

codesign --force --sign - --timestamp=none --entitlements "$work/Widgets.plist" "$widgets"
codesign --force --sign - --timestamp=none --entitlements "$work/Extension.plist" "$files"
codesign --force --sign - --timestamp=none --entitlements "$work/Extension.plist" "$share"
codesign --force --sign - --timestamp=none --entitlements "$work/App.plist" "$app"
codesign --verify --deep --strict "$app"

# Verify that the signature carries the same group in the host and all three
# extensions. SideStore will replace these ad-hoc signatures on installation.
for name in Loxis DriveFiles DriveShare WatchBatteryWidgets; do
    bundle="$app"
    if [[ "$name" != Loxis ]]; then
        bundle="$app/PlugIns/$name.appex"
    fi
    codesign -d --entitlements :- "$bundle" > "$work/$name.entitlements"
done
python3 - "$work" <<'PY'
import pathlib
import plistlib
import sys

base = pathlib.Path(sys.argv[1])
with (base / "Extension.plist").open("rb") as handle:
    expected = plistlib.load(handle)["com.apple.security.application-groups"]
for name in ("Loxis", "DriveFiles", "DriveShare", "WatchBatteryWidgets"):
    with (base / (name + ".entitlements")).open("rb") as handle:
        signed = plistlib.load(handle)
    assert signed["com.apple.security.application-groups"] == expected, name
    assert (signed.get("com.apple.developer.healthkit") is True) == (name == "Loxis"), name
print("Shared App Group signature requests verified")
PY

(cd "$work" && zip -qry "$output_path" Payload)
unzip -tq "$output_path"
