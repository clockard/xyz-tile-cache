ARG JRE_IMAGE=alpine:3.24.4
# Embedded STYLE renderer bundle (see the renderer-build stage).
ARG CHIITILER_IMAGE=ghcr.io/kanahiro/chiitiler:v2.0.5@sha256:e3dc7e94061663a8dddc9a21a1cd08e41e688d32a2fe61f963e310255f3a5242

# ── Stage 1: build go-pmtiles CLI ─────────────────────────────────────────────
# golang:1.27-alpine tracks the latest Go 1.27.x patch, ensuring stdlib CVE
# fixes (CVE-2026-32280/32281/32283/33810 fixed in 1.26.2; CVE-2026-39822
# os.Root symlink-following traversal fixed in 1.26.5; CVE-2026-39821 idna
# Punycode privilege escalation and CVE-2026-46600 dnsmessage DoS fixed in
# 1.26.6; CVE-2026-78667 net/http Range-header DoS and CVE-2026-97031
# crypto/tls ECH outer-extension DoS fixed in 1.26.9; CVE-2026-111943
# crypto/x509 CA mitigation fixed in 1.26.10) are included.
FROM golang:1.27.4-alpine AS builder
ARG PMTILES_VERSION=1.31.2
RUN apk add --no-cache git
RUN git clone --depth=1 --branch v${PMTILES_VERSION} https://github.com/protomaps/go-pmtiles /src
WORKDIR /src
# Upgrade golang.org/x/net to 0.62.0+ to fix CVE-2026-25680/25681/27136/39821/42502/42506 (HTML parsing/Render CPU & memory issues, idna Punycode privilege escalation),
# CVE-2026-78669 (http2 DoS via excessive SETTINGS frames), and CVE-2026-78661 (html DoS via crafted HTML input).
# Upgrade otel/sdk to 1.46.0+ to fix CVE-2026-39883 (PATH hijacking via kenv)
# Upgrade golang.org/x/text to 0.42.0+ to fix CVE-2026-56852 (norm.Iter infinite loop)
# Upgrade grpc-go to 1.83.2+ to fix GHSA-hrxh-6v49-42gf (xDS RBAC and HTTP/2 vulnerabilities), CVE-2026-84304,
# and CVE-2026-84445 (xDS servers DoS via missing :authority/Host headers). Held at 1.83.2 deliberately:
# GO-2026-6443 shows CVE-2026-84445 regressed in v1.84.0 (affected range resumes at v1.84.0-dev, before
# v1.85.0-dev) — do not bump grpc-go until a fixed 1.84.x or 1.85.0 release ships.
# Upgrade golang.org/x/crypto to 0.58.0+ to fix CVE-2026-39827/39828/39829/39830/39831/39832/39835/42508/46595/46597/56854
# (ssh client/server/agent/knownhosts issues, auth bypass via unenforced source-address restrictions), plus
# CVE-2026-56855/78662 (crafted post- and pre-establishment channel messages deadlocking the ssh connection)
# fixed in 0.56.0. 0.58.0 (not just 0.57.0) is required here because x/net@0.62.0 depends on
# x/crypto@0.58.0+.
# Upgrade aws-sdk-go-v2 eventstream/s3 to fix GHSA-xmrv-pmrh-hhx2 (DoS panic decoding
# malformed event-stream messages).
# Upgrade mongo-driver to 1.17.7+ to fix CVE-2026-2303.
# Upgrade go-jose/v4 to 4.1.6+ to fix CVE-2026-116587 (DoS via crafted RSA parameters in JWKs).
# x/crypto and x/net are only indirect dependencies here, so they must be the LAST go get (combined
# into a single invocation so neither clobbers the other): `go mod tidy`/subsequent `go get` calls
# recompute the module graph and drop indirect version pins that aren't backed by a direct
# requirement, silently reverting to whatever lower version other deps demand.
RUN go get go.opentelemetry.io/otel/sdk@v1.46.0 \
 && go get golang.org/x/text@v0.42.0 \
 && go get google.golang.org/grpc@v1.83.2 \
 && go get github.com/aws/aws-sdk-go-v2/aws/protocol/eventstream@v1.7.8 \
 && go get github.com/aws/aws-sdk-go-v2/service/s3@v1.97.3 \
 && go get go.mongodb.org/mongo-driver@v1.17.7 \
 && go get github.com/go-jose/go-jose/v4@v4.1.6 \
 && go get golang.org/x/crypto@v0.58.0 golang.org/x/net@v0.62.0 \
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
ARG ML2DRENDER_VERSION=0.5.0
ARG ML2DRENDER_COMMIT=f515ee19244d37f3f9d75d70829298f12dcc27e8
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
# gdal-tools provides gdal2tiles.py used by /layers/geotiff to tile uploaded GeoTIFFs.
# Alpine splits GDAL drivers into separate packages; png is required for gdal2tiles output,
# jpeg covers JPEG-compressed input TIFFs commonly used in remote sensing.
# py3-gdal pulls in python3; pin it (and its pyc/bytecode-cache split packages) to
# 3.14.7-r0+ to fix CVE-2026-7210 (expat DoS via crafted XML document).
# libexpat>=2.9.0-r0 fixes CVE-2026-77214 (heap buffer over-read in XML_ParseBuffer).
# libx11/libxrender are transitive deps of gdal-tools/py3-gdal; pin to fix
# CVE-2026-88806 (libX11 heap overflow) and CVE-2026-88807 (libXrender heap
# overflow in RenderQueryPictFormats).
# nodejs runs the embedded chiitiler renderer; @ml2drender/node needs ^24.22.1.
# sqlite-libs (dep of gdal/proj/spatialite/python3) is taken from edge — the only package that
# changes, no musl bump — for 3.54.1+, fixing CVE-2026-119373/119374 (FTS5 heap overflows) and
# CVE-2026-119379 (session changeset heap overflow); v3.24 still ships 3.53.4. Keep it the LAST
# apk step so later stable-only installs don't resolve against it. Drop --repository once v3.24
# ships 3.54.x. The sqlite3 CLI is deliberately not installed (nothing uses it; CVE-2026-119586
# .recover command injection is CLI-only and unfixed through 3.54.1).
RUN apk add --no-cache gdal gdal-tools py3-gdal gdal-driver-png gdal-driver-jpeg\
 && apk add --no-cache "openjdk25-jre-headless>=25.0.5.1_p2-r0" \
 && apk add --no-cache "libxml2>=2.13.9-r1" \
 && apk add --no-cache "tiff>=4.7.2-r0" \
 && apk add --no-cache "openssl>=3.5.8-r0" "libcrypto3>=3.5.8-r0" "libssl3>=3.5.8-r0" \
 && apk add --no-cache "c-ares>=1.34.8-r0" "libcurl>=8.23.0-r0" "libexpat>=2.9.0-r0" "giflib>=5.2.2-r2" \
    "p11-kit>=0.26.2-r0" "p11-kit-trust>=0.26.2-r0" \
 && apk add --no-cache "libx11>=1.8.14-r0" "libxrender>=0.9.13-r0" \
 && apk add --no-cache "pyc>=3.14.7-r0" "python3>=3.14.7-r0" "python3-pyc>=3.14.7-r0" \
    "python3-pycache-pyc0>=3.14.7-r0" \
 && apk add --no-cache "nodejs>=24.22.1" \
 && apk add --no-cache --repository=https://dl-cdn.alpinelinux.org/alpine/edge/main "sqlite-libs>=3.54.1-r0"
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
