#!/bin/sh
# Start the Lattice server. Needs JDK 26 on PATH (or set JAVA=/path/to/java).
cd "$(dirname "$0")"
exec "${JAVA:-java}" -Xmx${LATTICE_XMX:-4G} --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED \
  -cp "patches/*:lib/*" io.github.mainulf.lattice.Launch nogui "$@"
