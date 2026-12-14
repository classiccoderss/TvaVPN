#!/usr/bin/env bash
set -euo pipefail

goos="${1:-}"
goarch="${2:-}"
out="${3:-}"
goarm="${4:-}"

if [ -z "$goos" ] || [ -z "$goarch" ] || [ -z "$out" ]; then
    echo "usage: psiphon-build.sh <goos> <goarch> <outdir> [goarm]" >&2
    exit 2
fi

repo="https://github.com/CluvexStudio/psiphon-tunnel-core.git"
branch="shirokhorshid"
commit="2956a96b56fe09b99e72a8eb4bed3e79d29e3543"

if ! command -v go >/dev/null 2>&1; then
    echo "psiphon-build: no go toolchain on PATH" >&2
    exit 1
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

src="$work/psiphon"
if ! git -c core.longpaths=true clone --quiet --depth 50 --branch "$branch" "$repo" "$src"; then
    echo "psiphon-build: cannot reach github" >&2
    exit 1
fi

git -C "$src" checkout --quiet "$commit" 2>/dev/null ||
    echo "psiphon-build: pinned commit is gone, using $branch as it stands" >&2

ext=""
if [ "$goos" = "windows" ]; then
    ext=".exe"
fi

mkdir -p "$out"

(
    cd "$src"
# GOOS=android needs CGO for the Android linker and liblog; the caller sets
# CGO_ENABLED=1 and CC to the NDK clang for that. A GOOS=linux build has the
# glibc interpreter and cannot start on a phone.
    GOOS="$goos" GOARCH="$goarch" GOARM="$goarm" CGO_ENABLED="${CGO_ENABLED:-0}" \
        GOFLAGS=-mod=vendor \
        go build -trimpath -buildmode="${BUILDMODE:-}" -ldflags "-s -w -checklinkname=0" \
        -o "$out/psiphon-tunnel-core$ext" ./ConsoleClient
)

echo "psiphon-build: $goos/$goarch ->"
ls -l "$out/psiphon-tunnel-core$ext"
