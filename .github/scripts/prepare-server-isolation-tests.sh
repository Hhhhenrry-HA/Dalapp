#!/usr/bin/env bash
set -euo pipefail

# Hosted Ubuntu images make /usr/share world-writable. The workspace sandbox
# requires a trusted path to the Git toolchain it mounts, even on CI.
stat -c '%a %U %n' /usr/share /usr/share/git-core
sudo chmod go-w -- /usr/share
sudo find /usr/share/git-core -xdev \( -type d -o -type f \) -exec chmod go-w -- {} +
stat -c '%a %U %n' /usr/share /usr/share/git-core
