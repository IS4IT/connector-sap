#!/usr/bin/env bash
# Copyright (c) 2026 IS4IT
#
# Build the SAP connector bundle, copy it (and SAP JCo, if provided) into the
# running mp_server container, and restart it so the connector is picked up.
#
# Why not bind-mount? Single-file bind mounts on Colima / Docker Desktop / macOS
# are flaky once symlinks or named-volume nesting enter the picture. docker cp +
# restart is unambiguous and works the same on every host.
#
# SAP JCo (Linux build) is optional for the script but REQUIRED for the connector
# to actually instantiate. Place sapjco3.jar and libsapjco3.so in docker/jco/
# (see docker/README.md). They are copied into $MIDPOINT_HOME/lib.
#
# It also renders docker/connector-template.xml from src/test/resources/test.properties
# (single source of truth for the connection + table settings) and drops the result into
# $MIDPOINT_HOME/post-initial-objects/, so midPoint imports the SAP resource template on
# the (re)start below. Concrete test resources can then inherit from it via <super>.
#
# Pass --no-build to skip the Maven build.
#
# Usage (from any directory):
#   docker/deploy-connector.sh
#   docker/deploy-connector.sh --no-build

set -euo pipefail

# bash >=5.2 expands '&' in a ${var//pat/repl} replacement to the matched text, which
# would corrupt the XML escaping and token substitution below (any '&' in a value, e.g.
# the '&amp;'/'&lt;' we emit). Turn it off so '&' stays literal (no-op on older bash).
shopt -u patsub_replacement 2>/dev/null || true

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd -P)
PROJECT_DIR=$(cd "${SCRIPT_DIR}/.." && pwd -P)
COMPOSE_FILE="${SCRIPT_DIR}/docker-compose.yml"
SERVICE=mp_server
TARGET_CONNECTORS=/opt/midpoint/var/icf-connectors
TARGET_LIB=/opt/midpoint/var/lib

build=true
if [[ "${1:-}" == "--no-build" ]]; then
    build=false
fi

if $build; then
    echo "==> Building connector bundle"
    (cd "${PROJECT_DIR}" && mvn -ntp -B package -DskipTests)
fi

# The assembly (appendAssemblyId=false) makes target/connector-sap-<version>.jar
# the bundle, while connector-sap-<version>-bundle.jar would be a secondary one.
# Use -E (extended regex) for the alternation: BSD/macOS grep does not support the GNU \| operator.
BUNDLE=$(ls -1t "${PROJECT_DIR}"/target/connector-sap-*.jar 2>/dev/null | grep -vE -- '-(sources|javadoc)' | head -1)
if [[ -z "${BUNDLE}" ]]; then
    echo "ERROR: no built connector bundle found under ${PROJECT_DIR}/target/" >&2
    exit 1
fi
echo "==> Using ${BUNDLE}"

CONTAINER=$(docker compose -f "${COMPOSE_FILE}" ps -q "${SERVICE}")
if [[ -z "${CONTAINER}" ]]; then
    echo "ERROR: ${SERVICE} container is not running. Start the stack first:" >&2
    echo "       docker compose -f ${COMPOSE_FILE} up -d" >&2
    exit 1
fi

echo "==> Deploying connector bundle into ${TARGET_CONNECTORS}"
docker exec "${CONTAINER}" sh -c "mkdir -p '${TARGET_CONNECTORS}' && rm -f '${TARGET_CONNECTORS}'/connector-sap-*.jar"
docker cp "${BUNDLE}" "${CONTAINER}:${TARGET_CONNECTORS}/$(basename "${BUNDLE}")"

# SAP JCo (Linux): jar onto the classpath, native lib where LD_LIBRARY_PATH points.
JCO_DIR="${SCRIPT_DIR}/jco"
if [[ -f "${JCO_DIR}/sapjco3.jar" ]]; then
    echo "==> Deploying SAP JCo jar into ${TARGET_LIB}"
    docker exec "${CONTAINER}" sh -c "mkdir -p '${TARGET_LIB}'"
    docker cp "${JCO_DIR}/sapjco3.jar" "${CONTAINER}:${TARGET_LIB}/sapjco3.jar"
else
    echo "WARN: ${JCO_DIR}/sapjco3.jar not found - the SAP connector will not load until JCo is provided (see docker/README.md)" >&2
fi
if [[ -f "${JCO_DIR}/libsapjco3.so" ]]; then
    echo "==> Deploying SAP JCo native library into ${TARGET_LIB}"
    docker cp "${JCO_DIR}/libsapjco3.so" "${CONTAINER}:${TARGET_LIB}/libsapjco3.so"
else
    echo "WARN: ${JCO_DIR}/libsapjco3.so (Linux native lib) not found - SAP connectivity will fail until provided" >&2
fi

