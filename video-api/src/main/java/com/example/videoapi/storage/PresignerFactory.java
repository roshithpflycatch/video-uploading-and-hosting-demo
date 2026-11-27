package com.example.videoapi.storage;

import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** Builds a presigner for a browser-facing endpoint ({@code null} = the S3 provider's own default endpoint). */
@FunctionalInterface
public interface PresignerFactory {
    S3Presigner create(String endpointOrNull);
}
