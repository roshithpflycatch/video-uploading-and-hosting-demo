package com.example.videoapi.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.videoapi.support.IntegrationTestBase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Upload init -> presigned part PUTs straight to S3 -> resume -> complete -> job created, against real
 * PostgreSQL and a real (authenticating) S3 server. The API process never receives a byte of video.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class UploadFlowIT extends IntegrationTestBase {

    private static final int MIB = 1024 * 1024;
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    private final HttpClient http = HttpClient.newHttpClient();

    // ------------------------------------------------------------------ helpers
    private String login(String user, String password) {
        ResponseEntity<Map<String, Object>> r = rest.exchange("/api/auth/login", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", user, "password", password)), MAP);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return (String) r.getBody().get("accessToken");
    }

    private ResponseEntity<Map<String, Object>> api(HttpMethod method, String path, String token, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.setBearerAuth(token);
        return rest.exchange(path, method, new HttpEntity<>(body, h), MAP);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> body, String key) {
        return (List<Map<String, Object>>) body.get(key);
    }

    private Map<String, Object> createVideo(String token, long size) {
        ResponseEntity<Map<String, Object>> r = api(HttpMethod.POST, "/api/videos", token, Map.of(
                "title", "IT video", "filename", "it.mp4", "sizeBytes", size, "contentType", "video/mp4",
                "fingerprint", "it.mp4-" + size + "-" + UUID.randomUUID()));
        assertThat(r.getStatusCode().value()).isEqualTo(201);
        return r.getBody();
    }

    /** PUT straight to the presigned URL (no API, no nginx) and return the ETag. */
    private String putPart(String url, int bytes) throws Exception {
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(url))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[bytes])).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as("presigned PUT: " + res.body()).isEqualTo(200);
        return res.headers().firstValue("ETag").orElseThrow();
    }

    private static String urlOf(Map<String, Object> body, int partNumber) {
        return list(body, "parts").stream().filter(p -> ((Number) p.get("partNumber")).intValue() == partNumber)
                .map(p -> (String) p.get("url")).findFirst().orElseThrow();
    }

    private String statusOf(Object id) {
        return jdbc.queryForObject("select status from video where id = ?::uuid", String.class, id.toString());
    }

    private int jobsOf(Object id) {
        return jdbc.queryForObject("select count(*) from transcode_job where video_id = ?::uuid", Integer.class, id.toString());
    }

    // ------------------------------------------------------------------ tests
    @Test
    @Order(1)
    void initUploadPartsCompleteCreatesExactlyOneJobInTheSameTransaction() throws Exception {
        String token = login("user", "user");
        Map<String, Object> init = createVideo(token, 12L * MIB); // 10 MiB + 2 MiB
        Object id = init.get("videoId");
        assertThat(init.get("partSize")).isEqualTo(10 * MIB);
        assertThat(init.get("partCount")).isEqualTo(2);
        assertThat(init.get("status")).isEqualTo("INITIATED");
        assertThat(statusOf(id)).isEqualTo("INITIATED");
        assertThat(jobsOf(id)).isZero();

        // the BROWSER's job: PUT each part directly to S3 using the presigned URL
        String etag1 = putPart(urlOf(init, 1), 10 * MIB);
        String etag2 = putPart(urlOf(init, 2), 2 * MIB);

        // resume view: both parts are known to S3, nothing missing, sizes exact
        Map<String, Object> resume = api(HttpMethod.GET, "/api/videos/" + id + "/upload", token, null).getBody();
        assertThat(resume.get("uploadActive")).isEqualTo(true);
        assertThat(list(resume, "uploadedParts")).extracting(p -> p.get("partNumber")).containsExactly(1, 2);
        assertThat(resume.get("missingParts")).isEqualTo(List.of());
        assertThat(statusOf(id)).isEqualTo("UPLOADING");

        // complete: with the ETags the browser read from the responses
        Map<String, Object> body = Map.of("parts", List.of(
                Map.of("partNumber", 1, "eTag", etag1), Map.of("partNumber", 2, "eTag", etag2)));
        ResponseEntity<Map<String, Object>> done = api(HttpMethod.POST, "/api/videos/" + id + "/upload/complete", token, body);
        assertThat(done.getStatusCode().value()).isEqualTo(200);
        assertThat(done.getBody().get("status")).isEqualTo("UPLOADED");
        assertThat(((Number) done.getBody().get("sizeBytes")).longValue()).isEqualTo(12L * MIB);

        assertThat(statusOf(id)).isEqualTo("UPLOADED");
        assertThat(jobsOf(id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from transcode_job where video_id = ?::uuid", String.class, id.toString()))
                .isEqualTo("QUEUED");
        assertThat(jdbc.queryForObject("select upload_id from video where id = ?::uuid", String.class, id.toString())).isNull();

        // idempotent: calling it again changes nothing and does not enqueue a second job
        ResponseEntity<Map<String, Object>> again = api(HttpMethod.POST, "/api/videos/" + id + "/upload/complete", token, body);
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(again.getBody().get("status")).isEqualTo("UPLOADED");
        assertThat(jobsOf(id)).isEqualTo(1);
    }

    @Test
    @Order(2)
    void resumeOnlyReportsMissingPartsAndCompleteIsRefusedUntilTheyArrive() throws Exception {
        String token = login("user", "user");
        Map<String, Object> init = createVideo(token, 25L * MIB); // 10 + 10 + 5
        Object id = init.get("videoId");

        putPart(urlOf(init, 1), 10 * MIB);
        putPart(urlOf(init, 3), 5 * MIB); // part 2 never arrives (e.g. network dropped)

        Map<String, Object> resume = api(HttpMethod.GET, "/api/videos/" + id + "/upload", token, null).getBody();
        assertThat(list(resume, "uploadedParts")).extracting(p -> p.get("partNumber")).containsExactly(1, 3);
        assertThat(resume.get("missingParts")).isEqualTo(List.of(2));
        assertThat(list(resume, "parts")).extracting(p -> p.get("partNumber")).containsExactly(2); // URL for part 2 only

        ResponseEntity<Map<String, Object>> early = api(HttpMethod.POST, "/api/videos/" + id + "/upload/complete", token, Map.of());
        assertThat(early.getStatusCode().value()).isEqualTo(409);
        assertThat(early.getBody().get("code")).isEqualTo("UPLOAD_INCOMPLETE");
        assertThat(jobsOf(id)).isZero();
        assertThat(statusOf(id)).isEqualTo("UPLOADING");

        // client resumes with the fresh URL it got from /upload, then completes WITHOUT sending ETags
        putPart(urlOf(resume, 2), 10 * MIB);
        ResponseEntity<Map<String, Object>> done = api(HttpMethod.POST, "/api/videos/" + id + "/upload/complete", token, null);
        assertThat(done.getStatusCode().value()).isEqualTo(200);
        assertThat(jobsOf(id)).isEqualTo(1);
    }

    @Test
    @Order(3)
    void presignedUrlsCannotBeForgedOrReusedAcrossParts() throws Exception {
        String token = login("user", "user");
        Map<String, Object> init = createVideo(token, 25L * MIB);

        // tamper with the signature => the S3 server (not the API) rejects the PUT
        String forged = urlOf(init, 1).replaceAll("X-Amz-Signature=[0-9a-f]+", "X-Amz-Signature=" + "0".repeat(64));
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(forged))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[1024])).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(403);

        // part 1's signature does not authorise part 2
        String swapped = urlOf(init, 1).replace("partNumber=1", "partNumber=2");
        res = http.send(HttpRequest.newBuilder(URI.create(swapped))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[1024])).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(403);
    }

    @Test
    @Order(4)
    void freshUrlsCanBeRequestedAndAbortAbandonsTheUpload() throws Exception {
        String token = login("user", "user");
        Map<String, Object> init = createVideo(token, 300L * MIB); // 30 parts, only the first 20 pre-signed
        Object id = init.get("videoId");
        assertThat(list(init, "parts")).hasSize(20);

        ResponseEntity<Map<String, Object>> more = api(HttpMethod.POST, "/api/videos/" + id + "/parts/urls", token,
                Map.of("partNumbers", List.of(21, 30)));
        assertThat(list(more.getBody(), "parts")).extracting(p -> p.get("partNumber")).containsExactly(21, 30);
        assertThat(api(HttpMethod.POST, "/api/videos/" + id + "/parts/urls", token, Map.of("partNumbers", List.of(31)))
                .getStatusCode().value()).isEqualTo(400);

        // the freshly issued URL really works
        assertThat(putPart(urlOf(more.getBody(), 30), 10 * MIB)).isNotBlank();

        ResponseEntity<Map<String, Object>> abort = api(HttpMethod.DELETE, "/api/videos/" + id + "/upload", token, null);
        assertThat(abort.getStatusCode().value()).isEqualTo(204);
        assertThat(statusOf(id)).isEqualTo("ABANDONED");
        // idempotent
        assertThat(api(HttpMethod.DELETE, "/api/videos/" + id + "/upload", token, null).getStatusCode().value()).isEqualTo(204);
    }

    @Test
    @Order(5)
    void usersSeeOnlyTheirOwnVideosAdminSeesAll() {
        String alice = login("user", "user");
        String admin = login("admin", "admin");
        Object mine = createVideo(alice, 6L * MIB).get("videoId");
        Object adminsOwn = createVideo(admin, 6L * MIB).get("videoId");

        // user: own video yes, admin's video 404 (existence is not revealed)
        assertThat(api(HttpMethod.GET, "/api/videos/" + mine, alice, null).getStatusCode().value()).isEqualTo(200);
        assertThat(api(HttpMethod.GET, "/api/videos/" + adminsOwn, alice, null).getStatusCode().value()).isEqualTo(404);
        assertThat(api(HttpMethod.POST, "/api/videos/" + adminsOwn + "/upload/complete", alice, null).getStatusCode().value())
                .isEqualTo(404);

        List<Object> userIds = new ArrayList<>();
        list(api(HttpMethod.GET, "/api/videos?size=100", alice, null).getBody(), "items").forEach(v -> userIds.add(v.get("id")));
        assertThat(userIds).contains(mine.toString()).doesNotContain(adminsOwn.toString());

        List<Object> adminIds = new ArrayList<>();
        list(api(HttpMethod.GET, "/api/videos?size=100", admin, null).getBody(), "items").forEach(v -> adminIds.add(v.get("id")));
        assertThat(adminIds).contains(mine.toString(), adminsOwn.toString());
        assertThat(api(HttpMethod.GET, "/api/videos/" + mine, admin, null).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @Order(6)
    void errorsUseOneConsistentJsonShape() {
        ResponseEntity<Map<String, Object>> unauth = api(HttpMethod.GET, "/api/videos", null, null);
        assertThat(unauth.getStatusCode().value()).isEqualTo(401);
        assertThat(unauth.getBody()).containsKeys("timestamp", "status", "error", "code", "message", "path");
        assertThat(unauth.getBody().get("code")).isEqualTo("UNAUTHORIZED");

        ResponseEntity<Map<String, Object>> bad = rest.exchange("/api/auth/login", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", "user", "password", "wrong")), MAP);
        assertThat(bad.getStatusCode().value()).isEqualTo(401);
        assertThat(bad.getBody().get("code")).isEqualTo("BAD_CREDENTIALS");

        String token = login("user", "user");
        ResponseEntity<Map<String, Object>> invalid = api(HttpMethod.POST, "/api/videos", token,
                Map.of("title", "", "sizeBytes", -1));
        assertThat(invalid.getStatusCode().value()).isEqualTo(400);
        assertThat(invalid.getBody()).containsKeys("timestamp", "status", "error", "code", "message", "path", "details");
        assertThat(invalid.getBody().get("code")).isEqualTo("VALIDATION_FAILED");

        ResponseEntity<Map<String, Object>> missing = api(HttpMethod.GET, "/api/videos/" + UUID.randomUUID(), token, null);
        assertThat(missing.getStatusCode().value()).isEqualTo(404);
        assertThat(missing.getBody().get("code")).isEqualTo("NOT_FOUND");

        assertThat(api(HttpMethod.GET, "/api/videos/not-a-uuid", token, null).getStatusCode().value()).isEqualTo(400);
    }

    /**
     * Browsers send an Origin header on POST/PUT/DELETE even for same-origin calls (curl does not). Behind nginx the
     * API tells "same origin" from "cross origin" using the forwarded host, so this plays nginx's part: it sends
     * X-Forwarded-Host / X-Forwarded-Proto exactly as nginx/snippets/api_proxy.conf does.
     */
    @Test
    @Order(7)
    void browserOriginsAreJudgedByTheForwardedHostSoAnyAddressTheUserTypedWorks() {
        // localhost, a Wi-Fi address and a domain: each is "same origin" as long as nginx forwarded that host
        for (String origin : List.of("http://localhost:8080", "http://192.168.0.15:8080", "https://video.example.com")) {
            URI uri = URI.create(origin);
            String host = uri.getPort() > 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost();
            assertThat(loginWith(origin, host, uri.getScheme()).getStatusCode().value()).as(origin).isEqualTo(200);
        }
        // a page on ANOTHER site calling this API is still cross-origin and stays blocked
        assertThat(loginWith("http://evil.example", "localhost:8080", "http").getStatusCode().value()).isEqualTo(403);
        // and if the proxy did not forward the host, a browser origin could not be recognised as same-origin
        assertThat(loginWith("http://localhost:8080", null, null).getStatusCode().value()).isEqualTo(403);
    }

    private ResponseEntity<String> loginWith(String origin, String forwardedHost, String forwardedProto) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set(HttpHeaders.ORIGIN, origin);
        if (forwardedHost != null) h.set("X-Forwarded-Host", forwardedHost);
        if (forwardedProto != null) h.set("X-Forwarded-Proto", forwardedProto);
        return rest.exchange("/api/auth/login", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", "user", "password", "user"), h), String.class);
    }
}
