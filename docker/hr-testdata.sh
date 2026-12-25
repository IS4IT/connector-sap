#!/usr/bin/env bash
# Creates or deletes the HR data the live tests of role assignments need, in the SAP client of test.properties.
#
#   docker/hr-testdata.sh create     create what is missing
#   docker/hr-testdata.sh delete     delete all of it
#
# Needs the image of midpoint-testkit (`make image` there) and the Linux build of SAP JCo in docker/jco.
set -euo pipefail

cd "$(dirname "$0")"
IMAGE="${TESTKIT_IMAGE:-midpoint-testkit:0.1.0}"
PROPERTIES=../src/test/resources/test.properties

case "${1:-}" in
    create|delete) ;;
    *) echo "usage: $0 create|delete" >&2; exit 2 ;;
esac
[ -f "$PROPERTIES" ] || { echo "$PROPERTIES is missing, see test.properties.example" >&2; exit 1; }
for file in sapjco3.jar libsapjco3.so; do
    [ -f "jco/$file" ] || { echo "docker/jco/$file is missing" >&2; exit 1; }
done

property() {
    sed -n -E "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$PROPERTIES" | tail -n 1 | tr -d '\r'
}

SAP_HOST="$(property host)"
SAP_SYSTEM_NUMBER="$(property systemNumber)"
SAP_CLIENT="$(property client)"
SAP_USER="$(property user)"
SAP_PASSWORD="$(property password)"
export SAP_HOST SAP_SYSTEM_NUMBER SAP_CLIENT SAP_USER SAP_PASSWORD

echo "$1 HR test data on $SAP_HOST, client $SAP_CLIENT"
docker run --rm \
    -e SAP_HOST -e SAP_SYSTEM_NUMBER -e SAP_CLIENT -e SAP_USER -e SAP_PASSWORD \
    -v "$PWD/jco:/opt/jco:ro" -v "$PWD/hr-testdata:/work/tests:ro" \
    "$IMAGE" --env test-properties --outputdir /results "/work/tests/$1.robot"
