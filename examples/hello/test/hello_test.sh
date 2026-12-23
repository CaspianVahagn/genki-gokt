#!/bin/sh
# Runs hello.sh and checks its output. Exits 1 on a mismatch.
set -eu
dir=$(cd "$(dirname "$0")/.." && pwd)
got=$(sh "$dir/hello.sh" genki)
want="hello, genki"
if [ "$got" != "$want" ]; then
  echo "FAIL: got '$got', want '$want'" >&2
  exit 1
fi
echo "ok: hello.sh"
