#!/bin/sh
# 基于 Coloop 类编译 hello-time.jar，并安装到 ~/.coloop-java/plugins（或 $COLOOP_HOME/plugins）。
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
classes="$root/backend/target/classes"
cpfile="$root/backend/target/plugin-classpath.txt"
# 插件 API 依赖后端类及其依赖（如 slf4j）：由 Maven 编译后端并导出依赖 classpath
if [ ! -d "$classes" ] || [ ! -f "$cpfile" ]; then
  (cd "$root" && ./mvnw -B -q -pl backend compile dependency:build-classpath -Dmdep.outputFile="$cpfile")
fi
out=$(mktemp -d)
javac --release 25 -proc:none -cp "$classes:$(cat "$cpfile")" -d "$out" $(find "$here/src" -name '*.java')
cp -r "$here/META-INF" "$out/"
jar --create --file "$here/hello-time.jar" -C "$out" .
rm -rf "$out"
dest="${COLOOP_HOME:-$HOME/.coloop-java}/plugins"
mkdir -p "$dest"
cp "$here/hello-time.jar" "$dest/"
echo "installed $dest/hello-time.jar"
