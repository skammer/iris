#!/bin/bash
# Cross-build a private Linux CLI without modifying the ChronosWasm checkout.
# Arguments: source checkout, clean output directory, x86-64 Linux libgcc_s.so.1.
set -euo pipefail
src=$(cd "$1" && pwd)
mkdir "$2"
out=$(cd "$2" && pwd)
cp "$3" "$out/libgcc_s.so.1"
git -C "$src" archive b3a56d8e7b068c4efd01fbabe7182f5d03bb035c Cargo.toml Cargo.lock rust-toolchain.toml vetka | tar x -C "$out"
cd "$out"
python3 - <<'PY'
from pathlib import Path
p=Path("vetka/Cargo.toml")
s=p.read_text()
needle='reqwest = { version = "0.12", features = ["json"] }'
assert needle in s
p.write_text(s.replace(needle,'reqwest = { version = "0.12", default-features = false, features = ["json", "rustls-tls"] }'))
PY
rustup target add x86_64-unknown-linux-gnu --toolchain 1.95.0
uv pip install --target "$out/zig" ziglang==0.14.1
export IRIS_BUILD_DIR="$out"
cat > cc <<'CC'
#!/bin/bash
args=()
for arg in "$@"; do
 case "$arg" in --target=*|-Wl,--as-needed|-Wl,-z,relro,-z,now|-Wl,-Bstatic|-Wl,-Bdynamic|-lgcc_s) continue;; esac
 args+=("$arg")
done
exec "$IRIS_BUILD_DIR/zig/ziglang/zig" cc -target x86_64-linux-gnu "${args[@]}" "$IRIS_BUILD_DIR/libgcc_s.so.1"
CC
cat > ar <<'AR'
#!/bin/sh
exec "$IRIS_BUILD_DIR/zig/ziglang/zig" ar "$@"
AR
chmod 700 cc ar
export ZIG_GLOBAL_CACHE_DIR="$out/zig/cache"
export CC_x86_64_unknown_linux_gnu="$out/cc" AR_x86_64_unknown_linux_gnu="$out/ar"
export CARGO_TARGET_X86_64_UNKNOWN_LINUX_GNU_LINKER="$out/cc"
export CARGO_PROFILE_DEV_DEBUG=0 CARGO_INCREMENTAL=0
cargo build --no-default-features --target x86_64-unknown-linux-gnu --jobs 5
shasum -a 256 target/x86_64-unknown-linux-gnu/debug/vetka
