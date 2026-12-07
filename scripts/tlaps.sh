#!/usr/bin/env bash
# Checks the TLAPS proof in verification/tla/LockProof.tla.
#
# tlapm 1.6.0-pre needs glibc 2.38; on older hosts this runs it in an Ubuntu 24.04 container.
#   scripts/tlaps.sh                 # whole proof
#   scripts/tlaps.sh --toolbox 40 60 # only the steps between lines 40 and 60 (tlapm's own option)
# TLAPM_HOME: the unpacked tlapm release (default ~/.local/opt/tla/tlapm).
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
tlapm=${TLAPM_HOME:-$HOME/.local/opt/tla/tlapm}
args=(--threads "$(nproc)" --stretch 5 "$@" LockProof.tla)
if "$tlapm/bin/tlapm" --version > /dev/null 2>&1; then
    cd "$root/verification/tla" && exec "$tlapm/bin/tlapm" "${args[@]}"
fi
exec docker run --rm -v "$root/verification/tla":/w -v "$tlapm":/tlapm:ro -w /w ubuntu:24.04 /tlapm/bin/tlapm "${args[@]}"
