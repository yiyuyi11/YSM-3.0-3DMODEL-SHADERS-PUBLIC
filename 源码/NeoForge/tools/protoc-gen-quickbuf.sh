#!/bin/sh
# POSIX counterpart of protoc-gen-quickbuf.cmd: protoc runs the quickbuf generator through this (generateYsmProtocol).
exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" -jar "$(dirname "$0")/protoc-gen-quickbuf.jar" "$@"
