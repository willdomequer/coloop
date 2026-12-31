#!/bin/sh
# Build hello-time.jar against the Coloop classes and install it into ~/.coloop-java/plugins (or $COLOOP_HOME/plugins).
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../../.." && pwd)
[ -d "$root/target/classes" ] || (cd "$root" && ./mvnw -B -q compile)
out=$(mktemp -d)
javac --release 25 -proc:none -cp "$root/target/classes" -d "$out" $(find "$here/src" -name '*.java')
cp -r "$here/META-INF" "$out/"
jar --create --file "$here/hello-time.jar" -C "$out" .
rm -rf "$out"
dest="${COLOOP_HOME:-$HOME/.coloop-java}/plugins"
mkdir -p "$dest"
cp "$here/hello-time.jar" "$dest/"
echo "installed $dest/hello-time.jar"
