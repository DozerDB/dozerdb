# Adapted from docker-image-src/calver/coredb/Dockerfile-trixie of Neo4j's Docker image,
# https://github.com/neo4j/docker-neo4j.
#
# Modifications Copyright (c) DozerDB
# https://dozerdb.org
#
# DozerDB: both base images are named with the digest of their multi-platform index, so every build of this source
# takes the same bases. The Debian digest was read on 2026-11-18. The Eclipse Temurin digest was verified on
# 2026-12-01 and carries jdk-21.0.13.1+2 on linux/amd64 and linux/arm64. Use the index digest from
# "docker buildx imagetools inspect <name>:<tag>". scripts/docker-build.py requires these pins.
FROM debian:trixie-slim@sha256:a72b4433de1cf7d6bae0c4cee74d0547f58601a643b3375f070c51600d63b6b2
ENV JAVA_HOME=/opt/java/openjdk
COPY --from=eclipse-temurin:21@sha256:928e6025be4491872ec701d072bf7a0699a91555b7a346b02b54f3729d832bea $JAVA_HOME $JAVA_HOME
ARG NEO4J_TARBALL=dozerdb-2026.11.0-2.0.0-unix.tar.gz
# NEO4J_EDITION stays community: the entrypoint's remaining edition-gated paths are the cluster advertised
# addresses, which do not apply to DozerDB. DozerDB's metrics are not edition-gated, so the entrypoint prepares
# /metrics (below) unconditionally.
ENV PATH="${JAVA_HOME}/bin:${PATH}" \
    NEO4J_TARBALL=${NEO4J_TARBALL} \
    NEO4J_EDITION=community \
    NEO4J_HOME="/var/lib/neo4j" \
    LANG=C.UTF-8
COPY ${NEO4J_TARBALL} ${NEO4J_TARBALL}.sha256 /

COPY ./local-package/* /startup/

RUN apt-get update \
    && apt-get install --no-install-recommends -o Acquire::Retries=10 -y \
      curl ca-certificates gcc libc-dev git jq make procps tini wget \
    && groupadd --gid 7474 --system neo4j \
    && useradd --uid 7474 --system --no-create-home --home "${NEO4J_HOME}" --gid neo4j neo4j \
    && sha256sum -c --strict --quiet "${NEO4J_TARBALL}.sha256" \
    && tar --extract --file ${NEO4J_TARBALL} --directory /var/lib \
    && mv /var/lib/dozerdb-* "${NEO4J_HOME}" \
    && rm "${NEO4J_TARBALL}" "${NEO4J_TARBALL}.sha256" \
    && sed -i 's/Package Type:.*/Package Type: docker trixie/' $NEO4J_HOME/packaging_info \
    && mv /startup/neo4j-admin-report.sh "${NEO4J_HOME}"/bin/neo4j-admin-report \
    && mv "${NEO4J_HOME}"/data /data \
    && mv "${NEO4J_HOME}"/logs /logs \
    && mkdir /metrics \
    && chown -R root:root "${NEO4J_HOME}" \
    && chmod -R go-w "${NEO4J_HOME}" \
    && chown -R neo4j:root /data /logs /metrics "${NEO4J_HOME}"/run "${NEO4J_HOME}"/import \
    && chmod -R u=rwX,g=rwX,o= /data /logs /metrics "${NEO4J_HOME}"/run "${NEO4J_HOME}"/import \
    && ln -s /data "${NEO4J_HOME}"/data \
    && ln -s /logs "${NEO4J_HOME}"/logs \
    && ln -sT /metrics "${NEO4J_HOME}"/metrics \
    && git clone https://github.com/ncopa/su-exec.git \
    && cd su-exec \
    && git checkout 4c3bb42b093f14da70d8ab924b487ccfbb1397af \
    && echo d6c40440609a23483f12eb6295b5191e94baf08298a856bab6e15b10c3b82891 su-exec.c | sha256sum -c \
    && echo 2a87af245eb125aca9305a0b1025525ac80825590800f047419dc57bba36b334 Makefile | sha256sum -c \
    && make \
    && mv /su-exec/su-exec /usr/bin/su-exec \
    && apt-get -y purge --auto-remove curl gcc git make libc-dev \
    && rm -rf /var/lib/apt/lists/* /su-exec \
    && find / -xdev -type f -perm /6000 -exec chmod ug-s {} +


ENV PATH="${NEO4J_HOME}"/bin:$PATH

WORKDIR "${NEO4J_HOME}"

# File permissions (DozerDB): nothing in the image is world-writable and no file keeps a set-user-ID or set-group-ID
# bit. The product (bin, lib, plugins, conf, certificates, web, labs and the other files of the archive) belongs to
# root and is read-only for the server; started as root, the entrypoint keeps the configuration root's and readable
# by the server's group, and otherwise gives the server a private copy (see docker-entrypoint.sh). The directories
# the server writes (/data, /logs, /metrics, run, import) belong to the neo4j
# user and the root group, with no access for other users: the root group lets an arbitrary user ID started with
# group 0 (--user <uid>:0 or --group-add 0) run the server without world-writable directories. The entrypoint keeps
# the container's umask, as Neo4j's image does, and starts the server with umask 0027 in the hardened profile.
#
# /metrics is prepared like /data and /logs above (owned by neo4j, the home's metrics/ pointing at
# it; the archive ships no metrics/ directory, and ln -sT fails if a future one does, so it would be moved like
# data/ and logs/), and the entrypoint points server.directories.metrics at it. It is not declared a volume: metrics
# are regenerable output, and a declared volume would leave an anonymous volume behind every container; mount it
# to keep the files.
VOLUME /data /logs

# Only the ports that always listen are exposed. The Prometheus endpoint, port 2004, listens only when
# server.metrics.prometheus.enabled=true (publish it then: -p 2004:2004), and 2003 is the port of the Graphite
# server the Graphite exporter connects out to, so neither is exposed.
EXPOSE 7474 7473 7687

# DozerDB: the entrypoint script is the first process, not tini as in Neo4j's image. It starts "tini -g --" in its own
# place once it has removed the secret variables from its environment, so that the first process of the
# running container holds none of them (docker-entrypoint.sh).
ENTRYPOINT ["/startup/docker-entrypoint.sh"]
CMD ["neo4j"]
