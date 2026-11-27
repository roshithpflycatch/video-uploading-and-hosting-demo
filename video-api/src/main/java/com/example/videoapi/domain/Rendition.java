package com.example.videoapi.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;

/** Written by the transcoder; read-only from the API's point of view. */
@Entity
@Table(name = "rendition")
public class Rendition {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "video_id", nullable = false)
    private UUID videoId;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String resolution;

    @Column(nullable = false)
    private int bandwidth;

    protected Rendition() {}

    public Long getId() { return id; }
    public UUID getVideoId() { return videoId; }
    public String getName() { return name; }
    public String getResolution() { return resolution; }
    public int getBandwidth() { return bandwidth; }
}
