FROM nginx:1.28-alpine
# njs signs requests to the PRIVATE hls bucket (SigV4) so the bucket never needs public access.
RUN apk add --no-cache nginx-module-njs
COPY nginx.conf /etc/nginx/nginx.conf
COPY njs/ /etc/nginx/njs/
COPY snippets/ /etc/nginx/snippets/
# *.template files are run through envsubst by the official entrypoint -> /etc/nginx/conf.d/
COPY templates/ /etc/nginx/templates/
RUN mkdir -p /var/cache/nginx/hls && chown -R nginx:nginx /var/cache/nginx
HEALTHCHECK --interval=5s --timeout=3s --retries=20 \
  CMD wget -q -O /dev/null http://127.0.0.1/healthz || exit 1
