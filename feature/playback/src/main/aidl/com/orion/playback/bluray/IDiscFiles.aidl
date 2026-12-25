package com.orion.playback.bluray;

/**
 * Disc access offered by the app process to the BD-J process. NAS sources and their credentials stay
 * in the app process; the BD-J process only sees file names and bytes of the opened disc.
 */
interface IDiscFiles {
    /** Opens a file relative to the disc root; returns a handle, or -1. */
    long open(String path);
    long size(long handle);
    /** Reads up to data.length bytes at position; returns the count, 0 at the end, -1 on error. */
    int read(long handle, long position, out byte[] data);
    void close(long handle);
    /** Names in a disc folder, or null. */
    String[] list(String path);
}
