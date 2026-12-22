FROM golang:1.22-alpine AS build
WORKDIR /src
COPY protocol ./protocol
COPY server ./server
WORKDIR /src/server
RUN go mod download && CGO_ENABLED=0 go build -o /feilong-server .

FROM alpine:3.20
RUN apk add --no-cache ca-certificates
COPY --from=build /feilong-server /usr/local/bin/feilong-server
EXPOSE 8080
ENTRYPOINT ["feilong-server"]
