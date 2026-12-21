#!/bin/sh
set -eu
version=${VERSION:-0.4.0}
prefix=${PREFIX:-"$HOME/.local"}
printf '%s\n' "$version" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+$' || exit 2
case "$version" in *[!0-9.]*) exit 2 ;; esac
case "$prefix" in /*) ;; *) echo "PREFIX must be an absolute path." >&2; exit 2 ;; esac
jar="devskipper-$version.jar"
launcher="$prefix/bin/devskipper"
lib="$prefix/lib/devskipper"
base="https://github.com/hariharansubburaj20-bot/DevSkipper/releases/download/v$version"
if [ -L "$launcher" ] || { [ -e "$launcher" ] && ! grep -qx '# DevSkipper launcher' "$launcher"; }; then
    echo "Refusing to replace $launcher. Choose a different PREFIX." >&2
    exit 1
fi
mkdir -p "$prefix/bin" "$lib"
work=$(mktemp -d "$lib/.install.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
for asset in SHA256SUMS "$jar"; do
    if [ -n "${ASSET_DIR:-}" ]; then
        cp "$ASSET_DIR/$asset" "$work/$asset"
    else
        curl --proto '=https' --proto-redir '=https' -fsSL "$base/$asset" -o "$work/$asset"
    fi
done
if command -v sha256sum >/dev/null 2>&1; then
    digest=$(sha256sum "$work/$jar")
else
    digest=$(shasum -a 256 "$work/$jar")
fi
grep -Fxq "${digest%% *}  $jar" "$work/SHA256SUMS" || { echo 'SHA-256 mismatch. Nothing installed.' >&2; exit 1; }
[ "$(java -jar "$work/$jar" --version)" = "DevSkipper $version" ] || { echo 'Verify Java 21 and the release version.' >&2; exit 1; }
cat > "$work/launcher" <<EOF
#!/bin/sh
# DevSkipper launcher
exec java -jar "\$(dirname "\$0")/../lib/devskipper/$jar" "\$@"
EOF
chmod 755 "$work/launcher"
if [ -e "$lib/$jar" ] || [ -L "$lib/$jar" ]; then
    cmp -s "$work/$jar" "$lib/$jar" || { echo "Unexpected file at $lib/$jar." >&2; exit 1; }
else
    mv "$work/$jar" "$lib/$jar"
fi
mv -f "$work/launcher" "$launcher"
printf 'Installed %s\nAdd %s/bin to PATH and run devskipper --version.\n' "$launcher" "$prefix"
