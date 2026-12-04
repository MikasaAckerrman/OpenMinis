#!/bin/bash
# Fail unless every LOAD segment of each FILE is aligned to at least MIN_ALIGN
# bytes. The page size is passed to the linker by hand at every build site
# here (cargo driving the clang driver and proot's makefile are custom build
# systems, which no NDK build-system default covers): a 4 KB-aligned ELF does
# not load on a 16 KB-page device, while the other way round is free.
#
# usage: elf_check.sh READELF MIN_ALIGN FILE...
#   READELF   llvm-readelf of the NDK the files were built with
#   MIN_ALIGN  decimal or 0x-hex, e.g. 16384
#
# A file whose LOAD lines cannot be read fails as well: the check must not
# pass on silence.

set -e

readelf="$1"; min="$2"; shift 2

for f in "$@"; do
    # The program headers print as a GNU table (Type … Flags Align), so the
    # alignment is the last column of each LOAD line.
    aligns=$("$readelf" -lW "$f" | awk '/^  LOAD / { print $NF }' | sort -u)
    echo "$f: LOAD alignment $(echo $aligns | tr '\n' ' ')"
    if [ -z "$aligns" ]; then
        echo "elf_check: no LOAD segment could be read from $f" >&2
        exit 1
    fi
    for a in $aligns; do
        if [ "$((a))" -lt "$((min))" ]; then
            echo "elf_check: $f has a LOAD segment aligned to $a, below $min" >&2
            exit 1
        fi
    done
done
