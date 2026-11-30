#!/bin/sh
set -eu

mkdir -p dist
cp server.js index.html package.json run.sh dist/
chmod 755 dist/run.sh
