#!/bin/bash
set -eu
# No stale grants when the controller exits.
/usr/bin/wg show wg-isp peers | while read -r pub; do
    /usr/bin/wg set wg-isp peer "$pub" remove
done
