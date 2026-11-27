#!/bin/sh
# SeaweedFS all-in-one (master + volume + filer + S3 gateway) for local demo use.
# The application only ever talks to the S3 API on :8333, so this container can be
# replaced by MinIO, Ceph RGW or AWS S3 without touching any application code.
set -eu

: "${S3_ACCESS_KEY:?S3_ACCESS_KEY is required}"
: "${S3_SECRET_KEY:?S3_SECRET_KEY is required}"

# Generate the S3 identity file from env (one admin identity; no anonymous access,
# so both buckets are private).
cat > /tmp/s3.json <<JSON
{
  "identities": [
    {
      "name": "app",
      "credentials": [ { "accessKey": "${S3_ACCESS_KEY}", "secretKey": "${S3_SECRET_KEY}" } ],
      "actions": [ "Admin", "Read", "Write", "List", "Tagging" ]
    }
  ]
}
JSON

exec weed server \
  -dir=/data \
  -ip.bind=0.0.0.0 \
  -master.volumeSizeLimitMB="${SEAWEED_VOLUME_SIZE_MB:-1024}" \
  -volume.max=0 \
  -filer \
  -s3 \
  -s3.port=8333 \
  -s3.config=/tmp/s3.json
