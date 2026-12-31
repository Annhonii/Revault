#!/usr/bin/env bash
# Run from the ROM source root:  bash packages/apps/ReVault/setup.sh
set -euo pipefail

die() { echo "ReVault: $*" >&2; exit 1; }

[ -f build/envsetup.sh ] || die "run this from the ROM source root"
[ -f packages/apps/ReVault/revault.mk ] || die "clone the repo to packages/apps/ReVault first"

PRODUCT_LINE='$(call inherit-product, packages/apps/ReVault/revault.mk)'
POLICY_LINE='SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += packages/apps/ReVault/sepolicy'

rom=""
for d in vendor/voltage vendor/lineage vendor/*; do
    if [ -f "$d/config/common.mk" ]; then rom="$d"; break; fi
done
[ -n "$rom" ] || die "no vendor/<rom>/config/common.mk found"

# A file that already adds sepolicy dirs is known to be read by the board config.
policy_mk=$(grep -rlE '^[[:space:]]*SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS[[:space:]]*\+=' "$rom" --include='*.mk' | sort | head -n1 || true)
if [ -z "$policy_mk" ]; then
    policy_mk=$(ls "$rom"/config/BoardConfig{Voltage,Lineage,Common}.mk 2>/dev/null | head -n1 || true)
fi
[ -n "$policy_mk" ] || die "no board config found in $rom; add this line yourself: $POLICY_LINE"

add() { # file line
    if grep -qxF "$2" "$1"; then
        echo "ReVault: already in $1"
    else
        printf '\n%s\n' "$2" >> "$1"
        echo "ReVault: added to $1"
    fi
}
add "$rom/config/common.mk" "$PRODUCT_LINE"
add "$policy_mk" "$POLICY_LINE"
echo "ReVault: done. Now build your ROM."
