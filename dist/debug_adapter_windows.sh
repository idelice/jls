#!/bin/sh
exec "$(dirname "$0")/launch_windows.sh" org.javacs.debug.JavaDebugServer "$@"
