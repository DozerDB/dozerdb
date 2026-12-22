# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
FROM mcr.microsoft.com/playwright:v1.58.2-noble@sha256:6446946a1d9fd62d9ae501312a2d76a43ee688542b21622056a372959b65d63d
ARG TARGETARCH
# The base content pins Chromium, OpenSSL, curl, NSS and Node. certutil is absent
# from it; install the matching NSS tools without changing that frozen library.
RUN case "$TARGETARCH" in \
      arm64) url=https://ports.ubuntu.com/ubuntu-ports; hash=273a3da5dc5d11dbc4efceb787cbe65e1775a3489c84bb393a672f7df17060b8 ;; \
      amd64) url=https://archive.ubuntu.com/ubuntu; hash=d8d6093edcf2206edeee40eaddd90a54bacc84cde4d8cc9c4fb50bd7aa12cf0d ;; \
      *) exit 1 ;; \
    esac && curl --fail --silent --show-error --location "$url/pool/main/n/nss/libnss3-tools_3.98-1build1_${TARGETARCH}.deb" -o /tmp/nss.deb \
    && echo "$hash  /tmp/nss.deb" | sha256sum --check --status \
    && dpkg -i /tmp/nss.deb && rm /tmp/nss.deb
WORKDIR /runner
COPY package.json package-lock.json ./
RUN npm ci --ignore-scripts --omit=dev
COPY *.mjs ./
CMD ["node", "/runner/probe.mjs"]
