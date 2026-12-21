#!/usr/bin/env bash
set -eu

if ! command -v pwsh >/dev/null 2>&1; then
    printf '%s\n' 'Loxis Watch Setup requires PowerShell 7.4 or later (pwsh).' >&2
    printf '%s\n' 'macOS with Homebrew: brew install --cask powershell' >&2
    printf '%s\n' 'Linux: https://learn.microsoft.com/powershell/scripting/install/installing-powershell-on-linux' >&2
    exit 1
fi

umask 077
setup_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
exec pwsh -NoLogo -NoProfile -File "$setup_dir/setup-watch-unix.ps1" "$@"
