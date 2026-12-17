package dev.streamshelf.app

import java.util.Locale

internal fun ByteArray.hexKey(size: Int = this.size): String =
    take(size).joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
