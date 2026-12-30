package expo.modules.bayutvideocompressor

import expo.modules.kotlin.exception.CodedException

open class CompressionException(message: String, cause: Throwable? = null) : CodedException(message, cause)

class CompressionCancelledException : CompressionException("Compression was cancelled")
