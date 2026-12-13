FROM node:24-trixie-slim

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates ffmpeg fonts-dejavu-core \
    && rm -rf /var/lib/apt/lists/* \
    && install -d -o node -g node /var/lib/sticker-fiesta

WORKDIR /app
ENV NODE_ENV=production
ARG GLITCHTIP_RELEASE
ENV GLITCHTIP_RELEASE=${GLITCHTIP_RELEASE}
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --no-audit --no-fund \
    && npm cache clean --force \
    && rm -rf /usr/local/lib/node_modules/npm /usr/local/bin/npm /usr/local/bin/npx \
        /usr/local/bin/yarn /usr/local/bin/yarnpkg "/opt/yarn-v${YARN_VERSION}"
COPY src ./src
COPY assets/privacy/PrivacyPolicy.html ./assets/privacy/PrivacyPolicy.html

EXPOSE 8765
CMD ["sh", "-c", "mkdir -p /var/lib/sticker-fiesta && chown -R node:node /var/lib/sticker-fiesta && exec setpriv --reuid=node --regid=node --init-groups -- node src/cli.ts serve --host 0.0.0.0 --data /var/lib/sticker-fiesta --sync-interval 60"]
