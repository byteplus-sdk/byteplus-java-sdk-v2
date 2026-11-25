#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
module_dir="$(cd "$script_dir/../.." && pwd)"
sdk_dir="$(cd "$module_dir/.." && pwd)"
build_dir="$(mktemp -d "${TMPDIR:-/tmp}/llmshield-java-stream-e2e.XXXXXX")"
trap 'rm -rf "$build_dir"' EXIT

# 使用当前源码独立构建，避免已有 target 权限问题，也不依赖已发布的 SDK。
mkdir -p "$build_dir/byteplus-java-sdk-v2-llmshield/src"
cp "$sdk_dir/pom.xml" "$build_dir/pom.xml"
cp "$module_dir/pom.xml" "$build_dir/byteplus-java-sdk-v2-llmshield/pom.xml"
cp -R "$module_dir/src/main" "$build_dir/byteplus-java-sdk-v2-llmshield/src/main"
mvn -q -f "$build_dir/byteplus-java-sdk-v2-llmshield/pom.xml" compile dependency:build-classpath \
    -Dmdep.outputFile="$build_dir/classpath.txt"

classpath="$build_dir/byteplus-java-sdk-v2-llmshield/target/classes:$(< "$build_dir/classpath.txt")"
javac -encoding UTF-8 -source 8 -target 8 -cp "$classpath" -d "$build_dir" "$script_dir/StreamE2E.java"
java -Dfile.encoding=UTF-8 -cp "$build_dir:$classpath" StreamE2E
