#!/bin/sh
set -eu
exec python3 -B /app/server.py >> /var/log/alerthub_container.log 2>&1
