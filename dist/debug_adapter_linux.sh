#!/bin/sh
exec "$(dirname "$0")/launch_linux.sh" org.javacs.debug.JavaDebugServer "$@"
