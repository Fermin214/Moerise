FROM node:24-alpine@sha256:8a32c8cf649a49915a66e81e7a609223c708d0adabf288ee3f4077d765542f85 AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci --omit=dev
COPY web/build.mjs ./
COPY web/src ./src
RUN node build.mjs

FROM golang:1.27.5-bookworm@sha256:d4287285014a0f2664e06158c254c19ac707abbdc2120e66cf6a5b6b6d29ed8f AS build

WORKDIR /src
COPY go.mod go.sum ./
COPY main.go ./
COPY internal ./internal
COPY web/assets.go ./web/
COPY --from=web /web/dist ./web/dist
ARG PROJECT_TELEMETRY_RECEIVER
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    CGO_ENABLED=0 go build -mod=readonly -trimpath -ldflags="-s -w -X moerise/internal.telemetryReceiverURL=${PROJECT_TELEMETRY_RECEIVER}" -o /out/moerise . \
    && mkdir -p /out/data/state /out/data/index /out/backups /out/rootfs/tmp \
    && chmod 1777 /out/rootfs/tmp

FROM scratch

ENV MOERISE_CONFIG_FILE=/run/moerise/config.json
COPY LICENSE /usr/share/licenses/moerise/LICENSE
COPY --from=build /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/ca-certificates.crt
COPY --from=build /out/moerise /usr/local/bin/moerise
COPY --from=build --chown=10001:10001 /out/data /data
COPY --from=build --chown=10001:10001 /out/backups /backups
COPY --from=build /out/rootfs/ /

USER 10001:10001
EXPOSE 8787
HEALTHCHECK --interval=15s --timeout=5s --start-period=20s \
    CMD ["/usr/local/bin/moerise", "healthcheck"]
ENTRYPOINT ["/usr/local/bin/moerise"]
CMD ["serve"]
