#!/usr/bin/env bash
# Renders every catalog symbol with the real Java renderers into build/symlib/*.json (needs maven and a JDK).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/.." && pwd)"
mvn="${MVN:-mvn}"
cd "$root"
"$mvn" -q -o test-compile dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile="$here/build/classpath.txt" 2>/dev/null \
  || { mkdir -p "$here/build"; "$mvn" -q test-compile dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile="$here/build/classpath.txt"; }
rm -rf "$here/build/symlib"
java -Djava.awt.headless=true -cp "$root/target/classes:$root/target/test-classes:$(cat "$here/build/classpath.txt")" \
  cz.maramat.scada.tools.SymbolLibraryExporter "$here/build/symlib" "$@"
