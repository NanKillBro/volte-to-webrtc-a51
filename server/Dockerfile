FROM golang:1.24-alpine AS builder
WORKDIR /src
COPY go.mod go.sum* ./
RUN go mod download || true
COPY . .
RUN go mod tidy && CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/volte-server ./cmd/volte-server

FROM alpine:3.21
RUN apk add --no-cache ca-certificates && adduser -D -H -u 10001 volte && mkdir -p /data && chown volte:volte /data
USER volte
COPY --from=builder /out/volte-server /usr/local/bin/volte-server
EXPOSE 8080/tcp
EXPOSE 3478/udp
ENTRYPOINT ["/usr/local/bin/volte-server"]
