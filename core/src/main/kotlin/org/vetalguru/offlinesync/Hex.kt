package org.vetalguru.offlinesync

import java.security.MessageDigest

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

internal fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this).hex()
