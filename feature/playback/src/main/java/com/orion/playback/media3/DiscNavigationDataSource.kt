package com.orion.playback.media3

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.orion.playback.bluray.DiscSession
import java.io.IOException
import java.io.InterruptedIOException

@UnstableApi
internal class DiscNavigationDataSource(private val navigation: DiscSession) : BaseDataSource(true) {
    private var uri: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.position != 0L) throw IOException("Blu-ray navigation is sequential")
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            val count = navigation.read(buffer, offset, length)
            if (count < 0) return C.RESULT_END_OF_INPUT
            if (count > 0) {
                bytesTransferred(count)
                return count
            }
            try {
                Thread.sleep(25)
            } catch (_: InterruptedException) {
                throw InterruptedIOException()
            }
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        if (uri == null) return
        uri = null
        transferEnded()
    }
}
