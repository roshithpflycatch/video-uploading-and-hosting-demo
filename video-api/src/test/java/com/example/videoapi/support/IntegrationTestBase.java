package com.example.videoapi.support;

import java.time.Duration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

/**
 * Real PostgreSQL 16 + a real S3-API server (SeaweedFS, with SigV4 authentication ENABLED so presigned
 * URLs are genuinely verified). Containers are shared by all integration tests of the JVM.
 */
public abstract class IntegrationTestBase {

    public static final String ACCESS_KEY = "itAccessKey";
    public static final String SECRET_KEY = "itSecretKey-0123456789abcdef";

    private static final String S3_JSON = """
            {"identities":[{"name":"it","credentials":[{"accessKey":"%s","secretKey":"%s"}],
              "actions":["Admin","Read","Write","List","Tagging"]}]}
            """.formatted(ACCESS_KEY, SECRET_KEY);

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    protected static final GenericContainer<?> S3 = new GenericContainer<>("chrislusf/seaweedfs:4.09")
            .withCommand("server", "-dir=/data", "-ip.bind=0.0.0.0", "-master.volumeSizeLimitMB=64", "-volume.max=0",
                    "-filer", "-s3", "-s3.port=8333", "-s3.config=/etc/seaweedfs/s3.json")
            .withCopyToContainer(Transferable.of(S3_JSON), "/etc/seaweedfs/s3.json")
            .withExposedPorts(8333, 9333)
            .waitingFor(Wait.forHttp("/cluster/status").forPort(9333).forStatusCode(200))
            .withStartupTimeout(Duration.ofMinutes(2));

    static {
        POSTGRES.start();
        S3.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            S3.stop();
            POSTGRES.stop();
        }));
        createBuckets("raw", "hls");
    }

    public static String s3Endpoint() {
        return "http://" + S3.getHost() + ":" + S3.getMappedPort(8333);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("app.storage.s3.endpoint", IntegrationTestBase::s3Endpoint);
        // No nginx in this test: the browser-facing endpoint IS the S3 endpoint, and no path prefix is used.
        r.add("app.storage.s3.public-endpoint", IntegrationTestBase::s3Endpoint);
        r.add("app.storage.s3.public-path-prefix", () -> "");
        r.add("app.storage.s3.access-key", () -> ACCESS_KEY);
        r.add("app.storage.s3.secret-key", () -> SECRET_KEY);
        r.add("app.cleanup.enabled", () -> "false");
    }

    /** SeaweedFS needs a few seconds before its volume server accepts writes: retry. */
    private static void createBuckets(String... names) {
        try (S3Client s3 = S3Client.builder()
                .region(Region.US_EAST_1)
                .endpointOverride(java.net.URI.create(s3Endpoint()))
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
                .build()) {
            for (String name : names) {
                long deadline = System.currentTimeMillis() + 90_000;
                while (true) {
                    try {
                        s3.createBucket(CreateBucketRequest.builder().bucket(name).build());
                        break;
                    } catch (RuntimeException e) {
                        if (System.currentTimeMillis() > deadline) {
                            throw new IllegalStateException("S3 test container never became ready", e);
                        }
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(ie);
                        }
                    }
                }
            }
        }
    }
}
