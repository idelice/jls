#!/bin/sh
# JVM options live in jvm.options, shared by every launcher. JLS speaks LSP on stdout, so
# jvm.options sends all JVM log output to stderr.
DIR="$(dirname "$0")"
JAVA_BIN="$DIR/windows/bin/java"
LOGGING_CONFIG="$DIR/windows/conf/logging.properties"
JLS_JVM_DEFAULT_MEM="-Xmx2g -Xms512m -XX:MaxHeapFreeRatio=50 -XX:MinHeapFreeRatio=20 -XX:+UseStringDeduplication"

# AOT cache: pre-warm JIT profiles for faster startup and peak performance.
# Keyed on the server jar and the JVM options: the JVM refuses a cache recorded with other options.
# Flow: 1st launch records a profile (.aotconf); the next launch builds the cache (.aot) and uses it.
AOT_CACHE_DIR="${XDG_CACHE_HOME:-$HOME/.cache}/jls"
AOT_ID=`{ cat "$DIR/classpath/jls.jar" "$DIR/jvm.options"; echo "$JLS_JVM_OPTS"; } 2>/dev/null | cksum | cut -d' ' -f1`
AOT_CACHE_FILE="$AOT_CACHE_DIR/jls-$AOT_ID.aot"
AOT_CONF_FILE="$AOT_CACHE_DIR/jls-$AOT_ID.aotconf"
AOT_MODE=""
AOT_FILE=""
if [ -f "$AOT_CACHE_FILE" ]; then
    AOT_FILE="-XX:AOTCache=$AOT_CACHE_FILE"
elif [ -f "$AOT_CONF_FILE" ]; then
    "$JAVA_BIN" "@$DIR/jvm.options" ${JLS_JVM_OPTS:-$JLS_JVM_DEFAULT_MEM} \
        -XX:AOTMode=create -XX:AOTConfiguration="$AOT_CONF_FILE" \
        -XX:AOTCache="$AOT_CACHE_FILE" -classpath "$DIR/classpath/*" >/dev/null 2>&1
    if [ -f "$AOT_CACHE_FILE" ]; then
        AOT_FILE="-XX:AOTCache=$AOT_CACHE_FILE"
        rm -f "$AOT_CONF_FILE"
    fi
else
    mkdir -p "$AOT_CACHE_DIR"
    rm -f "$AOT_CACHE_DIR"/jls-*.aot "$AOT_CACHE_DIR"/jls-*.aotconf "$AOT_CACHE_DIR"/jls.aot "$AOT_CACHE_DIR"/jls.aotconf
    AOT_MODE="-XX:AOTMode=record"
    AOT_FILE="-XX:AOTConfiguration=$AOT_CONF_FILE"
fi

exec "$JAVA_BIN" "@$DIR/jvm.options" ${JLS_JVM_OPTS:-$JLS_JVM_DEFAULT_MEM} ${AOT_MODE:+"$AOT_MODE"} ${AOT_FILE:+"$AOT_FILE"} -Djava.util.logging.config.file="$LOGGING_CONFIG" -classpath "$DIR/classpath/*" "$@"
