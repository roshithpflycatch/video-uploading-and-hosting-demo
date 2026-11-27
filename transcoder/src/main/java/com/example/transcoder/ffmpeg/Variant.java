package com.example.transcoder.ffmpeg;

/** One planned output rendition. */
public record Variant(String name, int width, int height, int videoKbps) {}
