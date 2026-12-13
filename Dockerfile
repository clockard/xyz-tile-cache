# Alpine 3.24 (latest patch). 3.25 works too but its BusyBox 1.38 has unfixed HIGH CVEs
# (CVE-2026-38753/38754/38755); move once BusyBox ships a fix.
ARG JRE_IMAGE=alpine:3.24.4
# Embedded STYLE renderer bundle (see the renderer-build stage).
ARG CHIITILER_IMAGE=ghcr.io/kanahiro/chiitiler:v2.0.6@sha256:c9da4d4ab74b3a88fcfa2eafaa25381ba188a39e2dee7fbe22075fb3267cd52f

# ── Stage 1: build go-pmtiles CLI ─────────────────────────────────────────────
# Latest Go 1.27.x patch: Go standard-library CVEs are fixed by moving to the newest patch.
FROM golang:1.27.5-alpine AS builder
ARG PMTILES_VERSION=1.31.2
RUN apk add --no-cache git
RUN git clone --depth=1 --branch v${PMTILES_VERSION} https://github.com/protomaps/go-pmtiles /src
WORKDIR /src
# go-pmtiles' own go.mod pins old versions of these (indirect) modules, several with known CVEs
# (x/net, x/crypto, x/text, grpc-go, otel, go-jose, mongo-driver, the AWS S3 SDK). Raise them to
# their latest releases; refresh the versions whenever this stage is touched or a scan flags the
# pmtiles binary, and drop the overrides once a go-pmtiles release requires them itself.
# grpc-go was held at 1.83.2 for GO-2026-6443 (CVE-2026-84445 regressed in 1.84 dev builds);
# released 1.85.0+ carry the fix.
# x/crypto and x/net are only indirect dependencies here, so they must be the LAST go get (combined
# into a single invocation so neither clobbers the other): `go mod tidy`/subsequent `go get` calls
# recompute the module graph and drop indirect version pins that aren't backed by a direct
# requirement, silently reverting to whatever lower version other deps demand.
RUN go get go.opentelemetry.io/otel/sdk@v1.48.0 \
 && go get golang.org/x/text@v0.45.0 \
 && go get google.golang.org/grpc@v1.86.0 \
 && go get github.com/aws/aws-sdk-go-v2/aws/protocol/eventstream@v1.7.30 \
 && go get github.com/aws/aws-sdk-go-v2/service/s3@v1.118.1 \
 && go get go.mongodb.org/mongo-driver@v1.17.10 \
 && go get github.com/go-jose/go-jose/v4@v4.1.9 \
 && go get golang.org/x/crypto@v0.61.0 golang.org/x/net@v0.65.0 \
 && go mod tidy \
 && CGO_ENABLED=0 go build -o /usr/local/bin/pmtiles .

# ── Stage 2: embedded STYLE-layer renderer (chiitiler) ───────────────────────
# chiitiler draws MapLibre styles for STYLE layers and runs inside this image (see entrypoint.sh).
# Its JS bundle is copied from the upstream image (pinned by digest), but its native addons there
# are glibc-only: @ml2drender/node publishes no musl build, so it is compiled here from source
# (pure Rust, BSD-3) and dropped into native/, which its loader tries before the npm package;
# @napi-rs/image does publish musl builds, fetched and hash-checked against npm's integrity.
# The Rust stage runs on the build host and cross-compiles with cargo-zigbuild, so arm64 release
# builds don't compile under QEMU. ML2DRENDER_VERSION/_COMMIT must match the @ml2drender/node
# version chiitiler bundles (node_modules/@ml2drender/node/package.json) — bump them together.
# BUILDPLATFORM/TARGETARCH come from BuildKit (docker build, buildx). The classic builder (used by
# the Maven docker plugin) sets neither: these stages then run on the build machine's own
# platform ("linux" = the host's architecture) and build for it (uname -m).
FROM --platform=${BUILDPLATFORM:-linux} ${CHIITILER_IMAGE} AS chiitiler

FROM --platform=${BUILDPLATFORM:-linux} rust:1.100-alpine AS renderer-build
ARG TARGETARCH
ARG ML2DRENDER_VERSION=0.7.0
ARG ML2DRENDER_COMMIT=a0c3bad0792b443a3b454bf72aa71542b1f25687
ARG NAPI_IMAGE_VERSION=1.16.0
ARG NAPI_IMAGE_SHA512_X64=51773015220410789af3f26124ee87dee7a14264ebb06f142bcb690f5aa9ce2f161f151580b272ba8552df32a6f1c9aa958ab4368d5ccaa53a8763a702b4a13b
ARG NAPI_IMAGE_SHA512_ARM64=20b728b39703614430ea1d9ab72f010659b9078978239cb9da2d2d492538e0704cf2d98613ab145350d110f7ccc7534b841d875f8c6ed58f43350abbb485e1a5
RUN apk add --no-cache git curl zig cargo-zigbuild
RUN git clone --depth=1 --branch v${ML2DRENDER_VERSION} https://github.com/Kanahiro/ml2drender /src \
 && test "$(git -C /src rev-parse HEAD)" = "${ML2DRENDER_COMMIT}"
