#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [[ ! -d target/benchmark-1.9.4 ]]; then
    mkdir -p target
    curl -fsSL https://codeload.github.com/google/benchmark/tar.gz/refs/tags/v1.9.4 -o target/benchmark.tar.gz
    echo "b334658edd35efcf06a99d9be21e4e93e092bd5f95074c1673d5c8705d95c104  target/benchmark.tar.gz" | sha256sum -c
    tar xf target/benchmark.tar.gz -C target
fi
# GCC module dependency scanning rejects __COUNTER__ inside #if. The
# benchmark header provides an equivalent __LINE__ fallback for this case.
sed -i "s/^#if defined(__COUNTER__) .*/#if 0/" target/benchmark-1.9.4/include/benchmark/benchmark.h
mcpp run kernels -- "$@"
