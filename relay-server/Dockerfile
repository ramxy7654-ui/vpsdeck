# Build from monorepo root:
#   docker build -f relay-server/Dockerfile -t vpsdeck-relay:latest .
FROM golang:1.24-alpine AS builder

WORKDIR /src

COPY shared-proto/go.mod ./shared-proto/
COPY shared-proto/go.sum* ./shared-proto/
COPY relay-server/go.mod ./relay-server/
COPY relay-server/go.sum* ./relay-server/

WORKDIR /src/shared-proto
RUN go mod download

WORKDIR /src/relay-server
RUN go mod download

WORKDIR /src
COPY shared-proto/ ./shared-proto/
COPY relay-server/ ./relay-server/

WORKDIR /src/relay-server
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/relay-server .

# Minimal scratch runtime (< 10 MB image, non-root UID 65534)
FROM scratch

COPY --from=builder /out/relay-server /relay-server

USER 65534:65534
EXPOSE 8443

ENTRYPOINT ["/relay-server"]
