FROM node:24-alpine AS build
WORKDIR /source
COPY web/package*.json ./
RUN npm ci
COPY web .
RUN npm run build
FROM nginxinc/nginx-unprivileged:1.28-alpine
COPY infra/nginx/default.conf /etc/nginx/conf.d/default.conf
COPY --from=build /source/dist /usr/share/nginx/html
USER 101
EXPOSE 8080
