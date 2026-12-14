package org.lockard.xyztilecache.model;

/** Published when a preload reaches DONE or FAILED. */
public record PreloadFinishedEvent(Preload preload) {}