# --- Resource templates: merge each properties file into its template, stage for import ----
# midPoint imports objects placed in $MIDPOINT_HOME/post-initial-objects at startup, so the restart
# below makes the rendered templates available. Every key in the properties file becomes a <cfg:KEY>
# connector configuration property (single source of truth, not duplicated in XML):
#   - keys starting with "test." or "midpoint." are harness/rig-only and skipped
#   - r3name maps to the connector's "systemId" property
#   - password is emitted as a clearValue (midPoint encrypts it on import)
#   - a value containing ';' is multi-valued and becomes repeated <cfg:KEY> elements
# Generated properties replace same-named defaults in the template; extra ones are appended.
# The SAP-UM and SAP-HCM resources use SEPARATE properties files, so the two connectors can point at
# different SAP systems. The HCM file is optional: if it is absent, only the SAP-UM resource is staged.
PROPS="${PROJECT_DIR}/src/test/resources/test.properties"       # also read below for the midpoint.* REST creds
PROPS_HCM="${PROJECT_DIR}/src/test/resources/test_hcm.properties"
TARGET_POST_INITIAL=/opt/midpoint/var/post-initial-objects
CONFIG_TOKEN='@SAP_CONFIG_PROPERTIES@'   # marker in a template where generated props go

# docker cp keeps the host's numeric owner and mode, but midPoint 4.11+ runs as UID 1000. Hand the
# file over to that user instead of making it world-readable: a rendered resource holds the SAP
# password in clear text.
own_by_midpoint() {
    docker exec -u 0 "${CONTAINER}" chown 1000:1000 "$@"
}

