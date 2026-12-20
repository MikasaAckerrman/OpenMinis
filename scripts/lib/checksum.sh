#!/usr/bin/env bash
# [P-39] Shared SHA-256 verification helper for dependency download scripts.
# Keeps a single fail-closed implementation across deps/ and scripts/.
# Usage: source scripts/lib/checksum.sh; verify_sha256 <file> <expected> [label]

sha256_file() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$1" | awk '{print $1}'
    else
        echo "error: sha256sum or shasum is required for checksum verification" >&2
        return 2
    fi
}

verify_sha256() {
    local file="$1"
    local expected="$2"
    local label="${3:-$1}"
    if [ ! -f "$file" ]; then
        echo "error: $label is missing (expected SHA-256 $expected)" >&2
        return 1
    fi
    local actual
    actual="$(sha256_file "$file")" || return 1
    if [ "$actual" != "$expected" ]; then
        echo "error: SHA-256 mismatch for $label" >&2
        echo "  expected: $expected" >&2
        echo "  actual:   $actual" >&2
        return 1
    fi
}
