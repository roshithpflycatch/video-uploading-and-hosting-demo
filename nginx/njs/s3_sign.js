// AWS Signature V4 (header auth) for nginx -> S3 GET requests, implemented in njs.
//
// The hls bucket is PRIVATE: it has no anonymous access. nginx authenticates every upstream
// request itself, after the secure_link check has authorised the viewer. Works against any
// S3-compatible backend (SeaweedFS, MinIO, AWS S3) - only the host/region/credentials change.
import cr from 'crypto';

const SERVICE = 's3';
const EMPTY_SHA256 = 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855';

function env(name, fallback) {
    const v = process.env[name];
    return v === undefined || v === '' ? fallback : v;
}

function hmac(key, data) {
    return cr.createHmac('sha256', key).update(data).digest();
}

function sha256hex(data) {
    return cr.createHash('sha256').update(data).digest('hex');
}

/** 20240131T235959Z */
function amzDate(r) {
    return new Date().toISOString().replace(/[:-]|\.\d{3}/g, '');
}

/** Percent-encode every path segment the way SigV4 expects for S3 (single encoding). */
function canonicalPath(path) {
    return path.split('/').map(function (seg) {
        return encodeURIComponent(seg).replace(/[!'()*]/g, function (c) {
            return '%' + c.charCodeAt(0).toString(16).toUpperCase();
        });
    }).join('/');
}

/** js_set handler: value of the Authorization header for $s3_uri / $s3_host. */
function authorization(r) {
    const accessKey = env('S3_ACCESS_KEY', '');
    const secretKey = env('S3_SECRET_KEY', '');
    const region = env('S3_REGION', 'us-east-1');
    const date = r.variables.s3_date;           // same value that is sent as x-amz-date (cached js_set)
    const day = date.substring(0, 8);
    const scope = day + '/' + region + '/' + SERVICE + '/aws4_request';
    const host = r.variables.s3_host;
    const signedHeaders = 'host;x-amz-content-sha256;x-amz-date';

    const canonicalRequest = [
        'GET',
        canonicalPath(r.variables.s3_uri),
        '',                                        // no query string
        'host:' + host,
        'x-amz-content-sha256:' + EMPTY_SHA256,
        'x-amz-date:' + date,
        '',
        signedHeaders,
        EMPTY_SHA256
    ].join('\n');

    const stringToSign = ['AWS4-HMAC-SHA256', date, scope, sha256hex(canonicalRequest)].join('\n');

    const kDate = hmac('AWS4' + secretKey, day);
    const kRegion = hmac(kDate, region);
    const kService = hmac(kRegion, SERVICE);
    const kSigning = hmac(kService, 'aws4_request');
    const signature = hmac(kSigning, stringToSign).toString('hex');

    return 'AWS4-HMAC-SHA256 Credential=' + accessKey + '/' + scope +
        ', SignedHeaders=' + signedHeaders + ', Signature=' + signature;
}

function payloadHash(r) {
    return EMPTY_SHA256;
}

export default { authorization, amzDate, payloadHash };
