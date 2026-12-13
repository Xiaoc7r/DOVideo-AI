# Build the official RELEASE.2025-09-07T16-13-09Z sources by immutable revision.
FROM golang:1.25-bookworm AS build
ARG REV=07c3a429bfed433e49018cb0f78a52145d4bedeb
WORKDIR /src
RUN curl -fsSL --retry 3 "https://codeload.github.com/minio/minio/tar.gz/$REV" | tar xz --strip-components=1
RUN CGO_ENABLED=0 go build -mod=readonly -trimpath -ldflags="-s -w" -o /bin/minio .

FROM debian:bookworm-slim
COPY --from=build /bin/minio /usr/bin/minio
COPY --from=build /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/
ENTRYPOINT ["/usr/bin/minio"]
