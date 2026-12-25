package com.orion.playback.bluray;

import android.os.SharedMemory;
import com.orion.playback.bluray.IDiscFiles;

/**
 * One disc menu session in the BD-J process. The process exists only while a session is open and ends
 * after close(), which releases the JVM and all its memory.
 */
interface IBdjSession {
    /** Starts libbluray with the bundled JVM; overlay receives the graphics plane as RGBA. */
    boolean start(IDiscFiles files, in SharedMemory overlay);
    /** Fills data with transport packets; returns the count, 0 when waiting, -1 at the end of the title. */
    int read(out byte[] data);
    /**
     * Advances navigation at the disc clock pts (-1 when unknown) and returns
     * {overlay generation, width, height}; width 0 means no graphics.
     */
    int[] update(long pts, boolean ended, long nowMs, int key, boolean sound);
    boolean advance();
    void close();
}
