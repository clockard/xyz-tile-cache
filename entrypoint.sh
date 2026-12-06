#!/bin/sh
TILES_DIR="${XYZ_BASETILEDIRECTORY:-/tmp/tiles}"

CUSTOM_TRUSTSTORE="/tmp/custom-cacerts"
DEFAULT_CACERTS="${JAVA_HOME}/lib/security/cacerts"
# Allow overrides via environment variables
CUSTOM_TRUST_P12="${CUSTOM_TRUST_P12:-/app/certs/truststore.p12}"
CUSTOM_TRUST_P12_PASSWORD="${CUSTOM_TRUST_P12_PASSWORD:-changeit}"

# Only create merged truststore if custom truststore exists
if [ -f "${CUSTOM_TRUST_P12}" ]; then
  echo "Custom truststore found at ${CUSTOM_TRUST_P12}"
  echo "Creating merged JVM truststore..."

  # Copy default JVM truststore
  cp "${DEFAULT_CACERTS}" "${CUSTOM_TRUSTSTORE}"

  # Merge custom PKCS12 truststore into copied cacerts
  keytool -importkeystore \
    -noprompt \
    -srckeystore "${CUSTOM_TRUST_P12}" \
    -srcstoretype PKCS12 \
    -srcstorepass "${CUSTOM_TRUST_P12_PASSWORD}" \
    -destkeystore "${CUSTOM_TRUSTSTORE}" \
    -deststorepass changeit

  # Configure JVM to use merged truststore
  export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} \
-Djavax.net.ssl.trustStore=${CUSTOM_TRUSTSTORE} \
-Djavax.net.ssl.trustStorePassword=changeit \
-Djava.awt.headless=true"

  echo "Merged truststore configured."
else
  echo "No custom truststore found at ${CUSTOM_TRUST_P12}"
  echo "Using default JVM truststore."
fi

# Embedded STYLE-layer renderer (chiitiler). Runs beside the JVM, bound to 127.0.0.1 only
# (bind-localhost.mjs), and is restarted if it exits. Java stays PID 1 via exec so it gets
# the container's stop signal; the renderer goes down with the container.
if [ "${XYZ_RENDER_EMBEDDED:-false}" = "true" ]; then
  # The renderer reads access-controlled layers with this token, which only the cache itself
  # hands out (on the style URLs it gives the renderer), so a per-container random one works.
  if [ -z "${XYZ_RENDER_SERVICE_TOKEN}" ]; then
    XYZ_RENDER_SERVICE_TOKEN=$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')
    export XYZ_RENDER_SERVICE_TOKEN
  fi
  echo "Starting embedded renderer on 127.0.0.1:${CHIITILER_PORT:-3000}"
  (
    cd /opt/renderer || exit 1
    while :; do
      NODE_OPTIONS="--import=/opt/renderer/bind-localhost.mjs" node /opt/renderer/build/main.mjs
      echo "Embedded renderer exited with status $?; restarting in 2s" >&2
      sleep 2
    done
  ) &
fi

exec java ${JAVA_TOOL_OPTIONS} -jar /app/xyz-tile-cache.jar
