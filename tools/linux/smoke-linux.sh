#!/bin/sh
set -eu

root=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
vm="$root/bin/vmp"
tmp=$(mktemp -d)
trap 'rm -f "$program"; rmdir "$tmp"' EXIT
program="$tmp/test program.vmp"

expect() {
    expected=$1
    shift
    actual=$("$@")
    if [ "$actual" != "$expected" ]; then
        printf 'Expected %s, got %s\n' "$expected" "$actual" >&2
        exit 1
    fi
}

expect 9 "$vm"
expect "0x35 I2C operand=none" "$vm" opcodes 0x35
"$vm" verify --args 1 --assigned --refs "$root/examples/narrow/main.xyj" >/dev/null
expect -1071010800 "$vm" run -O1 "$root/examples/narrow/main.xyj" 100000
version=$("$vm" --version)
expect "$version" "$vm" -V
test -f "$root/lib/${version% *}-${version#* }.jar"
source="$root/examples/main.xyj"
expected="Results
Ada: 95 (A)
Lin: 60 (B)
Kai: 46 (C)
Passed: 2/3
2"
"$vm" check "$source"
expect "$expected" "$vm" run --verify --check-heap "$source"
"$vm" compile -O1 "$source" "$program"
"$vm" inspect "$program" | grep '^format=v3 '
"$vm" verify "$program"
expect "$expected" "$vm" run --verify "$program"
"$vm" test --check-heap "$source" | grep -Fx 'Tests: passed=4 failed=0 errors=0'
printf '%s\n' 'LOAD 0' 'PUSH 3' 'MUL' | expect -12 "$vm" run - -4
echo "VMP smoke test passed"
