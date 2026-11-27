package com.example.videoapi.controller;

import com.example.videoapi.dto.CompleteUploadRequest;
import com.example.videoapi.dto.CreateVideoRequest;
import com.example.videoapi.dto.InitiateUploadResponse;
import com.example.videoapi.dto.PartUrlsRequest;
import com.example.videoapi.dto.PartUrlsResponse;
import com.example.videoapi.dto.ResumeResponse;
import com.example.videoapi.dto.VideoResponse;
import com.example.videoapi.security.AuthenticatedUser;
import com.example.videoapi.service.UploadService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Upload orchestration only - the browser sends the bytes straight to object storage. */
@RestController
@RequestMapping("/api/videos")
public class UploadController {

    private final UploadService uploads;

    public UploadController(UploadService uploads) {
        this.uploads = uploads;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public InitiateUploadResponse create(Authentication auth, @Valid @RequestBody CreateVideoRequest request) {
        return uploads.initiate(AuthenticatedUser.from(auth), request);
    }

    @PostMapping("/{id}/parts/urls")
    public PartUrlsResponse partUrls(Authentication auth, @PathVariable UUID id,
                                     @Valid @RequestBody PartUrlsRequest request) {
        return uploads.partUrls(AuthenticatedUser.from(auth), id, request.partNumbers());
    }

    @GetMapping("/{id}/upload")
    public ResumeResponse resume(Authentication auth, @PathVariable UUID id) {
        return uploads.resume(AuthenticatedUser.from(auth), id);
    }

    @PostMapping("/{id}/upload/complete")
    public VideoResponse complete(Authentication auth, @PathVariable UUID id,
                                  @Valid @RequestBody(required = false) CompleteUploadRequest request) {
        return uploads.complete(AuthenticatedUser.from(auth), id, request);
    }

    @DeleteMapping("/{id}/upload")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void abort(Authentication auth, @PathVariable UUID id) {
        uploads.abort(AuthenticatedUser.from(auth), id);
    }
}
