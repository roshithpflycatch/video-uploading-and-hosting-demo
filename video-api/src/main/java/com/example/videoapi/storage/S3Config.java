package com.example.videoapi.storage;

import com.example.videoapi.config.AppProperties;
import java.net.URI;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Configuration
@ConditionalOnProperty(name = "app.storage.type", havingValue = "s3", matchIfMissing = true)
public class S3Config {

    private static StaticCredentialsProvider credentials(AppProperties.S3 s3) {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(s3.accessKey(), s3.secretKey()));
    }

    /** Control-plane client: talks to the INTERNAL endpoint (e.g. http://s3:8333). */
    @Bean(destroyMethod = "close")
    public S3Client s3Client(AppProperties props) {
        AppProperties.S3 s3 = props.storage().s3();
        S3ClientBuilder b = S3Client.builder()
                .region(Region.of(s3.region()))
                .credentialsProvider(credentials(s3))
                .forcePathStyle(s3.pathStyle())
                // Newer SDKs add CRC checksums by default; many S3-compatible servers do not expect them.
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
        if (hasText(s3.endpoint())) {
            b.endpointOverride(URI.create(s3.endpoint()));
        }
        return b.build();
    }

    /**
     * SEPARATE presigning client(s), configured with the BROWSER-facing endpoint so that the signed Host header is
     * the one the browser will actually send (nginx forwards Host unchanged). A factory, because in "auto" mode the
     * endpoint is the address of whoever is calling, i.e. there can be several.
     */
    @Bean
    public PresignerFactory presignerFactory(AppProperties props) {
        return endpoint -> presigner(props.storage().s3(), endpoint);
    }

    public static S3Presigner presigner(AppProperties.S3 s3, String endpointOrNull) {
        S3Presigner.Builder b = S3Presigner.builder()
                .region(Region.of(s3.region()))
                .credentialsProvider(credentials(s3))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(s3.pathStyle())
                        .checksumValidationEnabled(false)
                        .build());
        if (hasText(endpointOrNull)) {
            b.endpointOverride(URI.create(endpointOrNull));
        }
        return b.build();
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
