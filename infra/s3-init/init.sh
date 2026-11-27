#!/bin/sh
# Idempotently creates the private buckets using nothing but the S3 API.
set -eu

: "${S3_ENDPOINT:?}" "${RAW_BUCKET:?}" "${HLS_BUCKET:?}"
export AWS_ACCESS_KEY_ID="${S3_ACCESS_KEY:?}"
export AWS_SECRET_ACCESS_KEY="${S3_SECRET_KEY:?}"
export AWS_DEFAULT_REGION="${S3_REGION:-us-east-1}"
# Newer AWS CLIs add CRC checksums by default; non-AWS S3 servers may not like them.
export AWS_REQUEST_CHECKSUM_CALCULATION=when_required
export AWS_RESPONSE_CHECKSUM_VALIDATION=when_required

S3="aws --endpoint-url ${S3_ENDPOINT} s3api"

for bucket in "$RAW_BUCKET" "$HLS_BUCKET"; do
  if $S3 head-bucket --bucket "$bucket" >/dev/null 2>&1; then
    echo "bucket '$bucket' already exists"
  else
    echo "creating bucket '$bucket'"
    $S3 create-bucket --bucket "$bucket" >/dev/null
  fi
done

echo "buckets ready:"
$S3 list-buckets --query 'Buckets[].Name' --output text
