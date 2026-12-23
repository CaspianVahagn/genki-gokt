#!/bin/sh
# Builds the genki-builder image (see builder/Dockerfile). Offline friendly: the gokt binary comes from the host, the base image
# golang:1.27 must be present or pullable.
#   GOKT_BIN=<path>   the gokt binary to bake in (default: gokt from PATH). It must be a static linux binary of the image's arch.
# The tag is genki-builder:<gokt version>, e.g. genki-builder:v0.17.0-alpha.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
gokt=${GOKT_BIN:-$(command -v gokt)}
[ -x "$gokt" ] || { echo "build-image.sh: gokt not found (set GOKT_BIN)" >&2; exit 1; }
version=$("$gokt" --version | sed -n 's/^gokt \(v[^ ]*\).*/\1/p')
[ -n "$version" ] || { echo "build-image.sh: cannot read the version from '$gokt --version'" >&2; exit 1; }
ctx=$(mktemp -d)
trap 'rm -rf "$ctx"' EXIT
cp "$here/Dockerfile" "$ctx/Dockerfile"
cp "$gokt" "$ctx/gokt"
docker build -t "genki-builder:$version" "$ctx"
echo "built genki-builder:$version"