WORKDIR /src
# -crt-static: a musl cdylib must link libc dynamically to load into node.
RUN ARCH="${TARGETARCH:-$(uname -m)}" \
 && case "${ARCH}" in \
      amd64|x86_64) RUST_ARCH=x86_64 NODE_ARCH=x64 SHA="${NAPI_IMAGE_SHA512_X64}" ;; \
      arm64|aarch64) RUST_ARCH=aarch64 NODE_ARCH=arm64 SHA="${NAPI_IMAGE_SHA512_ARM64}" ;; \
      *) echo "unsupported architecture ${ARCH}" >&2; exit 1 ;; \
    esac \
 && TARGET="${RUST_ARCH}-unknown-linux-musl" \
 && rustup target add "${TARGET}" \
 && RUSTFLAGS="-C target-feature=-crt-static" \
    cargo zigbuild --locked -p ml2drender-napi --profile native --target "${TARGET}" \
 && mkdir -p /out/node_modules/@ml2drender/node/native "/out/node_modules/@napi-rs/image-linux-${NODE_ARCH}-musl" \
 && cp "target/${TARGET}/native/libml2drender_napi.so" \
       "/out/node_modules/@ml2drender/node/native/ml2drender.linux-${NODE_ARCH}.node" \
 && curl -fsSL -o /tmp/napi-image.tgz \
    "https://registry.npmjs.org/@napi-rs/image-linux-${NODE_ARCH}-musl/-/image-linux-${NODE_ARCH}-musl-${NAPI_IMAGE_VERSION}.tgz" \
 && echo "${SHA}  /tmp/napi-image.tgz" | sha512sum -c - \
 && tar xzf /tmp/napi-image.tgz -C "/out/node_modules/@napi-rs/image-linux-${NODE_ARCH}-musl" --strip-components=1

# ── Stage 3: runtime image ────────────────────────────────────────────────────
FROM $JRE_IMAGE
ARG VERSION
WORKDIR /app
# Upgrade all packages to latest versions to address CVE fixes in base image
RUN apk upgrade --no-cache
# gdal-tools provides gdal2tiles.py/gdalwarp used by /layers/geotiff to tile uploaded GeoTIFFs.
# Alpine splits GDAL drivers into separate packages; png is required for the tile output, jpeg
# covers JPEG-compressed input TIFFs commonly used in remote sensing.
# nodejs runs the embedded chiitiler renderer (chiitiler needs >=24.22.1; @ml2drender/node 0.7.0
# supports ^24.22.1 || >=26.12.1; v3.24 ships 24.x, v3.25 26.x).
# No version pins: `apk upgrade` plus the current v3.24 packages carry every fix the former
# per-package pins (openssl, libxml2, tiff, expat, libx11, python3, sqlite from edge, ...) were
# for. If a scan flags an Alpine package again, prefer a newer base image tag over a pin.
# The sqlite3 CLI is deliberately not installed (nothing uses it; CVE-2026-119586 .recover
# command injection is CLI-only).
RUN apk add --no-cache gdal gdal-tools py3-gdal gdal-driver-png gdal-driver-jpeg \
    openjdk25-jre-headless nodejs
COPY target/xyz-tile-cache-${VERSION}.jar /app/xyz-tile-cache.jar
COPY --from=builder /usr/local/bin/pmtiles /usr/local/bin/pmtiles
COPY --from=chiitiler /app/build /opt/renderer/build
COPY --from=chiitiler /app/crs /opt/renderer/crs
COPY --from=chiitiler /app/node_modules/@ml2drender/node /opt/renderer/node_modules/@ml2drender/node
COPY --from=chiitiler /app/node_modules/@napi-rs/image /opt/renderer/node_modules/@napi-rs/image
COPY --from=renderer-build /out/ /opt/renderer/
COPY renderer/bind-localhost.mjs /opt/renderer/bind-localhost.mjs
COPY entrypoint.sh /app/entrypoint.sh
ENV JAVA_HOME=/usr/lib/jvm/java-25-openjdk
ENV PATH="$JAVA_HOME/bin:$PATH"
# Embedded renderer: entrypoint.sh starts it on 127.0.0.1:${CHIITILER_PORT} and the cache points
# at it. XYZ_RENDER_EMBEDDED=false skips it (then set XYZ_RENDER_URL to an external renderer, or
# blank to disable STYLE rendering). Sources come from this cache, so chiitiler caches nothing;
# CHIITILER_PROCESSES=0 runs one render process per CPU.
ENV XYZ_RENDER_EMBEDDED=true \
    XYZ_RENDER_URL=http://127.0.0.1:3000 \
    XYZ_RENDER_INTERNAL_BASE_URL=http://127.0.0.1:8383 \
    CHIITILER_PORT=3000 \
    CHIITILER_CACHE_METHOD=none \
    CHIITILER_PROCESSES=0
RUN chmod +x /app/entrypoint.sh && mkdir -p /app/tiles && mkdir -p /app/imports
# Run as non-root (DS-0002). Fixed UID/GID so bind-mounted host dirs (e.g. /tmp/tiles)
# can be chowned to match from outside the container.
RUN addgroup -g 1000 xyz && adduser -D -u 1000 -G xyz xyz \
 && chown -R xyz:xyz /app
USER xyz
EXPOSE 8383
HEALTHCHECK --interval=30s --timeout=3s --start-period=30s --retries=3 \
    CMD wget -q -O /dev/null http://127.0.0.1:8383/actuator/health \
     && { [ "$XYZ_RENDER_EMBEDDED" != "true" ] \
          || wget -q -O /dev/null "http://127.0.0.1:${CHIITILER_PORT}/health"; } || exit 1
ENTRYPOINT ["/app/entrypoint.sh"]
