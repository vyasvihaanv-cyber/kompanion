FROM node:22-alpine

WORKDIR /app
COPY package.json ./
COPY src ./src

ENV PORT=8787
ENV HOST=0.0.0.0
ENV DATA_FILE=/data/store.json

VOLUME ["/data"]
EXPOSE 8787

CMD ["node", "src/server.js"]