trim() { local s=$1; s="${s#"${s%%[![:space:]]*}"}"; s="${s%"${s##*[![:space:]]}"}"; printf '%s' "$s"; }
xml_escape() { local s=$1; s=${s//&/&amp;}; s=${s//</&lt;}; s=${s//>/&gt;}; printf '%s' "$s"; }

# render_resource <template> <props-file> <post-initial-file> <label>
# No-op (with a note) when the template or its properties file is missing, so a rig without HCM
# credentials still deploys the SAP-UM resource.
render_resource() {
    local template=$1 props=$2 out_file=$3 label=$4
    if [[ ! -f "${template}" ]]; then
        echo "WARN: ${template} missing - skipping ${label} resource" >&2
        return 0
    fi
    if [[ ! -f "${props}" ]]; then
        echo "==> ${label}: $(basename "${props}") not present - skipping its resource (optional)"
        return 0
    fi
    local -a gen_lines=() del_args=() segs=()
    local -A have=()
    local line key val cfg seg
    while IFS= read -r line || [[ -n "${line}" ]]; do
        line=${line%$'\r'}
        [[ "${line}" =~ ^[[:space:]]*# ]] && continue           # comment
        [[ "${line}" != *=* ]] && continue                      # not a key=value line
        key=$(trim "${line%%=*}")
        val=$(trim "${line#*=}")
        [[ -z "${key}" || -z "${val}" ]] && continue            # skip empty key/value
        [[ "${key}" == test.* || "${key}" == midpoint.* ]] && continue   # harness/rig-only keys
        cfg="${key}"; [[ "${cfg}" == "r3name" ]] && cfg="systemId"        # property-name mapping
        have["${cfg}"]=1
        if [[ "${cfg}" == "password" ]]; then
            del_args+=(-e "/<cfg:password>/,/<\/cfg:password>/d")
            gen_lines+=("            <cfg:password>")
            gen_lines+=("                <t:clearValue>$(xml_escape "${val}")</t:clearValue>")
            gen_lines+=("            </cfg:password>")
        else
            del_args+=(-e "/<cfg:${cfg}>/d")
            IFS=';' read -r -a segs <<< "${val}"                # ';' = multi-value delimiter
            for seg in "${segs[@]}"; do
                seg=$(trim "${seg}"); [[ -z "${seg}" ]] && continue
                gen_lines+=("            <cfg:${cfg}>$(xml_escape "${seg}")</cfg:${cfg}>")
            done
        fi
    done < "${props}"

    # a usable resource needs at least these (systemId originates from r3name)
    local missing="" need
    for need in host systemNumber systemId client user password; do
        [[ -z "${have[${need}]:-}" ]] && missing+=" ${need}"
    done
    missing=${missing/ systemId/ r3name}
    if [[ -n "${missing}" ]]; then
        echo "WARN: $(basename "${props}") has no value for:${missing} - skipping ${label} resource" >&2
        return 0
    fi

    local gen rendered tmp_render
    gen=$(printf '%s\n' "${gen_lines[@]}"); gen=${gen%$'\n'}
    # drop any template default that the properties file overrides, then inject generated props
    if ((${#del_args[@]})); then
        rendered=$(sed "${del_args[@]}" "${template}")
    else
        rendered=$(cat "${template}")
    fi
    rendered=${rendered//${CONFIG_TOKEN}/$gen}
    if [[ "${rendered}" == *"${CONFIG_TOKEN}"* ]]; then
        echo "WARN: ${CONFIG_TOKEN} marker not found/replaced in ${template} - check the template" >&2
    fi
    tmp_render=$(mktemp)
    printf '%s\n' "${rendered}" > "${tmp_render}"
    echo "==> Deploying ${label} resource into ${TARGET_POST_INITIAL} (${#have[@]} cfg properties from $(basename "${props}"))"
    docker exec "${CONTAINER}" sh -c "mkdir -p '${TARGET_POST_INITIAL}'"
    docker cp "${tmp_render}" "${CONTAINER}:${TARGET_POST_INITIAL}/${out_file}"
    own_by_midpoint "${TARGET_POST_INITIAL}/${out_file}"
    rm -f "${tmp_render}"
}

render_resource "${SCRIPT_DIR}/connector-template.xml"     "${PROPS}"     sap-connector-template.xml     "SAP-UM"
render_resource "${SCRIPT_DIR}/connector-hcm-template.xml" "${PROPS_HCM}" sap-hcm-connector-template.xml "SAP-HCM"

# --- Force fresh connector schemas (must run BEFORE the restart, while the old server is still up) ---
# midPoint builds a ConnectorType's configuration schema once per connector key (bundle + version +
# class) and does NOT rebuild it on restart when the version is unchanged - e.g. a -SNAPSHOT. So a
# config-schema change in a rebuilt bundle stays invisible in the GUI (and via REST) until the cached
# ConnectorType is removed. Delete this bundle's SAP connectors via REST now; on the restart below
# midPoint rediscovers them and builds the schema from the freshly-copied JAR. The resource template
# references the connector by a filter (connectorType=... and available=true), not a fixed OID, so it
# re-resolves to the rediscovered object. Best-effort and non-fatal: skipped if midPoint is unreachable
# (cold stack / first deploy), and a connector that refuses to delete simply keeps its old schema.
MP_PORT=$(grep -E '^MP_PORT=' "${SCRIPT_DIR}/.env" 2>/dev/null | cut -d= -f2 | tr -d '[:space:]' || true)
MP_PORT=${MP_PORT:-8080}
mp_prop() {   # read a midpoint.* override from test.properties (else empty), set -e safe
    local v=""
    if [[ -f "${PROPS}" ]]; then
        v=$(grep -E "^${1}=" "${PROPS}" 2>/dev/null | head -1 | cut -d= -f2- | tr -d '[:space:]' || true)
    fi
    printf '%s' "${v}"
}
MP_URL=$(mp_prop midpoint.url);       MP_URL=${MP_URL:-http://localhost:${MP_PORT}/midpoint}
MP_USER=$(mp_prop midpoint.user);     MP_USER=${MP_USER:-administrator}
MP_PASS=$(mp_prop midpoint.password); MP_PASS=${MP_PASS:-T3stPw890uio}
MP_REST="${MP_URL%/}/ws/rest"

if curl -fsS -o /dev/null --max-time 5 -u "${MP_USER}:${MP_PASS}" -H 'Accept: application/xml' "${MP_REST}/connectors" 2>/dev/null; then
    # tr each '<' to a newline so every tag is on its own line, then pair each object's oid with its
    # connectorType (the opening <...object oid="..."> line always precedes its <connectorType> line).
    sap_oids=$(curl -fsS --max-time 20 -u "${MP_USER}:${MP_PASS}" -H 'Accept: application/xml' "${MP_REST}/connectors" 2>/dev/null \
        | tr '<' '\n' \
        | grep -oE 'object oid="[0-9a-f-]{36}"|connectorType>com\.evolveum\.polygon\.connector\.sap\.[A-Za-z]+' \
        | awk '/^object oid=/ { oid = substr($0, 13, 36) } /^connectorType>/ { print oid }' \
        | sort -u || true)
    if [[ -n "${sap_oids}" ]]; then
        echo "==> Removing cached SAP ConnectorType objects so their schema is rebuilt from the new bundle"
        for oid in ${sap_oids}; do
            code=$(curl -sS -o /dev/null -w '%{http_code}' -X DELETE --max-time 30 -u "${MP_USER}:${MP_PASS}" "${MP_REST}/connectors/${oid}" 2>/dev/null || echo "000")
            echo "    DELETE connector ${oid} -> HTTP ${code}"
        done
    else
        echo "==> No existing SAP connectors found to refresh"
    fi
else
    echo "==> midPoint not reachable at ${MP_REST} - skipping connector cache refresh (built fresh on start)"
fi

echo "==> Restarting ${SERVICE}"
docker compose -f "${COMPOSE_FILE}" restart "${SERVICE}"

echo "==> Done. Tail logs with:"
echo "    docker compose -f ${COMPOSE_FILE} logs -f ${SERVICE}"
