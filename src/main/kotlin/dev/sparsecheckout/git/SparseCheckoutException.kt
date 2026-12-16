package dev.sparsecheckout.git

class SparseCheckoutException(
    message: String,
    val stderr: String = "",
    cause: Throwable? = null,
) : RuntimeException(message, cause)
