# Integration test image: real OpenVPN 2.6 + the service, two regular users
# (alice, bob) and the nobody account for the access checks.
FROM debian:trixie-slim
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends \
      openvpn iproute2 iputils-ping ca-certificates procps jq >/dev/null \
    && rm -rf /var/lib/apt/lists/* \
    && useradd -m -u 1000 alice && useradd -m -u 1001 bob
COPY bin/fabriclink-service bin/flctl bin/fakeserver /usr/local/bin/
COPY run.sh /run.sh
ENTRYPOINT ["/bin/bash", "/run.sh"]
