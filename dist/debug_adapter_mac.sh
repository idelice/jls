#!/bin/sh
exec "$(dirname "$0")/launch_mac.sh" org.javacs.debug.JavaDebugServer "$@"
