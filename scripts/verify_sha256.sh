#!/usr/bin/env bash
# Usage: verify_sha256.sh <file> <url of its published .sha256>. Exits non-zero on mismatch.
set -e
expected="$(curl -fsSL "$2" | awk '{print $1}')"
if command -v sha256sum >/dev/null; then actual="$(sha256sum "$1" | awk '{print $1}')"
else actual="$(shasum -a 256 "$1" | awk '{print $1}')"; fi
if [ -z "$expected" ] || [ "$expected" != "$actual" ]; then
    echo "SHA-256 mismatch for $1: expected '$expected', got '$actual'" >&2
    rm -f "$1"
    exit 1
fi
