package com.example.videoapi.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "video")
public class Video {

    @Id
    private UUID id;

    @Column(nullable = false)
    private String owner;

    @Column(nullable = false)
    private String title;

    private String originalFilename;
    private String contentType;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private VideoStatus status;

    private String rawKey;
    private String hlsPath;
    private Double durationSec;

    @Column(nullable = false)
    private long sizeBytes;

    private String fileFingerprint;
    private String uploadId;

    @Column(nullable = false)
    private int partSize;

    private Integer width;
    private Integer height;
    private Instant readyAt;
    private Instant rawDeletedAt;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    protected Video() {}

    public Video(UUID id, String owner, String title) {
        this.id = id;
        this.owner = owner;
        this.title = title;
    }

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }

    /** Records client activity so the abandoned-upload sweeper leaves live uploads alone. */
    public void touch() {
        this.updatedAt = Instant.now();
    }

    public int partCount() {
        return (int) ((sizeBytes + partSize - 1) / partSize);
    }

    // ---- accessors -------------------------------------------------------------
    public UUID getId() { return id; }
    public String getOwner() { return owner; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getOriginalFilename() { return originalFilename; }
    public void setOriginalFilename(String v) { this.originalFilename = v; }
    public String getContentType() { return contentType; }
    public void setContentType(String v) { this.contentType = v; }
    public VideoStatus getStatus() { return status; }
    public void setStatus(VideoStatus status) { this.status = status; }
    public String getRawKey() { return rawKey; }
    public void setRawKey(String rawKey) { this.rawKey = rawKey; }
    public String getHlsPath() { return hlsPath; }
    public void setHlsPath(String hlsPath) { this.hlsPath = hlsPath; }
    public Double getDurationSec() { return durationSec; }
    public void setDurationSec(Double durationSec) { this.durationSec = durationSec; }
    public long getSizeBytes() { return sizeBytes; }
    public void setSizeBytes(long sizeBytes) { this.sizeBytes = sizeBytes; }
    public String getFileFingerprint() { return fileFingerprint; }
    public void setFileFingerprint(String v) { this.fileFingerprint = v; }
    public String getUploadId() { return uploadId; }
    public void setUploadId(String uploadId) { this.uploadId = uploadId; }
    public int getPartSize() { return partSize; }
    public void setPartSize(int partSize) { this.partSize = partSize; }
    public Integer getWidth() { return width; }
    public Integer getHeight() { return height; }
    public Instant getReadyAt() { return readyAt; }
    public Instant getRawDeletedAt() { return rawDeletedAt; }
    public void setRawDeletedAt(Instant v) { this.rawDeletedAt = v; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
