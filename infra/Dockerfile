FROM node:22-alpine AS issuer
WORKDIR /app
COPY issuer.mjs config.mjs ./
USER node
CMD ["node", "issuer.mjs"]

FROM node:22-alpine AS peer
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts
COPY peer.mjs ./
USER node
CMD ["node", "peer.mjs"]
