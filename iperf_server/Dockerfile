FROM alpine:3.20

RUN apk add --no-cache iperf3 tini

COPY entrypoint.sh /usr/local/bin/entrypoint.sh
RUN sed -i 's/\r$//' /usr/local/bin/entrypoint.sh && chmod +x /usr/local/bin/entrypoint.sh

EXPOSE 5201/tcp 5201/udp

HEALTHCHECK --interval=15s --timeout=3s --start-period=5s --retries=3 \
    CMD pgrep -x iperf3 >/dev/null && netstat -ltn | grep -q ":${IPERF3_PORT:-5201} " || exit 1

ENTRYPOINT ["/sbin/tini", "--", "/usr/local/bin/entrypoint.sh"]
